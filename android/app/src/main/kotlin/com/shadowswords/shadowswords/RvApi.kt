package com.shadowswords.shadowswords

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** The few RetroVerse server calls the native player needs. */
class RvApi(origin: String, private val auth: String, private val token: String) {
    private val base = origin.trimEnd('/')

    private fun enc(s: String) = Companion.enc(s)
    companion object { fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20") }

    fun getJson(p: String): org.json.JSONObject {
        val c = open(base + p)
        val txt = (if (c.responseCode < 400) c.inputStream else c.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: "{}"
        return runCatching { org.json.JSONObject(txt) }.getOrElse { org.json.JSONObject().put("error", "HTTP ${c.responseCode}") }
    }

    fun postJson(p: String, body: org.json.JSONObject): org.json.JSONObject {
        val c = open(base + p, "POST")
        c.doOutput = true
        c.setRequestProperty("content-type", "application/json")
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        val txt = (if (c.responseCode < 400) c.inputStream else c.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: "{}"
        return runCatching { org.json.JSONObject(txt) }.getOrElse { org.json.JSONObject().put("error", "HTTP ${c.responseCode}") }
    }
    private fun path(file: String) = file.split("/").joinToString("/") { enc(it) }

    private fun open(url: String, method: String = "GET"): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 15000; c.readTimeout = 60000
        c.setRequestProperty("x-ssw-client", "native")
        if (auth.isNotEmpty()) c.setRequestProperty("x-ssw-auth", auth)
        if (token.isNotEmpty()) c.setRequestProperty("x-ssw-token", token)
        return c
    }

    /** ROM into the app cache (kept between plays; same size = reuse). */
    fun downloadRom(cacheDir: File, sys: String, file: String, romPath: String, progress: (Long, Long) -> Unit): File {
        // Keep the file's own name (arcade cores identify a set by its zip
        // name); folders become a subdirectory key so names can't collide.
        val name = file.substringAfterLast('/').replace(Regex("[/\\\\]"), "_")
        val sub = Integer.toHexString(file.substringBeforeLast('/', "").hashCode())
        val dir = File(cacheDir, "native-roms/$sys/$sub").apply { mkdirs() }
        val out = File(dir, name)
        val url = if (romPath.startsWith("http")) romPath
            else if (romPath.isNotEmpty()) base + romPath
            else "$base/roms/rom/${enc(sys)}/${path(file)}"
        val c = open(url)
        if (out.exists() && out.length() > 0) {
            // A HEAD-less check: if the server size matches, keep the cached copy.
            c.requestMethod = "HEAD"
            val len = c.getHeaderFieldLong("content-length", -1)
            c.disconnect()
            if (len == out.length() || len < 0) return out
        }
        val g = open(url)
        if (g.responseCode != 200) throw IllegalStateException("the PC answered ${g.responseCode} for the game file")
        val total = g.getHeaderFieldLong("content-length", -1)
        val tmp = File(dir, out.name + ".part")
        var got = 0L; var lastTick = 0L
        g.inputStream.use { inp ->
            tmp.outputStream().use { o ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = inp.read(buf); if (n < 0) break
                    o.write(buf, 0, n); got += n
                    if (got - lastTick > 1_000_000) { lastTick = got; progress(got, total) }
                }
            }
        }
        if (!tmp.renameTo(out)) throw IllegalStateException("couldn't store the game file")
        return out
    }

    /**
     * A zipped / 7z / rar game the core can't open itself: the PC lists the
     * archive and streams each file (/rom/unpack). Returns the file to boot
     * (a .cue/.m3u/.chd/.iso if there is one, else the biggest file).
     */
    fun downloadUnpacked(cacheDir: File, sys: String, file: String, progress: (Long, Long) -> Unit): File {
        val q = "sys=${enc(sys)}&file=${enc(file)}"
        val dir = File(cacheDir, "native-roms/$sys/" + file.replace(Regex("[^A-Za-z0-9._() \\[\\]-]"), "_").takeLast(120) + ".d")
        val listC = open("$base/rom/unpack?$q&list=1")
        if (listC.responseCode != 200) throw IllegalStateException("the PC couldn't open the game archive (${listC.responseCode})")
        val files = org.json.JSONObject(listC.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }).getJSONArray("files")
        val entries = (0 until files.length()).map { files.getJSONObject(it) }.map { it.getString("name") to it.optLong("size") }
        if (entries.isEmpty()) throw IllegalStateException("the game archive is empty")
        val total = entries.sumOf { it.second }
        var done = 0L
        dir.mkdirs()
        for ((name, size) in entries) {
            val out = File(dir, name.substringAfterLast('/'))
            if (out.exists() && out.length() == size) { done += size; continue }
            val c = open("$base/rom/unpack?$q&entry=${enc(name)}")
            if (c.responseCode != 200) throw IllegalStateException("the PC couldn't unpack ${name.substringAfterLast('/')}")
            val tmp = File(dir, out.name + ".part")
            var tick = 0L
            c.inputStream.use { inp -> tmp.outputStream().use { o ->
                val buf = ByteArray(256 * 1024)
                while (true) { val n = inp.read(buf); if (n < 0) break; o.write(buf, 0, n); done += n
                    if (done - tick > 1_000_000) { tick = done; progress(done, total) } }
            } }
            if (!tmp.renameTo(out)) throw IllegalStateException("couldn't store the game file")
        }
        val all = dir.listFiles()?.filter { !it.name.endsWith(".part") } ?: emptyList()
        all.filter { it.extension.equals("cue", true) }.forEach { fixCue(it, all) }
        for (ext in listOf("m3u", "cue", "gdi", "chd", "iso", "ccd")) all.firstOrNull { it.extension.equals(ext, true) }?.let { return it }
        return all.maxByOrNull { it.length() } ?: throw IllegalStateException("nothing to boot in the archive")
    }

