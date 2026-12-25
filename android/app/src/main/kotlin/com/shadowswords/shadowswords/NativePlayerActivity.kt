package com.shadowswords.shadowswords

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.flowWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.swordfish.libretrodroid.GLRetroView
import com.swordfish.libretrodroid.GLRetroViewData
import com.swordfish.libretrodroid.ShaderConfig
import com.swordfish.libretrodroid.Variable
import com.swordfish.radialgamepad.library.RadialGamePad
import com.swordfish.radialgamepad.library.event.Event
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Native emulator player. The site (in the app) hands a game over through the
 * SSNative channel; this activity downloads the ROM, the game's own save
 * (battery RAM) from the RetroVerse server, runs the libretro core natively
 * (LibretroDroid), and uploads the save again while playing and on exit.
 *
 * Why: the app's WebView ran Mario Kart 64 at ~37 fps on an S24 Ultra (its
 * in-process GPU path), where a native core runs at full speed.
 */
class NativePlayerActivity : ComponentActivity() {

    companion object {
        const val EXTRA_CONFIG = "config"
        const val EXTRA_RESULT = "result"
        private const val TAG = "RVNative"
        /** The running player, so a second request can't stack another one. */
        @Volatile var current: NativePlayerActivity? = null
        fun keyOf(cfg: JSONObject) = cfg.optString("sys") + "/" + cfg.optString("file")
    }

    val gameKey: String get() = keyOf(cfg)

    private lateinit var cfg: JSONObject
    private lateinit var system: NativeSystems.Sys
    private lateinit var api: RvApi
    private lateinit var root: FrameLayout
    private var retroView: GLRetroView? = null
    private var status: TextView? = null
    private var srmVersion: String? = null
    private var srmLastHash = 0L
    private var srmJob: Job? = null
    private var frames = 0
    private var fpsLog = mutableListOf<Int>()
    private var exiting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        setContentView(root)

        cfg = JSONObject(intent.getStringExtra(EXTRA_CONFIG) ?: "{}")
        current?.let { if (it !== this) it.saveAndClose() }
        current = this
        val sys = NativeSystems.forSite(cfg.optString("sys"), cfg.optString("core"))
        if (sys == null) { finishWith("unsupported"); return }
        system = sys
        api = RvApi(cfg.optString("origin"), cfg.optString("auth"), cfg.optString("token"))

