package com.shadowswords.shadowswords

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * Every console the site plays in the browser (EmulatorJS) runs natively in
 * the app instead. Keyed by the site's core alias (EJS_LIBRETRO keys in
 * app.js, plus the arcade per-game cores). Android cores are the same libretro
 * cores where possible, so the game's own save (battery RAM) stays compatible
 * with the browser player.
 */
object NativeSystems {
    enum class Pad { N64, SNES, GBA, TWO, GENESIS, PSX, PSP, NDS, PCE, ARCADE, COMPUTER, FOUR, NGAGE, KEYS }

    data class Sys(
        val alias: String,
        /** libretro core base name (lib<core>_libretro_android.so). */
        val core: String,
        val pad: Pad,
        val variables: Map<String, String> = emptyMap(),
        /** Hand the archive itself to the core (arcade sets, Amiga, DOS). */
        val keepArchive: Boolean = false,
        /** BIOS files (or whole folders, ending in "/") the core needs in its system dir. */
        val bios: List<String> = emptyList(),
        /** RV-45: run through MAME: "machine -media" and text to type once booted. */
        val mame: String? = null,
        val autotype: String? = null,
    )

    private val n64Vars = mapOf(
        "mupen64plus-cpucore" to "dynamic_recompiler",
        "mupen64plus-rdp-plugin" to "gliden64",
        "mupen64plus-43screensize" to "960x720",
        "mupen64plus-BilinearMode" to "standard",
        "mupen64plus-EnableFBEmulation" to "True",
        "mupen64plus-pak1" to "memory",
    )

    private val mameVars = mapOf(
        "mame_softlists_enable" to "disabled",
        "mame_read_config" to "enabled",
        "mame_throttle" to "disabled",
    )

