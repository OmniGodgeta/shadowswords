package com.shadowswords.shadowswords

/**
 * The game's mixed output audio, copied by RetroVerse's patched
 * liblibretrodroid.so (tool/libretrodroid-tap). Interleaved stereo int16.
 */
object AudioTap {
    val available: Boolean = runCatching { System.loadLibrary("libretrodroid"); rate(); true }.getOrDefault(false)
    @JvmStatic external fun enable(on: Boolean)
    @JvmStatic external fun rate(): Int
    @JvmStatic external fun read(out: ShortArray): Int
}
