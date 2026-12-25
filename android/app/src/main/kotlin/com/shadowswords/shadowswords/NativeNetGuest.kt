package com.shadowswords.shadowswords

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import com.swordfish.libretrodroid.GLRetroView
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RendererCommon
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Native multiplayer guest: joins a room hosted by RetroVerse (the native
 * player or the web player in "player stream" mode), shows the host's video
 * and sends this phone's buttons as {t:"i",p,i,v,s} with EmulatorJS RetroPad
 * indices, exactly like the web guest. No emulator runs here.
 */
class NativeNetGuest(
    private val ctx: Context,
    private val api: RvApi,
    private val room: String,
    private val onStatus: (String) -> Unit,
) {
    private val tag = "RVNetGuest"
    private val cid = "n" + java.lang.Long.toHexString(System.nanoTime() xor (Math.random() * 1e15).toLong()).takeLast(10)
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var alive = false
    private var after = 0
    private var slot = 1
    private var answeredGen = 0L
    private var answeredSdp = ""
    private val egl = EglBase.create()
    private lateinit var factory: PeerConnectionFactory
    private var pc: PeerConnection? = null
    private var dc: DataChannel? = null
    private var dci: DataChannel? = null
    private val pendingIce = mutableListOf<IceCandidate>()
    private var seq = 0L
    private var ticks = 0
    private val last = ConcurrentHashMap<Int, Int>()
    var renderer: SurfaceViewRenderer? = null; private set
    @Volatile var linked = false; private set
    @Volatile var rtt = -1L; private set

    /** Must be called on the main thread; returns the video view to add to the layout. */
    fun createView(): SurfaceViewRenderer {
        val r = SurfaceViewRenderer(ctx)
        r.init(egl.eglBaseContext, null)
        r.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        r.setEnableHardwareScaler(true)
        renderer = r
        return r
    }

    fun start() {
        alive = true
        io.execute {
            try {
                PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext).createInitializationOptions())
                factory = PeerConnectionFactory.builder()
                    .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
                    .createPeerConnectionFactory()
                val info = api.getJson("/np/sig?room=${RvApi.enc(room)}&cid=${RvApi.enc(cid)}")
                if (info.has("error")) throw IllegalStateException("this room has closed")
                if (info.optBoolean("full")) throw IllegalStateException("this room is full (4 players)")
                send(JSONObject().put("hello", true))
                onStatus("Waiting for the host…")
                poll()
            } catch (e: Exception) {
                Log.w(tag, "join failed", e); onStatus("Couldn't join: ${e.message}")
            }
        }
        keepAlive()
    }

    fun stop() {
        alive = false
        io.execute { runCatching { pc?.close() } }
        io.shutdown()
        runCatching { renderer?.release() }
    }

    private fun send(payload: JSONObject) {
        val b = JSONObject().put("room", room).put("from", cid).put("payload", payload)
        runCatching { api.postJson("/np/sig", b) }.onFailure { Log.w(tag, "sig send: ${it.message}") }
    }

    private fun poll() {
        if (!alive) return
        val d = runCatching { api.getJson("/np/sig?room=${RvApi.enc(room)}&after=$after&cid=${RvApi.enc(cid)}") }.getOrNull()
        if (d != null) {
            if (d.has("error")) { onStatus("The host closed the room."); alive = false; return }
            if (d.has("after")) after = d.optInt("after", after)
            if (!d.isNull("slot")) slot = d.optInt("slot", slot)
            if (d.optLong("hostGone") > 0 && !linked) onStatus("The host left. Waiting in case they come back…")
            val msgs = d.optJSONArray("msgs") ?: JSONArray()
            // Only the newest offer and what follows it (an older one would wedge the link).
            var lastOffer = -1
            for (i in 0 until msgs.length()) if (msgs.getJSONObject(i).optJSONObject("payload")?.optJSONObject("sdp")?.optString("type") == "offer") lastOffer = i
            for (i in maxOf(0, lastOffer) until msgs.length()) runCatching { handle(msgs.getJSONObject(i)) }.onFailure { Log.w(tag, "sig: ${it.message}") }
        }
        main.postDelayed({ if (alive) io.execute { poll() } }, if (linked) 1500 else 600)
    }

    private fun handle(m: JSONObject) {
        val pl = m.optJSONObject("payload") ?: return
        if (m.optString("from") == cid) return
        pl.optJSONObject("sdp")?.let { sdp ->
            if (sdp.optString("type") != "offer") return@let
            val gen = pl.optLong("gen", 0)
            val text = sdp.getString("sdp")
            if (gen != 0L && gen <= answeredGen) return@let
            if (gen == 0L && text == answeredSdp) return@let
            answeredGen = if (gen != 0L) gen else answeredGen; answeredSdp = text
            // Every new offer is a fresh link from the host: start clean.
            runCatching { pc?.close() }
            pendingIce.clear()
            val p = newPc()
            p.setRemoteDescription(Sdp(onSet = {
                pendingIce.forEach { p.addIceCandidate(it) }; pendingIce.clear()
                p.createAnswer(Sdp(onCreate = { ans ->
                    p.setLocalDescription(Sdp(onSet = {
                        io.execute {
                            val ld = p.localDescription ?: return@execute
                            val out = JSONObject().put("sdp", JSONObject().put("type", "answer").put("sdp", ld.description))
                            if (gen != 0L) out.put("gen", gen)
                            send(out)
                        }
                    }), ans)
                }), MediaConstraints())
            }), SessionDescription(SessionDescription.Type.OFFER, text))
        }
        pl.optJSONObject("ice")?.let { c ->
            val cand = IceCandidate(c.optString("sdpMid"), c.optInt("sdpMLineIndex"), c.optString("candidate"))
            if (cand.sdp.isNullOrEmpty()) return@let
            val p = pc
            if (p?.remoteDescription == null) pendingIce += cand else p.addIceCandidate(cand)
        }
        if (pl.optBoolean("bye")) onStatus("The host ended the game.")
    }

    private fun newPc(): PeerConnection {
        val ice = mutableListOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer(),
        )
        runCatching {
            val arr = api.getJson("/np/ice").optJSONArray("iceServers") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val s = arr.getJSONObject(i); val u = s.opt("urls")
                val list = if (u is JSONArray) (0 until u.length()).map { u.getString(it) } else listOf(u.toString())
                val b = PeerConnection.IceServer.builder(list)
                if (s.has("username")) b.setUsername(s.getString("username"))
                if (s.has("credential")) b.setPassword(s.getString("credential"))
                ice += b.createIceServer()
            }
        }
        val conf = PeerConnection.RTCConfiguration(ice).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
        val p = factory.createPeerConnection(conf, object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) {
                io.execute { send(JSONObject().put("ice", JSONObject().put("candidate", c.sdp).put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex))) }
            }
            override fun onConnectionChange(s: PeerConnection.PeerConnectionState) {
                Log.i(tag, "link $s")
                if (s == PeerConnection.PeerConnectionState.FAILED || s == PeerConnection.PeerConnectionState.DISCONNECTED) {
                    linked = false
                    if (alive) { onStatus("Connection lost, reconnecting…"); io.execute { send(JSONObject().put("hello", true)) } }
                }
            }
            override fun onAddTrack(r: RtpReceiver, s: Array<out MediaStream>) {
                (r.track() as? VideoTrack)?.let { t -> main.post { renderer?.let { t.addSink(it) } } }
            }
            override fun onDataChannel(ch: DataChannel) {
                if (ch.label() == "npi") dci = ch else { dc = ch; bindDc(ch) }
            }
            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onAddStream(s: MediaStream) {}
            override fun onRemoveStream(s: MediaStream) {}
            override fun onRenegotiationNeeded() {}
        }) ?: throw IllegalStateException("WebRTC unavailable")
        pc = p
        return p
    }

    private fun bindDc(ch: DataChannel) {
        ch.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(l: Long) {}
            override fun onStateChange() {
                if (ch.state() == DataChannel.State.OPEN) {
                    linked = true
                    text(ch, JSONObject().put("t", "ready").put("r", true).put("role", "guest"))
                    onStatus("Linked: you are Player ${slot + 1}")
                } else if (ch.state() == DataChannel.State.CLOSED) linked = false
            }
            override fun onMessage(b: DataChannel.Buffer) {
                if (b.binary) return
                val bytes = ByteArray(b.data.remaining()).also { b.data.get(it) }
                val m = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return
                when (m.optString("t")) {
                    "ping" -> text(ch, JSONObject().put("t", "pong").put("ts", m.opt("ts")))
                    "pong" -> rtt = System.currentTimeMillis() - m.optLong("ts")
                }
            }
        })
    }

    private fun text(ch: DataChannel?, o: JSONObject) {
        ch ?: return
        if (ch.state() != DataChannel.State.OPEN) return
        runCatching { ch.send(DataChannel.Buffer(ByteBuffer.wrap(o.toString().toByteArray()), false)) }
    }

    // ---- input: Android keycodes / motion -> EmulatorJS RetroPad indices ----
    private val indexFor = mapOf(
        KeyEvent.KEYCODE_BUTTON_B to 0, KeyEvent.KEYCODE_BUTTON_Y to 1, KeyEvent.KEYCODE_BUTTON_SELECT to 2,
        KeyEvent.KEYCODE_BUTTON_START to 3, KeyEvent.KEYCODE_DPAD_UP to 4, KeyEvent.KEYCODE_DPAD_DOWN to 5,
        KeyEvent.KEYCODE_DPAD_LEFT to 6, KeyEvent.KEYCODE_DPAD_RIGHT to 7, KeyEvent.KEYCODE_BUTTON_A to 8,
        KeyEvent.KEYCODE_BUTTON_X to 9, KeyEvent.KEYCODE_BUTTON_L1 to 10, KeyEvent.KEYCODE_BUTTON_R1 to 11,
        KeyEvent.KEYCODE_BUTTON_L2 to 12, KeyEvent.KEYCODE_BUTTON_R2 to 13, KeyEvent.KEYCODE_BUTTON_THUMBL to 14,
        KeyEvent.KEYCODE_BUTTON_THUMBR to 15,
    )

    private fun input(i: Int, v: Int) {
        if (last[i] == v) return
        last[i] = v
        val o = JSONObject().put("t", "i").put("p", slot).put("i", i).put("v", v).put("s", ++seq)
        text(if (dci?.state() == DataChannel.State.OPEN) dci else dc, o)
    }

    fun key(action: Int, code: Int) {
        val i = indexFor[code] ?: return
        if (action == KeyEvent.ACTION_DOWN || action == KeyEvent.ACTION_UP) input(i, if (action == KeyEvent.ACTION_DOWN) 1 else 0)
    }

    fun motion(source: Int, x: Float, y: Float) {
        when (source) {
            GLRetroView.MOTION_SOURCE_DPAD -> {
                input(6, if (x < -0.5f) 1 else 0); input(7, if (x > 0.5f) 1 else 0)
                input(4, if (y < -0.5f) 1 else 0); input(5, if (y > 0.5f) 1 else 0)
            }
            GLRetroView.MOTION_SOURCE_ANALOG_LEFT, GLRetroView.MOTION_SOURCE_ANALOG_RIGHT -> {
                val b = if (source == GLRetroView.MOTION_SOURCE_ANALOG_LEFT) 16 else 20
                fun q(f: Float) = (f.coerceIn(0f, 1f) * 32767).roundToInt().let { if (it < 3000) 0 else it }
                input(b, q(x)); input(b + 1, q(-x)); input(b + 2, q(y)); input(b + 3, q(-y))
            }
        }
    }

    /** Unreliable input can drop a release; resend held values (the web guest does the same). */
    private fun keepAlive() {
        main.postDelayed({
            if (!alive) return@postDelayed
            for ((i, v) in last) if (v != 0) text(if (dci?.state() == DataChannel.State.OPEN) dci else dc,
                JSONObject().put("t", "i").put("p", slot).put("i", i).put("v", v).put("s", ++seq))
            if (linked && ++ticks % 10 == 0) text(dc, JSONObject().put("t", "ping").put("ts", System.currentTimeMillis()))
            keepAlive()
        }, 200)
    }

    private class Sdp(val onCreate: (SessionDescription) -> Unit = {}, val onSet: () -> Unit = {}) : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) = onCreate(d)
        override fun onSetSuccess() = onSet()
        override fun onCreateFailure(e: String?) { Log.w("RVNetGuest", "sdp create: $e") }
        override fun onSetFailure(e: String?) { Log.w("RVNetGuest", "sdp set: $e") }
    }
}
