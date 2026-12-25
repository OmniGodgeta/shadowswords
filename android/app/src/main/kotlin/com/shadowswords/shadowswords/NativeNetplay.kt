package com.shadowswords.shadowswords

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.SurfaceView
import com.swordfish.libretrodroid.GLRetroView
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.YuvHelper
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max

/**
 * Native multiplayer host. Speaks the site's netplay protocol (HTTP
 * signalling on /np/room + /np/sig, datachannels "np" and "npi", inputs
 * {t:"i",p,i,v,s} with EmulatorJS RetroPad indices) in "player stream" mode:
 * the phone runs the only emulator and streams its screen; guests (the web
 * player on a phone or PC) send their button presses back. Players 2-4.
 */
class NativeNetplay(
    private val ctx: Context,
    /** RECORD_AUDIO granted: send the game's sound (the mic itself is never sent). */
    private val withAudio: Boolean,
    private val api: RvApi,
    private val view: () -> GLRetroView?,
    private val cfg: JSONObject,
    private val onStatus: (String) -> Unit,
) {
    private val tag = "RVNet"
    private val cid = "n" + java.lang.Long.toHexString(System.nanoTime() xor (Math.random() * 1e15).toLong()).takeLast(10)
    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var alive = false
    var room: String? = null; private set
    private var after = 0
    private var offerGen = 0L
    private lateinit var factory: PeerConnectionFactory
    private val egl = EglBase.create()
    private lateinit var source: VideoSource
    private lateinit var track: VideoTrack
    private var audioTrack: org.webrtc.AudioTrack? = null
    private var tapBuf = ShortArray(0)
    private var ice: List<PeerConnection.IceServer> = emptyList()

    private inner class Peer(val cid: String?, val slot: Int) {
        var pc: PeerConnection? = null
        var dc: DataChannel? = null
        var dci: DataChannel? = null
        val pendingIce = mutableListOf<IceCandidate>()
        val at = SystemClock.elapsedRealtime()
        var linked = false
    }
    /** Player 2's link (offer sent untargeted, like the web host) + extras keyed by cid. */
    private var primary: Peer? = null
    private var primaryGuest: String? = null
    private val extras = ConcurrentHashMap<String, Peer>()
    private val rxSeq = ConcurrentHashMap<String, Long>()
    @Volatile var linkedPlayers = 0; private set

    fun start(onRoom: (String) -> Unit) {
        alive = true
        io.execute {
            try {
                ice = loadIce()
                PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext).createInitializationOptions())
                val adm = if (withAudio && AudioTap.available) org.webrtc.audio.JavaAudioDeviceModule.builder(ctx)
                    .setUseStereoInput(true).setInputSampleRate(48000)
                    .setAudioBufferCallback { buf, _, ch, sr, bytes, t -> fillGameAudio(buf, ch, sr, bytes); t }
                    .createAudioDeviceModule() else null
                if (adm != null) AudioTap.enable(true)
                factory = PeerConnectionFactory.builder()
                    .apply { if (adm != null) setAudioDeviceModule(adm) }
                    .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
                    // Without a decoder factory a send-recv video m-line has no
                    // codecs in common and is offered with port 0 (no video).
                    .setVideoDecoderFactory(org.webrtc.DefaultVideoDecoderFactory(egl.eglBaseContext))
                    .createPeerConnectionFactory()
                source = factory.createVideoSource(false)
                track = factory.createVideoTrack("v0", source)
                if (adm != null) {
                    val ac = MediaConstraints().apply {
                        // Game audio, not speech: no echo cancelling / noise suppression / gain.
                        for (k in listOf("googEchoCancellation", "googNoiseSuppression", "googAutoGainControl", "googHighpassFilter"))
                            mandatory.add(MediaConstraints.KeyValuePair(k, "false"))
                    }
                    audioTrack = factory.createAudioTrack("a0", factory.createAudioSource(ac))
                }
                val body = JSONObject().put("sys", cfg.optString("sys")).put("file", cfg.optString("file"))
                    .put("name", cfg.optString("title")).put("cid", cid)
                val r = api.postJson("/np/room", body)
                val id = r.optString("id")
                if (id.isEmpty()) throw IllegalStateException(r.optString("error", "room server refused"))
                room = id; Log.i(tag, "hosting room $id")
                onRoom(id)
                capture.start()
                primary = newPeer(null, 1)
                poll()
            } catch (e: Exception) {
                Log.w(tag, "host failed", e); onStatus("Multiplayer couldn't start: ${e.message}")
            }
        }
    }

    fun stop() {
        if (!alive) return
        alive = false
        capture.stop()
        runCatching { if (AudioTap.available) AudioTap.enable(false) }
        io.execute {
            runCatching { primary?.pc?.close() }
            extras.values.forEach { runCatching { it.pc?.close() } }
            extras.clear()
            runCatching { room?.let { api.postJson("/np/sig", JSONObject().put("room", it).put("from", cid).put("payload", JSONObject().put("bye", true))) } }
        }
        io.shutdown()
    }

    private fun loadIce(): List<PeerConnection.IceServer> {
        val out = mutableListOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer(),
        )
        runCatching {
            val arr = api.getJson("/np/ice").optJSONArray("iceServers") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val s = arr.getJSONObject(i)
                val urls = s.opt("urls")
                val list = if (urls is JSONArray) (0 until urls.length()).map { urls.getString(it) } else listOf(urls.toString())
                val b = PeerConnection.IceServer.builder(list)
                if (s.has("username")) b.setUsername(s.getString("username"))
                if (s.has("credential")) b.setPassword(s.getString("credential"))
                out += b.createIceServer()
            }
        }
        return out
    }

    // ---- signalling ----
    private fun send(payload: JSONObject, to: String?) {
        val r = room ?: return
        val b = JSONObject().put("room", r).put("from", cid).put("payload", payload)
        if (to != null) b.put("to", to)
        runCatching { api.postJson("/np/sig", b) }.onFailure { Log.w(tag, "sig send: ${it.message}") }
    }

    private fun poll() {
        if (!alive) return
        val r = room ?: return
        val d = runCatching { api.getJson("/np/sig?room=${RvApi.enc(r)}&after=$after&cid=${RvApi.enc(cid)}") }.getOrNull()
        if (d != null && !d.has("error")) {
            if (d.has("after")) after = d.optInt("after", after)
            val guests = d.optJSONArray("guests") ?: JSONArray()
            val live = (0 until guests.length()).map { guests.getJSONObject(it) }
            val liveIds = live.map { it.optString("cid") }.toSet()
            for ((k, p) in extras) if (k !in liveIds) { runCatching { p.pc?.close() }; extras.remove(k) }
            val g = d.optString("guest").takeIf { it.isNotEmpty() }
            if (g != null && primaryGuest != null && g != primaryGuest) {
                Log.i(tag, "new Player 2, re-offering"); runCatching { primary?.pc?.close() }; primary = newPeer(null, 1)
            }
            if (g != null) primaryGuest = g
            for (x in live) {
                val slot = x.optInt("slot"); val id = x.optString("cid")
                if (slot > 1 && !extras.containsKey(id)) extras[id] = newPeer(id, slot)
            }
            val msgs = d.optJSONArray("msgs") ?: JSONArray()
            for (i in 0 until msgs.length()) runCatching { handle(msgs.getJSONObject(i)) }
        }
        updateLinked()
        Handler(android.os.Looper.getMainLooper()).postDelayed({ if (alive) io.execute { poll() } }, if (linkedPlayers > 0) 1500 else 700)
    }

    private fun peerFor(from: String): Peer? =
        if (from == primaryGuest || primaryGuest == null) primary else extras[from]

    private fun handle(m: JSONObject) {
        val from = m.optString("from")
        if (from == cid) return
        val pl = m.optJSONObject("payload") ?: return
        val p = peerFor(from) ?: return
        val pc = p.pc ?: return
        if (pl.optBoolean("hello")) {
            if (p.linked && SystemClock.elapsedRealtime() - p.at > 5000) {
                Log.i(tag, "player ${p.slot + 1} is back, new link")
                runCatching { pc.close() }
                if (p === primary) primary = newPeer(null, 1) else extras[from] = newPeer(from, p.slot)
            }
            return
        }
        pl.optJSONObject("sdp")?.let { sdp ->
            if (sdp.optString("type") != "answer") return@let
            val gen = pl.optLong("gen", 0)
            if (p === primary && gen != 0L && gen != offerGen) return@let
            if (pc.signalingState() != PeerConnection.SignalingState.HAVE_LOCAL_OFFER) return@let
            pc.setRemoteDescription(Sdp { p.pendingIce.forEach { pc.addIceCandidate(it) }; p.pendingIce.clear() },
                SessionDescription(SessionDescription.Type.ANSWER, sdp.getString("sdp")))
        }
        pl.optJSONObject("ice")?.let { c ->
            val cand = IceCandidate(c.optString("sdpMid"), c.optInt("sdpMLineIndex"), c.optString("candidate"))
            if (cand.sdp.isNullOrEmpty()) return@let
            if (pc.remoteDescription == null) p.pendingIce += cand else pc.addIceCandidate(cand)
        }
    }

    private fun newPeer(to: String?, slot: Int): Peer {
        val p = Peer(to, slot)
        val conf = PeerConnection.RTCConfiguration(ice).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val pc = factory.createPeerConnection(conf, object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) {
                io.execute { send(JSONObject().put("ice", JSONObject().put("candidate", c.sdp).put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex)), to) }
            }
            override fun onConnectionChange(s: PeerConnection.PeerConnectionState) {
                Log.i(tag, "player ${slot + 1} link $s")
                if (s == PeerConnection.PeerConnectionState.FAILED && alive) io.execute {
                    runCatching { p.pc?.close() }
                    if (p === primary) primary = newPeer(null, 1) else if (to != null && extras[to] === p) extras[to] = newPeer(to, slot)
                }
            }
            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onAddStream(s: MediaStream) {}
            override fun onRemoveStream(s: MediaStream) {}
            override fun onDataChannel(dc: DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver, s: Array<out MediaStream>) {}
        }) ?: throw IllegalStateException("WebRTC unavailable")
        p.pc = pc
        val tr = pc.addTransceiver(track, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("hoststream")))
        val sender = tr.sender
        audioTrack?.let { pc.addTransceiver(it, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("hoststream"))) }
        runCatching {
            val prm = sender.parameters
            prm.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            prm.encodings.firstOrNull()?.apply { maxBitrateBps = 2_500_000; maxFramerate = 60 }
            sender.parameters = prm
        }
        p.dc = pc.createDataChannel("np", DataChannel.Init().apply { ordered = true }).also { bindDc(p, it, reliable = true) }
        p.dci = pc.createDataChannel("npi", DataChannel.Init().apply { ordered = false; maxRetransmits = 0 }).also { bindDc(p, it, reliable = false) }
        pc.createOffer(Sdp(onCreate = { desc ->
            pc.setLocalDescription(Sdp {
                io.execute {
                    // Give ICE a moment so the offer carries candidates (web host does the same).
                    Thread.sleep(900)
                    val d = pc.localDescription ?: return@execute
                    val payload = JSONObject().put("sdp", JSONObject().put("type", "offer").put("sdp", d.description))
                    if (to == null) { offerGen = max(offerGen + 1, System.currentTimeMillis()); payload.put("gen", offerGen) }
                    send(payload, to)
                }
            }, desc)
        }), MediaConstraints())
        return p
    }

    private fun bindDc(p: Peer, dc: DataChannel, reliable: Boolean) {
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(l: Long) {}
            override fun onStateChange() {
                if (reliable && dc.state() == DataChannel.State.OPEN) {
                    p.linked = true
                    sendText(dc, JSONObject().put("t", "ready").put("r", true).put("role", "host"))
                    onStatus("Player ${p.slot + 1} joined")
                    updateLinked()
                } else if (reliable && dc.state() == DataChannel.State.CLOSED) {
                    p.linked = false; updateLinked()
                    if (alive) onStatus("Player ${p.slot + 1} left")
                }
            }
            override fun onMessage(b: DataChannel.Buffer) {
                if (b.binary) return
                val bytes = ByteArray(b.data.remaining()).also { b.data.get(it) }
                val m = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return
                when (m.optString("t")) {
                    "i" -> applyInput(m, p.slot)
                    "ping" -> sendText(dc, JSONObject().put("t", "pong").put("ts", m.opt("ts")))
                    "mode" -> if (!m.optBoolean("video", true)) onStatus("Player ${p.slot + 1} couldn't show the video")
                }
            }
        })
    }

    private fun sendText(dc: DataChannel, o: JSONObject) {
        runCatching { dc.send(DataChannel.Buffer(ByteBuffer.wrap(o.toString().toByteArray()), false)) }
    }

    private fun updateLinked() {
        linkedPlayers = (listOfNotNull(primary) + extras.values).count { it.linked }
    }

    // ---- audio: overwrite WebRTC's record buffer with the game's output ----
    private var srcAcc = 0.0

    /** Runs on WebRTC's record thread every 10 ms. The mic samples are discarded. */
    private fun fillGameAudio(buf: ByteBuffer, ch: Int, sr: Int, bytes: Int) {
        val out = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN); out.position(0)
        val frames = bytes / 2 / ch
        if (frames <= 0) return
        // Take exactly the game frames that cover this 10 ms (fraction carried over).
        srcAcc += frames * (AudioTap.rate().coerceAtLeast(8000).toDouble() / sr)
        val n = srcAcc.toInt(); srcAcc -= n
        if (tapBuf.size != n * 2) tapBuf = ShortArray(n * 2)
        val got = if (n > 0) AudioTap.read(tapBuf) / 2 else 0
        for (f in 0 until frames) {
            val i = if (n > 0) (f.toLong() * n / frames).toInt() else 0
            val l: Int; val r: Int
            if (i < got) { l = tapBuf[i * 2].toInt(); r = tapBuf[i * 2 + 1].toInt() } else { l = 0; r = 0 }
            if (ch == 1) out.putShort(((l + r) / 2).toShort()) else { out.putShort(l.toShort()); out.putShort(r.toShort()) }
        }
    }

    // ---- inputs: EmulatorJS RetroPad indices -> LibretroDroid ----
    private val keyFor = mapOf(
        0 to KeyEvent.KEYCODE_BUTTON_B, 1 to KeyEvent.KEYCODE_BUTTON_Y, 2 to KeyEvent.KEYCODE_BUTTON_SELECT,
        3 to KeyEvent.KEYCODE_BUTTON_START, 4 to KeyEvent.KEYCODE_DPAD_UP, 5 to KeyEvent.KEYCODE_DPAD_DOWN,
        6 to KeyEvent.KEYCODE_DPAD_LEFT, 7 to KeyEvent.KEYCODE_DPAD_RIGHT, 8 to KeyEvent.KEYCODE_BUTTON_A,
        9 to KeyEvent.KEYCODE_BUTTON_X, 10 to KeyEvent.KEYCODE_BUTTON_L1, 11 to KeyEvent.KEYCODE_BUTTON_R1,
        12 to KeyEvent.KEYCODE_BUTTON_L2, 13 to KeyEvent.KEYCODE_BUTTON_R2, 14 to KeyEvent.KEYCODE_BUTTON_THUMBL,
        15 to KeyEvent.KEYCODE_BUTTON_THUMBR,
    )
    /** [port][0..7] analog halves: LX+, LX-, LY+, LY-, RX+, RX-, RY+, RY-. */
    private val axes = Array(4) { FloatArray(8) }
    private var rxCount = 0

    private fun applyInput(m: JSONObject, slot: Int) {
        val i = m.optInt("i", -1); val v = m.optInt("v", 0); val s = m.optLong("s", 0)
        val port = slot.coerceIn(1, 3)
        val key = "$port:$i"
        if (s > 0) { if ((rxSeq[key] ?: 0) >= s) return; rxSeq[key] = s }
        val gv = view() ?: return
        if (++rxCount == 1 || rxCount % 50 == 0) Log.i(tag, "input from player ${port + 1}: #$rxCount i=$i v=$v")
        val code = keyFor[i]
        if (code != null) {
            gv.sendKeyEvent(if (v != 0) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, code, port)
        } else if (i in 16..23) {
            val a = axes[port]
            a[i - 16] = (abs(v) / 32767f).coerceIn(0f, 1f)
            if (i < 20) gv.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_LEFT, a[0] - a[1], a[2] - a[3], port)
            else gv.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, a[4] - a[5], a[6] - a[7], port)
        }
    }

    // ---- video: copy the game area of the GL surface at up to 60 fps ----
    private val capture = object {
        private var thread: HandlerThread? = null
        private var h: Handler? = null
        private var crop: Rect? = null
        private var bmp: Bitmap? = null
        private var buf: ByteBuffer? = null
        private var lastCrop = 0L
        @Volatile private var running = false

        fun start() {
            running = true
            thread = HandlerThread("rv-capture").also { it.start() }
            h = Handler(thread!!.looper)
            h!!.post { tick() }
        }
        fun stop() { running = false; thread?.quitSafely() }

        private fun tick() {
            if (!running) return
            val t0 = SystemClock.elapsedRealtime()
            val v = view() as? SurfaceView
            if (v == null || v.width == 0 || linkedPlayers == 0) { h?.postDelayed({ tick() }, 100); return }
            if (crop == null || t0 - lastCrop > 5000) { findCrop(v); lastCrop = t0 }
            val c = crop ?: run { h?.postDelayed({ tick() }, 200); return }
            // At most 480 lines (as the web host): plenty for 240p consoles.
            val scale = max(1f, c.height() / 480f)
            val w = ((c.width() / scale).toInt() / 2) * 2
            val hgt = ((c.height() / scale).toInt() / 2) * 2
            if (bmp?.width != w || bmp?.height != hgt) {
                bmp = Bitmap.createBitmap(w, hgt, Bitmap.Config.ARGB_8888)
                buf = ByteBuffer.allocateDirect(w * hgt * 4).order(ByteOrder.nativeOrder())
            }
            val b = bmp!!
            try {
                PixelCopy.request(v, c, b, { res ->
                    if (res == PixelCopy.SUCCESS) push(b)
                    val wait = 16 - (SystemClock.elapsedRealtime() - t0)
                    h?.postDelayed({ tick() }, max(0L, wait))
                }, h!!)
            } catch (e: Exception) { h?.postDelayed({ tick() }, 200) }
        }

        private fun push(b: Bitmap) {
            val bb = buf ?: return
            bb.rewind(); b.copyPixelsToBuffer(bb); bb.rewind()
            val i420 = JavaI420Buffer.allocate(b.width, b.height)
            // Bitmap ARGB_8888 is R,G,B,A in memory = libyuv "ABGR".
            YuvHelper.ABGRToI420(bb, b.width * 4, i420.dataY, i420.strideY, i420.dataU, i420.strideU, i420.dataV, i420.strideV, b.width, b.height)
            val f = VideoFrame(i420, 0, SystemClock.elapsedRealtimeNanos())
            source.capturerObserver.onFrameCaptured(f)
            f.release()
        }

        /** The game is letterboxed inside the view; find the non-black area. */
        private fun findCrop(v: SurfaceView) {
            val sw = 240; val sh = max(2, sw * v.height / v.width)
            val small = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
            val lock = Object(); var ok = false
            synchronized(lock) {
                PixelCopy.request(v, small, { r -> synchronized(lock) { ok = r == PixelCopy.SUCCESS; lock.notifyAll() } }, Handler(android.os.Looper.getMainLooper()))
                runCatching { lock.wait(500) }
            }
            if (!ok) return
            fun lit(x: Int, y: Int) = small.getPixel(x, y).let { Color.red(it) + Color.green(it) + Color.blue(it) > 24 }
            var x0 = sw; var x1 = -1; var y0 = sh; var y1 = -1
            for (y in 0 until sh step 2) for (x in 0 until sw) if (lit(x, y)) { if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y }
            if (x1 <= x0 || y1 <= y0) return
            val fx = v.width / sw.toFloat(); val fy = v.height / sh.toFloat()
            val r = Rect((x0 * fx).toInt(), (y0 * fy).toInt(), ((x1 + 1) * fx).toInt().coerceAtMost(v.width), ((y1 + 1) * fy).toInt().coerceAtMost(v.height))
            // Only grow/shrink on a real change (dark scenes would otherwise shrink it).
            val old = crop
            if (old == null || r.width() > old.width() * 1.05 || r.height() > old.height() * 1.05) crop = r
        }
    }

    private class Sdp(val onCreate: (SessionDescription) -> Unit = {}, val onSet: () -> Unit = {}) : SdpObserver {
        constructor(onSet: () -> Unit) : this({}, onSet)
        override fun onCreateSuccess(d: SessionDescription) = onCreate(d)
        override fun onSetSuccess() = onSet()
        override fun onCreateFailure(e: String?) { Log.w("RVNet", "sdp create: $e") }
        override fun onSetFailure(e: String?) { Log.w("RVNet", "sdp set: $e") }
    }
}