    private val list = listOf(
        Sys("n64", "mupen64plus_next_gles3", Pad.N64, n64Vars),
        Sys("nes", "fceumm", Pad.TWO),
        Sys("snes", "snes9x", Pad.SNES),
        Sys("gb", "gambatte", Pad.TWO),
        Sys("gba", "mgba", Pad.GBA),
        Sys("nds", "melonds", Pad.NDS, mapOf("melonds_screen_layout" to "Left/Right", "melonds_touch_mode" to "Touch")),
        Sys("segaMD", "genesis_plus_gx", Pad.GENESIS),
        Sys("segaCD", "genesis_plus_gx", Pad.GENESIS),
        Sys("segaMS", "smsplus", Pad.TWO),
        Sys("segaGG", "genesis_plus_gx", Pad.TWO),
        Sys("sega32x", "picodrive", Pad.GENESIS),
        Sys("pce", "mednafen_pce", Pad.PCE),
        Sys("pcfx", "mednafen_pcfx", Pad.PCE),
        Sys("atari2600", "stella2014", Pad.TWO),
        Sys("atari5200", "a5200", Pad.TWO),
        Sys("atari7800", "prosystem", Pad.TWO),
        Sys("lynx", "handy", Pad.TWO),
        Sys("jaguar", "virtualjaguar", Pad.FOUR),
        Sys("ws", "mednafen_wswan", Pad.TWO),
        Sys("ngp", "mednafen_ngp", Pad.TWO),
        Sys("vb", "mednafen_vb", Pad.TWO),
        Sys("coleco", "gearcoleco", Pad.FOUR),
        Sys("c64", "vice_x64sc", Pad.COMPUTER),
        Sys("vic20", "vice_xvic", Pad.COMPUTER),
        Sys("plus4", "vice_xplus4", Pad.COMPUTER),
        Sys("psx", "pcsx_rearmed", Pad.PSX),
        Sys("psp", "ppsspp", Pad.PSP),
        Sys("3do", "opera", Pad.FOUR),
        Sys("amiga", "puae", Pad.COMPUTER, keepArchive = true),
        Sys("dos", "dosbox_pure", Pad.COMPUTER, keepArchive = true),
        Sys("arcade", "fbneo", Pad.ARCADE, keepArchive = true),
        Sys("fbneo", "fbneo", Pad.ARCADE, keepArchive = true),
        Sys("mame", "mame2003_plus", Pad.ARCADE, keepArchive = true),
        Sys("mame2003_plus", "mame2003_plus", Pad.ARCADE, keepArchive = true),
        Sys("mame2003", "mame2003", Pad.ARCADE, keepArchive = true),
        Sys("fbalpha2012_cps1", "fbalpha2012_cps1", Pad.ARCADE, keepArchive = true),
        Sys("fbalpha2012_cps2", "fbalpha2012_cps2", Pad.ARCADE, keepArchive = true),
        // App-only consoles (no browser emulator): the site offers them only
        // in the app, keyed "n:<site system>".
        Sys("n:zxspectrum", "fuse", Pad.COMPUTER),
        Sys("n:amstradcpc", "cap32", Pad.COMPUTER),
        Sys("n:gx4000", "cap32", Pad.TWO, mapOf("cap32_model" to "6128+ (experimental)")),
        Sys("n:atari800", "atari800", Pad.COMPUTER, mapOf("atari800_system" to "130XE (128K)", "atari800_internalbasic" to "disabled"),
            bios = listOf("ATARIXL.ROM", "ATARIBAS.ROM", "ATARIOSA.ROM", "ATARIOSB.ROM")),
        Sys("n:atarist", "hatari", Pad.COMPUTER, bios = listOf("tos.img")),
        Sys("n:msx", "bluemsx", Pad.COMPUTER, bios = listOf("Machines/", "Databases/")),
        Sys("n:msx1", "bluemsx", Pad.COMPUTER, bios = listOf("Machines/", "Databases/")),
        Sys("n:msx2", "bluemsx", Pad.COMPUTER, bios = listOf("Machines/", "Databases/")),
        Sys("n:x68000", "px68k", Pad.COMPUTER, bios = listOf("keropi/")),
        Sys("n:intellivision", "freeintv", Pad.FOUR, bios = listOf("exec.bin", "grom.bin")),
        Sys("n:odyssey2", "o2em", Pad.COMPUTER, bios = listOf("o2rom.bin", "c52.bin", "g7400.bin", "jopac.bin")),
        Sys("n:videopac", "o2em", Pad.COMPUTER, bios = listOf("o2rom.bin", "c52.bin", "g7400.bin", "jopac.bin")),
        Sys("n:vectrex", "vecx", Pad.FOUR),
        Sys("n:channelf", "freechaf", Pad.FOUR, bios = listOf("sl31253.bin", "sl31254.bin", "sl90025.bin")),
        Sys("n:supervision", "potator", Pad.TWO),
        Sys("n:megaduck", "sameduck", Pad.TWO),
        Sys("n:pokemini", "pokemini", Pad.TWO),
        Sys("n:tic80", "tic80", Pad.FOUR),
        Sys("n:bbcmicro", "b2", Pad.COMPUTER),
        // LibretroDroid only speaks SET_VARIABLES, so a v2-options core falls
        // back to the first value of each list ("Apple II (original)": no
        // auto-start ROM, boots to the monitor). Set the core's real defaults.
        Sys("n:apple2", "applewin", Pad.COMPUTER, mapOf("applewin_machine" to "Apple //e (enhanced)",
            "applewin_slot4" to "Mockingboard C", "applewin_video_mode" to "Color TV")),
        Sys("n:arcadia", "amiarcadia", Pad.TWO),
        // RV-47: NeoCD's BIOS opens on its CD player; the player presses Start
        // for you (NativePlayerActivity.neoCdStart). CDs load fast with the hack.
        // RV-47: N-Gage (EKA2L1). The core installs the NEM-4 firmware from
        // system/eka2l1/firmware on first start and boots a game-card zip as is.
        Sys("n:ngage", "eka2l1", Pad.NGAGE, keepArchive = true,
            bios = listOf("eka2l1/data/roms/NEM-4/SYM.ROM=>eka2l1/firmware/SYM.ROM")),
        // RV-45: the last computers and handhelds, through MAME (downloaded on
        // first use, ~110 MB, so the APK stays small). Machine ROMs go to system/mame.
        Sys("n:oric", "mame", Pad.KEYS, mameVars, mame = "orica -cass", autotype = "CLOAD\"\"\r",
            bios = listOf("orica.zip=>mame/orica.zip")),
        Sys("n:coco", "mame", Pad.KEYS, mameVars, mame = "coco3 -cart", bios = listOf("coco3.zip=>mame/coco3.zip")),
        Sys("n:vsmile", "mame", Pad.FOUR, mameVars, mame = "vsmile -cart", bios = listOf("vsmile.zip=>mame/vsmile.zip")),
        Sys("n:crvision", "mame", Pad.TWO, mameVars, mame = "crvision -cart", bios = listOf("crvision.zip=>mame/crvision.zip")),
        Sys("n:gmaster", "mame", Pad.TWO, mameVars, mame = "gmaster -cart", bios = listOf("gmaster.zip=>mame/gmaster.zip")),
        Sys("n:advision", "mame", Pad.FOUR, mameVars, mame = "advision -cart", bios = listOf("advision.zip=>mame/advision.zip")),
        Sys("n:neogeocd", "neocd", Pad.ARCADE, mapOf("neocd_cdspeedhack" to "On", "neocd_loadskip" to "On"), bios = listOf("neocd/")),
        Sys("n:moto", "theodore", Pad.COMPUTER),
        Sys("n:cdtv", "puae", Pad.COMPUTER, mapOf("puae_model" to "CDTV"), bios = listOf("kick34005.CDTV", "kick34005.A500")),
        Sys("n:megadrivejp", "genesis_plus_gx", Pad.GENESIS),
    )

