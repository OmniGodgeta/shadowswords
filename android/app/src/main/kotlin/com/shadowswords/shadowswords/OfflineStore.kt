package com.shadowswords.shadowswords

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * RV-43: games kept on the phone for offline play.
 *
 * filesDir/offline/<key>/
 *   game/...      the game files (the folder the player downloaded/unpacked)
 *   meta.json     { cfg, rom (path inside game/), size, added, srmVersion, srmDirty, stateDirty }
 *   cover.jpg     box art when the site gave one
 *   save.srm      the game's own save, copied after every save
 *   state.bin     the quick-resume point
 * Saves made while the PC can't be reached are marked dirty and uploaded on
 * the next play that reaches it.
 */
object OfflineStore {
    private fun root(ctx: Context) = File(ctx.filesDir, "offline").apply { mkdirs() }

    fun key(sys: String, file: String): String =
        MessageDigest.getInstance("SHA-1").digest("$sys/$file".toByteArray()).joinToString("") { "%02x".format(it) }.take(20)

    fun dir(ctx: Context, sys: String, file: String) = File(root(ctx), key(sys, file))

    fun meta(ctx: Context, sys: String, file: String): JSONObject? {
        val f = File(dir(ctx, sys, file), "meta.json")
        return if (f.exists()) runCatching { JSONObject(f.readText()) }.getOrNull() else null
    }

    fun has(ctx: Context, sys: String, file: String) = meta(ctx, sys, file) != null

    private fun writeMeta(d: File, m: JSONObject) {
        val f = File(d, "meta.json"); val t = File(d, "meta.json.tmp")
        t.writeText(m.toString()); t.renameTo(f)
    }

    fun update(ctx: Context, sys: String, file: String, change: (JSONObject) -> Unit) {
        val d = dir(ctx, sys, file)
        val m = meta(ctx, sys, file) ?: return
        change(m); writeMeta(d, m)
    }

    /** The kept game file, or null if this game isn't on the phone. */
    fun rom(ctx: Context, sys: String, file: String): File? {
        val m = meta(ctx, sys, file) ?: return null
        val f = File(File(dir(ctx, sys, file), "game"), m.optString("rom"))
        return if (f.exists()) f else null
    }

    /** Copies the downloaded game folder in. [cfg] is the launch description (replayed offline). */
    fun add(ctx: Context, cfg: JSONObject, rom: File): Long {
        val sys = cfg.optString("sys"); val file = cfg.optString("file")
        val d = dir(ctx, sys, file)
        d.deleteRecursively(); d.mkdirs()
        val src = rom.parentFile ?: throw IllegalStateException("no game folder")
        val game = File(d, "game")
        // Unpacked archives get their own "<name>.d" folder (CUE + BINs, M3U +
        // discs): keep all of it. Plain downloads share a folder: just the file.
        if (src.name.endsWith(".d")) src.copyRecursively(game, overwrite = true)
        else { game.mkdirs(); rom.copyTo(File(game, rom.name), overwrite = true) }
        val size = game.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val keep = JSONObject(cfg.toString()).apply { remove("join") }
        writeMeta(d, JSONObject()
            .put("cfg", keep).put("rom", if (src.name.endsWith(".d")) rom.relativeTo(src).path else rom.name).put("size", size)
            .put("added", System.currentTimeMillis()).put("sys", sys).put("file", file)
            .put("title", cfg.optString("title", file)))
        // Box art: best effort, never blocks keeping the game.
        cfg.optString("art").takeIf { it.startsWith("http") }?.let { url ->
            runCatching {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 8000; c.readTimeout = 15000
                if (cfg.optString("auth").isNotEmpty()) c.setRequestProperty("x-ssw-auth", cfg.optString("auth"))
                if (c.responseCode == 200) File(d, "cover.jpg").writeBytes(c.inputStream.use { it.readBytes() })
                c.disconnect()
            }
        }
        return size
    }

    fun remove(ctx: Context, sys: String, file: String) { dir(ctx, sys, file).deleteRecursively() }

    fun list(ctx: Context): JSONArray {
        val out = JSONArray()
        root(ctx).listFiles()?.mapNotNull { d ->
            runCatching { JSONObject(File(d, "meta.json").readText()) }.getOrNull()?.also { m ->
                val cover = File(d, "cover.jpg")
                m.put("cover", if (cover.exists()) cover.absolutePath else "")
                m.put("pending", m.optBoolean("srmDirty") || m.optBoolean("stateDirty"))
            }
        }?.sortedBy { it.optString("title").lowercase() }?.forEach { out.put(it) }
        return out
    }

    fun totalBytes(ctx: Context): Long = root(ctx).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    // ---- saves kept beside the game ----
    fun readSrm(ctx: Context, sys: String, file: String): ByteArray? =
        File(dir(ctx, sys, file), "save.srm").takeIf { it.exists() }?.readBytes()

    fun writeSrm(ctx: Context, sys: String, file: String, bytes: ByteArray, dirty: Boolean, version: String?) {
        if (!has(ctx, sys, file)) return
        File(dir(ctx, sys, file), "save.srm").writeBytes(bytes)
        update(ctx, sys, file) { m -> m.put("srmDirty", dirty); if (version != null) m.put("srmVersion", version) }
    }

    fun readState(ctx: Context, sys: String, file: String): ByteArray? =
        File(dir(ctx, sys, file), "state.bin").takeIf { it.exists() }?.readBytes()

    fun writeState(ctx: Context, sys: String, file: String, bytes: ByteArray, dirty: Boolean) {
        if (!has(ctx, sys, file)) return
        File(dir(ctx, sys, file), "state.bin").writeBytes(bytes)
        update(ctx, sys, file) { m -> m.put("stateDirty", dirty) }
    }

    /** Quick check that the PC answers (3 s), so offline play doesn't wait on every timeout. */
    fun reachable(origin: String): Boolean = runCatching {
        val c = URL(origin.trimEnd('/') + "/health").openConnection() as HttpURLConnection
        c.connectTimeout = 3000; c.readTimeout = 3000
        val ok = c.responseCode in 200..499
        c.disconnect(); ok
    }.getOrDefault(false)
}