        showStatus("Getting ${cfg.optString("title", "the game")} ready…")
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = askExit()
        })
        lifecycleScope.launch { prepareAndStart() }
    }

    // --- loading ---------------------------------------------------------------

    private fun showStatus(text: String, progress: Boolean = true) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        if (progress) box.addView(ProgressBar(this))
        val tv = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER
            setPadding(32, 24, 32, 24); this.text = text
        }
        box.addView(tv)
        if (!progress) box.addView(Button(this).apply {
            this.text = "Back"; setOnClickListener { finishWith("error") }
        })
        root.removeAllViews()
        root.addView(box, FrameLayout.LayoutParams(-1, -1))
        status = tv
    }

    private suspend fun prepareAndStart() {
        try {
            val core = withContext(Dispatchers.IO) {
                NativeCores.ensure(this@NativePlayerActivity, system) { msg -> runOnUiThread { status?.text = msg } }
            }
            val sysDir = File(filesDir, "libretro/system").apply { mkdirs() }
            withContext(Dispatchers.IO) { api.ensureBios(sysDir, cfg.optString("bios")) }
            val file = cfg.optString("file")
            val archive = Regex("\\.(zip|7z|rar)$", RegexOption.IGNORE_CASE).containsMatchIn(file)
            val rom = withContext(Dispatchers.IO) {
                if (archive && !system.keepArchive) api.downloadUnpacked(cacheDir, cfg.optString("sys"), file) { got, total ->
                    runOnUiThread { status?.text = if (total > 0) "Downloading game… ${got * 100 / total}%" else "Downloading game…" }
                } else
                api.downloadRom(cacheDir, cfg.optString("sys"), cfg.optString("file"), cfg.optString("romPath")) { got, total ->
                    runOnUiThread {
                        status?.text = if (total > 0) "Downloading game… ${got * 100 / total}%"
                        else "Downloading game… ${got / 1048576} MB"
                    }
                }
            }
            val srm = withContext(Dispatchers.IO) {
                if (cfg.optBoolean("signedIn")) api.getSrm(cfg.optString("sys"), cfg.optString("file")) else null
            }
            srmVersion = srm?.second
            srmLastHash = srm?.first?.let { hash(it) } ?: 0L
            start(core, rom, srm?.first)
        } catch (e: Exception) {
            Log.w(TAG, "start failed", e)
            showStatus("Couldn't start the game: ${e.message ?: e.javaClass.simpleName}", progress = false)
        }
    }

    private fun start(core: String, rom: File, srm: ByteArray?) {
        val sysDir = File(filesDir, "libretro/system").apply { mkdirs() }
        val saveDir = File(filesDir, "libretro/saves").apply { mkdirs() }
        val data = GLRetroViewData(this).apply {
            coreFilePath = core
            gameFilePath = rom.absolutePath
            systemDirectory = sysDir.absolutePath
            savesDirectory = saveDir.absolutePath
            variables = system.variables.map { Variable(it.key, it.value) }.toTypedArray()
            saveRAMState = srm
            shader = ShaderConfig.Default
            rumbleEventsEnabled = false
            preferLowLatencyAudio = true
        }
        val view = GLRetroView(this, data)
        retroView = view
        lifecycle.addObserver(view)
        root.removeAllViews()
        root.addView(view, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        view.isFocusable = true
        view.requestFocus()

        NativePads.attach(this, root, system.pad) { ev ->
            when (ev) {
                is Event.Button -> {
                    if (ev.id == KeyEvent.KEYCODE_BUTTON_MODE) { if (ev.action == KeyEvent.ACTION_DOWN) askExit() }
                    else view.sendKeyEvent(ev.action, ev.id)
                }
                is Event.Direction -> view.sendMotionEvent(ev.id, ev.xAxis, ev.yAxis)
                else -> {}
            }
        }
        root.addView(TextView(this).apply {
            text = "✕"; setTextColor(0xCCFFD23D.toInt()); textSize = 20f
            setPadding(36, 24, 36, 24)
            setOnClickListener { askExit() }
        }, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))

        lifecycleScope.launch {
            view.getGLRetroErrors().flowWithLifecycle(lifecycle, Lifecycle.State.RESUMED).collect {
                showStatus("The emulator stopped (error $it).", progress = false)
            }
        }
        lifecycleScope.launch {
            view.getGLRetroEvents().collect { if (it is GLRetroView.GLRetroEvents.FrameRendered) frames++ }
        }
        lifecycleScope.launch {
            var last = frames
            while (isActive) {
                delay(5000)
                val fps = (frames - last) / 5; last = frames
                fpsLog.add(fps)
                Log.i(TAG, "fps=$fps sys=${system.alias}")
            }
        }
        if (cfg.optBoolean("signedIn")) srmJob = lifecycleScope.launch {
            while (isActive) { delay(60000); uploadSrm(false) }
        }
    }

    // --- input from Bluetooth / USB pads ---------------------------------------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val v = retroView
        val k = event.keyCode
        if (v != null && k != KeyEvent.KEYCODE_BACK && k != KeyEvent.KEYCODE_VOLUME_UP && k != KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (k == KeyEvent.KEYCODE_BUTTON_MODE) { if (event.action == KeyEvent.ACTION_DOWN) askExit(); return true }
            v.sendKeyEvent(event.action, k)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val v = retroView ?: return super.dispatchGenericMotionEvent(event)
        v.sendMotionEvent(GLRetroView.MOTION_SOURCE_DPAD, event.getAxisValue(MotionEvent.AXIS_HAT_X), event.getAxisValue(MotionEvent.AXIS_HAT_Y))
        v.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_LEFT, event.getAxisValue(MotionEvent.AXIS_X), event.getAxisValue(MotionEvent.AXIS_Y))
        v.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, event.getAxisValue(MotionEvent.AXIS_Z), event.getAxisValue(MotionEvent.AXIS_RZ))
        return true
    }

    // --- saves -----------------------------------------------------------------

    private fun hash(b: ByteArray): Long {
        var h = 1125899906842597L
        for (x in b) h = 31 * h + x
        return h xor b.size.toLong()
    }

    private suspend fun uploadSrm(force: Boolean): Boolean {
        val v = retroView ?: return false
        val bytes = withContext(Dispatchers.IO) { try { v.serializeSRAM() } catch (e: Exception) { null } } ?: return false
        if (bytes.isEmpty() || bytes.all { it == 0.toByte() } || bytes.all { it == 0xFF.toByte() }) return false
        val h = hash(bytes)
        if (!force && h == srmLastHash) return false
        if (h == srmLastHash) return true
        val r = withContext(Dispatchers.IO) {
            api.putSrm(cfg.optString("sys"), cfg.optString("file"), bytes, srmVersion)
        } ?: return false
        srmLastHash = h
        if (r.first != null) srmVersion = r.first
        if (r.second) runOnUiThread {
            android.widget.Toast.makeText(this, "A newer save from another device is on the PC; this one was kept as a backup.", android.widget.Toast.LENGTH_LONG).show()
        }
        return true
    }

    private fun askExit() {
        if (exiting) return
        retroView?.pauseGame()
        AlertDialog.Builder(this)
            .setTitle(cfg.optString("title", "Game"))
            .setItems(arrayOf("Keep playing", "Save and exit")) { _, which ->
                if (which == 1) exitGame() else retroView?.resumeGame()
            }
            .setOnCancelListener { retroView?.resumeGame() }
            .show()
    }

    private fun exitGame() {
        if (exiting) return
        exiting = true
        srmJob?.cancel()
        // Overlay, don't replace: removing the GLRetroView stops its GL thread,
        // and serializeSRAM() waits on that thread (the exit hung forever).
        root.addView(TextView(this).apply {
            text = "Saving…"; setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER
            setBackgroundColor(0xCC000000.toInt())
        }, FrameLayout.LayoutParams(-1, -1))
        lifecycleScope.launch {
            val ok = if (cfg.optBoolean("signedIn")) uploadSrm(true) else true
            finishWith(if (ok) "ok" else "saveFailed")
        }
    }

    /** Another game was started: save this one and close it quietly. */
    fun saveAndClose() {
        if (exiting) return
        exiting = true
        srmJob?.cancel()
        lifecycleScope.launch {
            if (cfg.optBoolean("signedIn")) uploadSrm(true)
            if (current === this@NativePlayerActivity) current = null
            finish()
        }
    }

    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }

    private fun finishWith(result: String) {
        val avg = if (fpsLog.size > 1) fpsLog.drop(1).average().toInt() else 0
        setResult(RESULT_OK, Intent().putExtra(EXTRA_RESULT, JSONObject().apply {
            put("result", result); put("sys", cfg.optString("sys")); put("file", cfg.optString("file"))
            put("fps", avg)
        }.toString()))
        finish()
    }

    // GLRetroView observes the lifecycle; these are no-op helpers for pausing
    // around the exit dialog.
    // frameSpeed = 0 hangs LibretroDroid's audio-paced frame loop; only mute.
    private fun GLRetroView.pauseGame() { }
    private fun GLRetroView.resumeGame() { }
}