    fun forSite(sys: String, core: String): Sys? =
        list.firstOrNull { it.alias == core } ?: list.firstOrNull { it.alias == sys } ?: list.firstOrNull { it.alias == "n:$sys" }

    /** Core aliases the site may hand over (sent to the page as window.__sswNative). */
    fun siteIds(): List<String> = list.map { it.alias }
}

/** Finds a core bundled in the APK, or downloads it once from the libretro buildbot. */
object NativeCores {
    private val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull { it == "arm64-v8a" || it == "x86_64" } ?: "arm64-v8a"
    private val BUILDBOT = "https://buildbot.libretro.com/nightly/android/latest/$abi/"

    fun ensure(ctx: Context, sys: NativeSystems.Sys, status: (String) -> Unit): String {
        val so = "lib${sys.core}_libretro_android.so"
        val bundled = File(ctx.applicationInfo.nativeLibraryDir, so)
        if (bundled.exists()) return so
        val dir = File(ctx.filesDir, "cores/$abi").apply { mkdirs() }
        val out = File(dir, so)
        if (out.exists() && out.length() > 0) return out.absolutePath
        status("Downloading the emulator (first time only)…")
        val conn = URL("$BUILDBOT${sys.core}_libretro_android.so.zip").openConnection() as HttpURLConnection
        conn.connectTimeout = 15000; conn.readTimeout = 60000
        if (conn.responseCode != 200) throw IllegalStateException("emulator download failed (${conn.responseCode})")
        val tmp = File(dir, "$so.part")
        val total = conn.contentLengthLong
        var got = 0L; var shown = -1L
        val counted = object : java.io.FilterInputStream(conn.inputStream) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { n ->
                if (n > 0) { got += n; val pct = if (total > 0) got * 100 / total else got / 1048576
                    if (pct != shown) { shown = pct; status(if (total > 0) "Downloading the emulator (first time only)… $pct%" else "Downloading the emulator (first time only)… $pct MB") } }
            }
        }
        ZipInputStream(counted.buffered()).use { zip ->
            var e = zip.nextEntry
            while (e != null && !e.name.endsWith(".so")) e = zip.nextEntry
            if (e == null) throw IllegalStateException("emulator download was empty")
            tmp.outputStream().use { zip.copyTo(it) }
        }
        if (!tmp.renameTo(out)) throw IllegalStateException("couldn't store the emulator")
        return out.absolutePath
    }
}
