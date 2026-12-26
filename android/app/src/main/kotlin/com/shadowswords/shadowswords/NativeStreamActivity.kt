package com.shadowswords.shadowswords

import android.app.AlertDialog
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.swordfish.libretrodroid.GLRetroView
import com.swordfish.radialgamepad.library.RadialGamePad
import com.swordfish.radialgamepad.library.config.ButtonConfig
import com.swordfish.radialgamepad.library.config.CrossConfig
import com.swordfish.radialgamepad.library.config.PrimaryDialConfig
import com.swordfish.radialgamepad.library.config.RadialGamePadConfig
import com.swordfish.radialgamepad.library.config.RadialGamePadTheme
import com.swordfish.radialgamepad.library.config.SecondaryDialConfig
import com.swordfish.radialgamepad.library.event.Event
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * Native player for RetroVerse's PC streams (Selkies: Big Screen, PS2, GC/Wii,
 * Xbox, Wii U, 3DS, Switch, Dreamcast, Xbox 360, PS3). Selkies sends H.264
 * over a WebSocket; the web page decoded it in JavaScript and drew it on a
 * canvas inside the WebView. Here the phone's hardware decoder renders it
 * straight to a SurfaceView, Opus audio goes through MediaCodec, and the pad
 * is a standard (Xbox-layout) gamepad sent as Selkies "js," messages.
 */
class NativeStreamActivity : ComponentActivity() {
    companion object {
        const val EXTRA_CONFIG = "config"
        private const val TAG = "RVStream"
    }

    private lateinit var cfg: JSONObject
    private lateinit var root: FrameLayout
    private lateinit var surface: SurfaceView
    private var status: TextView? = null
    private var ws: WebSocket? = null
    private val http = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(15, TimeUnit.SECONDS).build()
    @Volatile private var alive = true
    private var padIndex = 0

    // video
    private var codec: MediaCodec? = null
    private var c0Logged = -1
    private var vw = 0; private var vh = 0
    @Volatile private var surfaceReady = false
    private var lastFrameId = -1
    private var lastAck = 0L
    private var frames = 0
    private var fpsLog = mutableListOf<Int>()