    /**
     * Some dumps' .cue names a track file slightly differently from the file
     * in the archive ("(1994)(EA)" vs "(1994) (EA)"). Desktop emulators shrug
     * that off, Android cores refuse the game. Point missing tracks at the
     * real files (in order, by extension).
     */
    private fun fixCue(cue: File, files: List<File>) {
        val text = cue.readText(Charsets.ISO_8859_1)
        val re = Regex("(?im)^(\\s*FILE\\s+)\"([^\"]+)\"(.*)$")
        val refs = re.findAll(text).toList()
        if (refs.isEmpty() || refs.all { File(cue.parentFile, it.groupValues[2]).exists() }) return
        val used = refs.map { it.groupValues[2] }.filter { File(cue.parentFile, it).exists() }.toMutableSet()
        val pool = files.filter { !it.extension.equals("cue", true) && !it.extension.equals("m3u", true) }.sortedBy { it.name }
        val out = re.replace(text) { m ->
            val name = m.groupValues[2]
            if (File(cue.parentFile, name).exists()) return@replace m.value
            val ext = name.substringAfterLast('.', "")
            val pick = pool.firstOrNull { it.name !in used && it.extension.equals(ext, true) } ?: pool.firstOrNull { it.name !in used }
            if (pick == null) m.value else { used += pick.name; m.groupValues[1] + "\"" + pick.name + "\"" + m.groupValues[3] }
        }
        if (out != text) cue.writeText(out, Charsets.ISO_8859_1)
    }

    /** A BIOS file the PC has for this console, kept in the cores' system folder. */
    fun ensureBios(systemDir: File, name: String) {
        if (name.isEmpty() || name.contains("/") || name.contains("..")) return
        val out = File(systemDir, name)
        if (out.exists() && out.length() > 0) return
        val c = open("$base/roms/bios/${enc(name)}")
        if (c.responseCode != 200) return
        val tmp = File(systemDir, "$name.part")
        c.inputStream.use { i -> tmp.outputStream().use { i.copyTo(it) } }
        tmp.renameTo(out)
    }

    private fun srmUrl(sys: String, file: String) = "$base/states/${enc(sys)}/${path(file)}?kind=srm"

    /** The game's own save from the server: bytes + version, or null if none. */
    fun getSrm(sys: String, file: String): Pair<ByteArray, String?>? {
        val c = open(srmUrl(sys, file))
        return try {
            if (c.responseCode != 200) null
            else Pair(c.inputStream.use { it.readBytes() }, c.getHeaderField("x-srm-version"))
        } catch (e: Exception) { null } finally { c.disconnect() }
    }

    /** Upload; returns (new version, behind) or null on failure. */
    fun putSrm(sys: String, file: String, bytes: ByteArray, baseVersion: String?): Pair<String?, Boolean>? {
        val c = open(srmUrl(sys, file), "PUT")
        return try {
            c.doOutput = true
            c.setRequestProperty("content-type", "application/octet-stream")
            c.setRequestProperty("x-srm-base", baseVersion ?: "")
            c.setFixedLengthStreamingMode(bytes.size)
            c.outputStream.use { it.write(bytes) }
            if (c.responseCode !in 200..299) return null
            val body = c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val j = try { org.json.JSONObject(body) } catch (e: Exception) { org.json.JSONObject() }
            Pair(if (j.has("v")) j.optString("v") else null, j.optBoolean("behind"))
        } catch (e: Exception) { null } finally { c.disconnect() }
    }
}
