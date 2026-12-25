package com.shadowswords.shadowswords

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** The few RetroVerse server calls the native player needs. */
class RvApi(origin: String, private val auth: String, private val token: String) {
    private val base = origin.trimEnd('/')

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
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
        val safe = file.replace(Regex("[^A-Za-z0-9._() \\[\\]-]"), "_")
        val dir = File(cacheDir, "native-roms/$sys").apply { mkdirs() }
        val out = File(dir, safe.takeLast(150))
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