    // audio
    private var acodec: MediaCodec? = null
    private var track: AudioTrack? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        cfg = JSONObject(intent.getStringExtra(EXTRA_CONFIG) ?: "{}")
        padIndex = (cfg.optInt("slot", 1) - 1).coerceIn(0, 3)
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surface = SurfaceView(this)
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) { surfaceReady = true; requestKeyframe() }
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {}
            override fun surfaceDestroyed(h: SurfaceHolder) { surfaceReady = false; releaseVideo() }
        })
        root.addView(surface, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        status = TextView(this).apply { setTextColor(0xCCFFE7B0.toInt()); textSize = 14f; gravity = Gravity.CENTER; text = "Connecting to the PC…" }
        root.addView(status, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        if (cfg.optBoolean("pad", true)) attachPad()
        root.addView(TextView(this).apply {
            text = "✕"; setTextColor(0xCCFFD23D.toInt()); textSize = 20f; setPadding(36, 24, 36, 24)
            setOnClickListener { askExit() }
        }, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) { override fun handleOnBackPressed() = askExit() })
        lifecycleScope.launch { connect() }
        lifecycleScope.launch {
            var last = 0
            while (alive) {
                kotlinx.coroutines.delay(5000)
                val fps = (frames - last) / 5; last = frames; fpsLog.add(fps)
                Log.i(TAG, "fps=$fps ${vw}x$vh")
                send("js,h,$padIndex")
            }
        }
    }

    // ---- connection ----
    private suspend fun connect() {
        try {
            val page = withContext(Dispatchers.IO) { resolvePage(cfg.getString("url")) }
            val pu = URL(page)
            val token = pu.query?.split('&')?.firstOrNull { it.startsWith("token=") }?.substringAfter('=')
            val basePath = pu.path.substringBeforeLast('/') + "/"
            val q = StringBuilder()
            if (token != null) q.append("?token=").append(token)
            val hash = pu.ref ?: ""
            val slot = cfg.optInt("slot", 1)
            if (token == null && slot > 1) q.append("?role=viewer&slot=").append(slot)
            else if (token == null && hash.startsWith("player")) q.append("?role=viewer&slot=").append(hash.removePrefix("player"))
            val wsUrl = (if (pu.protocol == "https") "wss://" else "ws://") + pu.authority.substringAfter('@') + basePath + "api/websockets" + q
            val rb = Request.Builder().url(wsUrl).header("Origin", "${pu.protocol}://${pu.authority.substringAfter('@')}")
            pu.userInfo?.let { ui -> rb.header("Authorization", "Basic " + android.util.Base64.encodeToString(java.net.URLDecoder.decode(ui, "UTF-8").toByteArray(), android.util.Base64.NO_WRAP)) }
            val req = rb.build()
            ws = http.newWebSocket(req, listener)
        } catch (e: Exception) {
            Log.w(TAG, "connect failed", e)
            showText("Couldn't open the stream: ${e.message}")
            if (frames == 0) { kotlinx.coroutines.delay(2500); failBack() }
        }
    }

    /** /stream/open answers with a redirect to the stream's own port (carrying its access). Stop there. */
    private fun resolvePage(start: String): String {
        var url = start
        val home = URL(start).authority
        repeat(4) {
            val c = URL(url).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15000; c.readTimeout = 20000
            val auth = cfg.optString("auth"); if (auth.isNotEmpty()) c.setRequestProperty("x-ssw-auth", auth)
            val code = c.responseCode
            if (code in 300..399) {
                url = URL(URL(url), c.getHeaderField("Location")).toString(); c.disconnect()
                if (URL(url).authority.substringAfter('@') != home) return url
                return@repeat
            }
            val body = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            c.disconnect()
            val msg = Regex("<p>(.*?)</p>", RegexOption.DOT_MATCHES_ALL).find(body)?.groupValues?.get(1)?.replace(Regex("<[^>]+>"), "")
            throw IllegalStateException(msg ?: body.take(160).ifBlank { "the PC answered $code" })
        }
        return url
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            val dm = resources.displayMetrics
            val settings = JSONObject()
                .put("encoder", if (hevc) "h265enc" else "h264enc").put("framerate", 60).put("video_bitrate", bitrate())
                .put("manual_resolution", false)
                .put("initialClientWidth", maxOf(dm.widthPixels, dm.heightPixels))
                .put("initialClientHeight", minOf(dm.widthPixels, dm.heightPixels))
                .put("useCssScaling", true).put("displayId", "primary").put("displayScale", 1).put("audioRedundancy", false)
            webSocket.send("SETTINGS,$settings")
            webSocket.send("START_VIDEO")
            webSocket.send("START_AUDIO")
            webSocket.send("js,c,$padIndex,RetroVerse%20Pad,4,17")
            runOnUiThread { status?.text = "Waiting for the picture…" }
        }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val b = bytes.asByteBuffer()
            if (b.remaining() < 2) return
            when (b.get(0).toInt() and 0xff) {
                0x04 -> onVideo(b)
                0x01 -> onAudio(b)
            }
        }
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (text.startsWith("ERROR") || text.startsWith("KICKED")) runOnUiThread { showText(text.substringAfter(',').take(160)) }
        }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            Log.w(TAG, "socket failed: ${t.message} ${response?.code}")
            if (alive) runOnUiThread { showText("The stream connection dropped. Tap ✕ to go back, or wait while it reconnects…") }
            fails++
            if (frames == 0 && fails >= 3) { runOnUiThread { failBack() }; return }
            if (alive) lifecycleScope.launch { kotlinx.coroutines.delay(2000); if (alive) connect() }
        }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { Log.i(TAG, "closed $code $reason") }
    }

    // RV-48: H.265 gives the same picture for about half the data. Asked for
    // only when the site says so (codec "h265") and the phone decodes it in
    // hardware; frames say which codec they carry, so an H.264 answer still plays.
    private val hevc: Boolean by lazy {
        cfg.optString("codec") == "h265" && runCatching {
            android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.any { ci ->
                !ci.isEncoder && ci.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) } &&
                    (Build.VERSION.SDK_INT < 29 || ci.isHardwareAccelerated)
            }
        }.getOrDefault(false)
    }
    private fun bitrate(): Int {
        val base = cfg.optInt("bitrate", 8000)
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val metered = runCatching { cm.isActiveNetworkMetered }.getOrDefault(false)
        // Away from home (mobile data), H.265 at 60 % keeps the H.264 picture.
        return if (hevc && metered) (base * 6 / 10) else base
    }

    private fun send(s: String) { runCatching { ws?.send(s) } }
    private fun requestKeyframe() = send("REQUEST_KEYFRAME")

    private fun showText(t: String) { status?.apply { text = t; visibility = android.view.View.VISIBLE } }

    // ---- video ----
    private fun onVideo(b: ByteBuffer) {
        if (b.remaining() < 13) return
        val type = b.get(1).toInt() and 0xff
        val key = (type and 0x0f) == 1
        val id = ((b.get(2).toInt() and 0xff) shl 8) or (b.get(3).toInt() and 0xff)
        val w = ((b.get(6).toInt() and 0xff) shl 8) or (b.get(7).toInt() and 0xff)
        val h = ((b.get(8).toInt() and 0xff) shl 8) or (b.get(9).toInt() and 0xff)
        val mime = if ((type shr 4) == 5) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        if (c0Logged != type shr 4) { c0Logged = type shr 4; Log.i(TAG, "video codec tag ${type shr 4} (asked ${if (hevc) "h265" else "h264"}, ${bitrate()} kbps)") }
        if (!surfaceReady) return
        var c = codec
        if (c == null || w != vw || h != vh) {
            if (!key) { requestKeyframe(); return }
            releaseVideo()
            c = try {
                MediaCodec.createDecoderByType(mime).also { dec ->
                    val f = MediaFormat.createVideoFormat(mime, w, h)
                    if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    f.setInteger(MediaFormat.KEY_PRIORITY, 0)
                    dec.setCallback(object : MediaCodec.Callback() {
                        override fun onInputBufferAvailable(m: MediaCodec, i: Int) { synchronized(freeIn) { freeIn.add(i) } }
                        override fun onOutputBufferAvailable(m: MediaCodec, i: Int, info: MediaCodec.BufferInfo) {
                            runCatching { m.releaseOutputBuffer(i, true) }; frames++
                            if (frames == 1) runOnUiThread { status?.visibility = android.view.View.GONE }
                        }
                        override fun onError(m: MediaCodec, e: MediaCodec.CodecException) { Log.w(TAG, "decoder error", e); requestKeyframe() }
                        override fun onOutputFormatChanged(m: MediaCodec, f: MediaFormat) {}
                    })
                    dec.configure(f, surface.holder.surface, null, 0)
                    dec.start()
                }
            } catch (e: Exception) { Log.w(TAG, "decoder", e); null } ?: return
            codec = c; vw = w; vh = h
            runOnUiThread { fitSurface() }
        }
        val idx = synchronized(freeIn) { if (freeIn.isEmpty()) -1 else freeIn.removeAt(0) }
        if (idx < 0) { send("LOST_FRAME $id"); return }
        try {
            val inb = c.getInputBuffer(idx) ?: return
            inb.clear()
            val payload = b.duplicate(); payload.position(12)
            val n = payload.remaining()
            inb.put(payload)
            c.queueInputBuffer(idx, 0, n, SystemClock.elapsedRealtimeNanos() / 1000, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        } catch (e: Exception) { Log.w(TAG, "queue", e); return }
        lastFrameId = id
        val now = SystemClock.elapsedRealtime()
        if (now - lastAck > 50) { lastAck = now; send("CLIENT_FRAME_ACK $id 0") }
    }
    private val freeIn = mutableListOf<Int>()

    private fun releaseVideo() {
        val c = codec ?: return
        codec = null; vw = 0; vh = 0
        synchronized(freeIn) { freeIn.clear() }
        runCatching { c.stop() }; runCatching { c.release() }
    }

    /** Keep the stream's aspect ratio, centred, letterboxed. */
    private fun fitSurface() {
        if (vw == 0 || vh == 0 || root.width == 0) return
        val sw = root.width.toFloat(); val sh = root.height.toFloat()
        val scale = minOf(sw / vw, sh / vh)
        surface.layoutParams = FrameLayout.LayoutParams((vw * scale).toInt(), (vh * scale).toInt(), Gravity.CENTER)
    }

    // ---- audio (Opus, 48 kHz stereo) ----
    private fun onAudio(b: ByteBuffer) {
        if ((b.get(1).toInt() and 0xff) != 0) return   // redundancy is off in SETTINGS
        val c = acodec ?: startAudio() ?: return
        val i = try { c.dequeueInputBuffer(0) } catch (e: Exception) { -1 }
        if (i >= 0) {
            val inb = c.getInputBuffer(i) ?: return
            inb.clear(); val p = b.duplicate(); p.position(2); val n = p.remaining(); inb.put(p)
            c.queueInputBuffer(i, 0, n, SystemClock.elapsedRealtimeNanos() / 1000, 0)
        }
        val info = MediaCodec.BufferInfo()
        while (true) {
            val o = try { c.dequeueOutputBuffer(info, 0) } catch (e: Exception) { -1 }
            if (o < 0) break
            val out = c.getOutputBuffer(o)
            if (out != null && info.size > 0) {
                val arr = ByteArray(info.size); out.position(info.offset); out.get(arr)
                track?.write(arr, 0, arr.size, AudioTrack.WRITE_NON_BLOCKING)
            }
            c.releaseOutputBuffer(o, false)
        }
    }

    private fun startAudio(): MediaCodec? = try {
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48000, 2)
        val head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        head.put("OpusHead".toByteArray()); head.put(1); head.put(2); head.putShort(312); head.putInt(48000); head.putShort(0); head.put(0)
        head.flip()
        f.setByteBuffer("csd-0", head)
        f.setByteBuffer("csd-1", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0).also { it.flip() })
        f.setByteBuffer("csd-2", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(80_000_000).also { it.flip() })
        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        c.configure(f, null, null, 0); c.start()
        val min = AudioTrack.getMinBufferSize(48000, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(48000).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setBufferSizeInBytes(maxOf(min, 48000 * 4 / 10))
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build().also { it.play() }
        acodec = c; c
    } catch (e: Exception) { Log.w(TAG, "audio", e); null }

    // ---- input: standard gamepad (W3C indices) ----
    private val button = mapOf(
        KeyEvent.KEYCODE_BUTTON_A to 0, KeyEvent.KEYCODE_BUTTON_B to 1, KeyEvent.KEYCODE_BUTTON_X to 2, KeyEvent.KEYCODE_BUTTON_Y to 3,
        KeyEvent.KEYCODE_BUTTON_L1 to 4, KeyEvent.KEYCODE_BUTTON_R1 to 5, KeyEvent.KEYCODE_BUTTON_L2 to 6, KeyEvent.KEYCODE_BUTTON_R2 to 7,
        KeyEvent.KEYCODE_BUTTON_SELECT to 8, KeyEvent.KEYCODE_BUTTON_START to 9, KeyEvent.KEYCODE_BUTTON_THUMBL to 10,
        KeyEvent.KEYCODE_BUTTON_THUMBR to 11, KeyEvent.KEYCODE_DPAD_UP to 12, KeyEvent.KEYCODE_DPAD_DOWN to 13,
        KeyEvent.KEYCODE_DPAD_LEFT to 14, KeyEvent.KEYCODE_DPAD_RIGHT to 15, KeyEvent.KEYCODE_BUTTON_MODE to 16,
    )
    private val held = HashMap<Int, Float>()
    private fun btn(i: Int, v: Float) { if (held[i] == v) return; held[i] = v; send("js,b,$padIndex,$i,$v") }
    private fun axis(i: Int, v: Float) { send("js,a,$padIndex,$i,${"%.3f".format(java.util.Locale.ROOT, v)}") }
    private val lastAxis = FloatArray(4)
    private fun axes(x: Float, y: Float, base: Int) {
        if (kotlin.math.abs(x - lastAxis[base]) > 0.01f) { lastAxis[base] = x; axis(base, x) }
        if (kotlin.math.abs(y - lastAxis[base + 1]) > 0.01f) { lastAxis[base + 1] = y; axis(base + 1, y) }
    }
    private fun dpad(x: Float, y: Float) {
        btn(14, if (x < -0.5f) 1f else 0f); btn(15, if (x > 0.5f) 1f else 0f)
        btn(12, if (y < -0.5f) 1f else 0f); btn(13, if (y > 0.5f) 1f else 0f)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val i = button[event.keyCode]
        if (i != null && (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)) {
            btn(i, if (event.action == KeyEvent.ACTION_DOWN) 1f else 0f); return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        axes(event.getAxisValue(MotionEvent.AXIS_X), event.getAxisValue(MotionEvent.AXIS_Y), 0)
        axes(event.getAxisValue(MotionEvent.AXIS_Z), event.getAxisValue(MotionEvent.AXIS_RZ), 2)
        dpad(event.getAxisValue(MotionEvent.AXIS_HAT_X), event.getAxisValue(MotionEvent.AXIS_HAT_Y))
        val lt = maxOf(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE))
        val rt = maxOf(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS))
        btn(6, if (lt > 0.05f) lt else 0f); btn(7, if (rt > 0.05f) rt else 0f)
        return true
    }

    private var padVis: NativePads.Visibility? = null
    private fun attachPad() {
        val theme = RadialGamePadTheme(normalColor = 0x55201A12, pressedColor = 0x99E4B15A.toInt(), backgroundColor = 0x18000000,
            textColor = 0xDDFFE7B0.toInt(), normalStrokeColor = 0x66E4B15A, backgroundStrokeColor = 0x44E4B15A)
        fun b(id: Int, l: String) = ButtonConfig(id = id, label = l, contentDescription = l)
        val hap = if (NativePads.Prefs.haptic(this)) com.swordfish.radialgamepad.library.haptics.HapticConfig.PRESS else com.swordfish.radialgamepad.library.haptics.HapticConfig.OFF
        val left = RadialGamePadConfig(sockets = 12, theme = theme, haptic = hap,
            primaryDial = PrimaryDialConfig.Stick(GLRetroView.MOTION_SOURCE_ANALOG_LEFT, contentDescription = "Left stick"),
            secondaryDials = listOf(
                SecondaryDialConfig.SingleButton(3, 1f, 0f, b(KeyEvent.KEYCODE_BUTTON_L1, "LB")),
                SecondaryDialConfig.SingleButton(2, 1f, 0f, b(KeyEvent.KEYCODE_BUTTON_L2, "LT")),
                SecondaryDialConfig.SingleButton(4, 1f, 0f, b(KeyEvent.KEYCODE_BUTTON_SELECT, "BACK")),
                SecondaryDialConfig.Cross(8, 2, 2.2f, 0.1f, CrossConfig(GLRetroView.MOTION_SOURCE_DPAD)),
            ))
        val right = RadialGamePadConfig(sockets = 12, theme = theme, haptic = hap,
            primaryDial = PrimaryDialConfig.PrimaryButtons(listOf(b(KeyEvent.KEYCODE_BUTTON_B, "B"), b(KeyEvent.KEYCODE_BUTTON_Y, "Y"),
                b(KeyEvent.KEYCODE_BUTTON_X, "X"), b(KeyEvent.KEYCODE_BUTTON_A, "A"))),
            secondaryDials = listOf(
                SecondaryDialConfig.SingleButton(3, 1f, 0f, b(KeyEvent.KEYCODE_BUTTON_R1, "RB")),
                SecondaryDialConfig.SingleButton(2, 1f, 0f, b(KeyEvent.KEYCODE_BUTTON_R2, "RT")),
                SecondaryDialConfig.SingleButton(4, 1f, 0f, b(KeyEvent.KEYCODE_BUTTON_START, "START")),
                SecondaryDialConfig.SingleButton(10, 1f, -0.1f, b(KeyEvent.KEYCODE_BUTTON_MODE, "HOME")),
                SecondaryDialConfig.Stick(8, 2, 2.2f, 0.1f, GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, contentDescription = "Right stick"),
            ))
        val a = NativePads.Prefs.alpha(this)
        val lp = RadialGamePad(left, 8f, this).apply { gravityX = -1f; gravityY = 1f; alpha = a }
        val rp = RadialGamePad(right, 8f, this).apply { gravityX = 1f; gravityY = 1f; alpha = a }
        val dm = resources.displayMetrics
        val size = (minOf(dm.heightPixels, dm.widthPixels) * 0.55 * NativePads.Prefs.scale(this)).toInt()
        root.addView(lp, FrameLayout.LayoutParams(size, size, Gravity.BOTTOM or Gravity.START))
        root.addView(rp, FrameLayout.LayoutParams(size, size, Gravity.BOTTOM or Gravity.END))
        padVis = NativePads.Visibility(this, listOf(lp, rp))
        lifecycleScope.launch {
            merge(lp.events(), rp.events()).collect { ev ->
                when (ev) {
                    is Event.Button -> button[ev.id]?.let { btn(it, if (ev.action == KeyEvent.ACTION_DOWN) 1f else 0f) }
                    is Event.Direction -> when (ev.id) {
                        GLRetroView.MOTION_SOURCE_DPAD -> dpad(ev.xAxis, ev.yAxis)
                        GLRetroView.MOTION_SOURCE_ANALOG_LEFT -> axes(ev.xAxis, ev.yAxis, 0)
                        GLRetroView.MOTION_SOURCE_ANALOG_RIGHT -> axes(ev.xAxis, ev.yAxis, 2)
                    }
                    else -> {}
                }
            }
        }
    }

    // ---- exit ----
    private fun askExit() {
        val owner = cfg.optBoolean("owner", true)
        val pads = padVis
        val padItem = if (pads == null) null else if (pads.shown) "Hide touch controls" else "Show touch controls"
        val items = listOfNotNull("Keep playing", "Screenshot", padItem, "Leave" + (if (owner) " (the game keeps running on the PC)" else ""), if (owner) "Stop the game" else null)
        AlertDialog.Builder(this).setTitle(cfg.optString("title", "Stream"))
            .setItems(items.toTypedArray()) { _, w ->
                when (items[w]) {
                    "Screenshot" -> takeShot()
                    padItem -> pads?.let { it.forced = !it.shown }
                    "Stop the game" -> finishWith("stop")
                    else -> if (items[w].startsWith("Leave")) finishWith("left")
                }
            }
            .show()
    }

    private fun takeShot() {
        if (frames == 0) { toast("No picture yet"); return }
        Shots.capture(surface) { jpeg ->
            if (jpeg == null) { toast("Couldn't capture the screen"); return@capture }
            val origin = runCatching { URL(cfg.getString("url")).let { "${it.protocol}://${it.authority}" } }.getOrDefault("")
            lifecycleScope.launch {
                val err = withContext(Dispatchers.IO) {
                    Shots.upload(origin, cfg.optString("auth"), cfg.optString("sys"), cfg.optString("file"), cfg.optString("title"), jpeg)
                }
                toast(err ?: "📷 Screenshot saved to your gallery")
            }
        }
    }

    private fun toast(msg: String) = android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()

    private var fails = 0
    /** Never got a picture: let the site fall back to its web stream page. */
    private fun failBack() {
        if (!alive) return
        alive = false
        setResult(RESULT_OK, android.content.Intent().putExtra("result", JSONObject().put("result", "failed").put("kind", "stream").toString()))
        finish()
    }

    private fun finishWith(action: String) {
        alive = false
        runCatching { ws?.close(1000, "bye") }
        val avg = if (fpsLog.size > 1) fpsLog.drop(1).average().toInt() else fpsLog.firstOrNull() ?: 0
        setResult(RESULT_OK, android.content.Intent().putExtra("result",
            JSONObject().put("kind", "stream").put("action", action).put("sys", cfg.optString("sys")).put("job", cfg.optString("job")).put("fps", avg).toString()))
        finish()
    }

    override fun onDestroy() {
        alive = false
        runCatching { ws?.cancel() }
        releaseVideo()
        runCatching { acodec?.stop(); acodec?.release() }; acodec = null
        runCatching { track?.stop(); track?.release() }; track = null
        super.onDestroy()
    }
}
