package com.shadowswords.shadowswords

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/** Consoles the native player runs, keyed by the site's system id. */
object NativeSystems {
    enum class Pad { N64, RETRO }

    data class Sys(
        val id: String,
        /** libretro core base name (lib<core>_libretro_android.so). */
        val core: String,
        val pad: Pad,
        val variables: Map<String, String> = emptyMap(),
    )

    private val list = listOf(
        Sys(
            "n64", "mupen64plus_next_gles3", Pad.N64,
            mapOf(
                "mupen64plus-cpucore" to "dynamic_recompiler",
                "mupen64plus-rdp-plugin" to "gliden64",
                "mupen64plus-43screensize" to "960x720",
                "mupen64plus-BilinearMode" to "standard",
                "mupen64plus-EnableFBEmulation" to "True",
                "mupen64plus-pak1" to "memory",
            )
        ),
    )

    /** Site system ids that map onto the same native system. */
    private val aliases = mapOf("n64" to "n64")

    fun forSite(sys: String, core: String): Sys? {
        val id = aliases[sys] ?: return null
        return list.firstOrNull { it.id == id }
    }

    /** What the site may hand over (sent to the page as window.__sswNative). */
    fun siteIds(): List<String> = aliases.keys.toList()
}

/** Finds a core bundled in the APK, or downloads it once from the libretro buildbot. */
object NativeCores {
    private const val BUILDBOT = "https://buildbot.libretro.com/nightly/android/latest/arm64-v8a/"

    fun ensure(ctx: Context, sys: NativeSystems.Sys, status: (String) -> Unit): String {
        val so = "lib${sys.core}_libretro_android.so"
        val bundled = File(ctx.applicationInfo.nativeLibraryDir, so)
        if (bundled.exists()) return so
        val dir = File(ctx.filesDir, "cores").apply { mkdirs() }
        val out = File(dir, so)
        if (out.exists() && out.length() > 0) return out.absolutePath
        status("Downloading the ${sys.id.uppercase()} emulator (first time only)…")
        val conn = URL("$BUILDBOT${sys.core}_libretro_android.so.zip").openConnection() as HttpURLConnection
        conn.connectTimeout = 15000; conn.readTimeout = 30000
        if (conn.responseCode != 200) throw IllegalStateException("emulator download failed (${conn.responseCode})")
        val tmp = File(dir, "$so.part")
        ZipInputStream(conn.inputStream.buffered()).use { zip ->
            var e = zip.nextEntry
            while (e != null && !e.name.endsWith(".so")) e = zip.nextEntry
            if (e == null) throw IllegalStateException("emulator download was empty")
            tmp.outputStream().use { zip.copyTo(it) }
        }
        if (!tmp.renameTo(out)) throw IllegalStateException("couldn't store the emulator")
        return out.absolutePath
    }
}
