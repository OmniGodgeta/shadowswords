package com.shadowswords.shadowswords

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * RV-26 for the native players: copy what a SurfaceView shows (the emulator's
 * GL view or the stream's MediaCodec output) and keep it in the account's
 * gallery (POST /shots, the same endpoint the browser player uses).
 */
object Shots {
    /** Calls back on the main thread with a JPEG, or null if the copy failed. */
    fun capture(view: SurfaceView, done: (ByteArray?) -> Unit) {
        val w = view.width; val h = view.height
        if (w <= 0 || h <= 0 || !view.holder.surface.isValid) { done(null); return }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(view, bmp, { res ->
                if (res != PixelCopy.SUCCESS) { bmp.recycle(); done(null); return@request }
                val pic = cropBars(bmp)
                val out = ByteArrayOutputStream()
                pic.compress(Bitmap.CompressFormat.JPEG, 90, out)
                if (pic !== bmp) pic.recycle()
                bmp.recycle()
                done(out.toByteArray())
            }, Handler(Looper.getMainLooper()))
        } catch (e: Exception) { bmp.recycle(); done(null) }
    }

    /** Cuts the letterbox/pillarbox bars (pure black on every sampled line). */
    private fun cropBars(b: Bitmap): Bitmap {
        val w = b.width; val h = b.height
        val dark = { c: Int -> (c shr 16 and 0xff) < 12 && (c shr 8 and 0xff) < 12 && (c and 0xff) < 12 }
        val rows = (1..7).map { h * it / 8 }; val cols = (1..7).map { w * it / 8 }
        val colLit = { x: Int -> rows.any { !dark(b.getPixel(x, it)) } }
        val rowLit = { y: Int -> cols.any { !dark(b.getPixel(it, y)) } }
        var l = 0; while (l < w / 2 && !colLit(l)) l++
        var r = w - 1; while (r > w / 2 && !colLit(r)) r--
        var t = 0; while (t < h / 2 && !rowLit(t)) t++
        var bt = h - 1; while (bt > h / 2 && !rowLit(bt)) bt--
        if (l >= w / 2 || t >= h / 2) return b // all black: keep as is
        if (l == 0 && t == 0 && r == w - 1 && bt == h - 1) return b
        return Bitmap.createBitmap(b, l, t, r - l + 1, bt - t + 1)
    }

    /** Uploads on the calling (background) thread. Returns null when saved, else a message. */
    fun upload(origin: String, auth: String, sys: String, file: String, name: String, jpeg: ByteArray): String? {
        if (auth.isEmpty()) return "Sign in to keep screenshots"
        val q = "sys=${RvApi.enc(sys)}&file=${RvApi.enc(file)}&name=${RvApi.enc(name.ifEmpty { file })}"
        val c = URL(origin.trimEnd('/') + "/shots?" + q).openConnection() as HttpURLConnection
        return try {
            c.requestMethod = "POST"; c.doOutput = true
            c.connectTimeout = 15000; c.readTimeout = 30000
            c.setRequestProperty("x-ssw-client", "native")
            c.setRequestProperty("x-ssw-auth", auth)
            c.setRequestProperty("content-type", "image/jpeg")
            c.setFixedLengthStreamingMode(jpeg.size)
            c.outputStream.use { it.write(jpeg) }
            if (c.responseCode in 200..299) null
            else {
                val body = c.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
                runCatching { org.json.JSONObject(body).optString("error") }.getOrNull()?.ifEmpty { null } ?: "Couldn't save (HTTP ${c.responseCode})"
            }
        } catch (e: Exception) { "Couldn't save the screenshot" } finally { c.disconnect() }
    }
}
