package com.shadowswords.shadowswords

import android.os.Looper

import android.os.Handler

import android.view.PixelCopy

import android.graphics.Bitmap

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
import kotlinx.coroutines.withTimeoutOrNull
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
class NativePlayerActivity : ComponentActivity(), Cheevos.Listener {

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
    /** Kept on the phone and the PC didn't answer: no network calls this session. */
    private var offline = false
    private var romFile: File? = null
    private var frames = 0
    private var fpsLog = mutableListOf<Int>()
    private var exiting = false
    private var netplay: NativeNetplay? = null
    private var guest: NativeNetGuest? = null
    private var coreFailed = false
    /** Quick resume: the state to load once the game is running (null = start fresh). */
    private var resumeState: ByteArray? = null

    private fun sendKey(action: Int, code: Int) { guest?.key(action, code) ?: retroView?.sendKeyEvent(action, code) }
    private fun sendMotion(source: Int, x: Float, y: Float) { guest?.motion(source, x, y) ?: retroView?.sendMotionEvent(source, x, y) }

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
        keyMap = NativePads.Prefs.remap(this, cfg.optString("sys"))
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
        val join = cfg.optString("join")
        if (join.isNotEmpty()) startGuest(join) else lifecycleScope.launch { prepareAndStart() }
    }

    /** Joining someone's room: show their game, send this phone's buttons. */
    private fun startGuest(room: String) {
        val g = NativeNetGuest(this, api, room) { msg -> runOnUiThread { status?.text = msg; toast(msg) } }
        guest = g
        val v = g.createView()
        root.removeAllViews()
        root.addView(v, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        status = TextView(this).apply { setTextColor(0xCCFFE7B0.toInt()); textSize = 13f; setPadding(36, 28, 36, 0); gravity = Gravity.CENTER_HORIZONTAL }
        root.addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        attachControls()
        g.start()
    }

    private var padVis: NativePads.Visibility? = null
    private fun attachControls() {
        padVis = NativePads.attach(this, root, system.pad) { ev ->
            when (ev) {
                is Event.Button -> {
                    if (ev.id == KeyEvent.KEYCODE_BUTTON_MODE) { if (ev.action == KeyEvent.ACTION_DOWN) askExit() }
                    else sendKey(ev.action, ev.id)
                }
                is Event.Direction -> sendMotion(ev.id, ev.xAxis, ev.yAxis)
                else -> {}
            }
        }
        root.addView(TextView(this).apply {
            text = "✕"; setTextColor(0xCCFFD23D.toInt()); textSize = 20f
            setPadding(36, 24, 36, 24)
            setOnClickListener { askExit() }
        }, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
    }

    // --- loading ---------------------------------------------------------------

    // RV-52: cover, title and console with a gold progress bar while the
    // emulator and game download, instead of a bare spinner.
    private fun showStatus(text: String, progress: Boolean = true) {
        val dp = resources.displayMetrics.density
        val gold = 0xFFE4B15A.toInt()
        val frame = FrameLayout(this).apply { setBackgroundColor(0xFF0B0910.toInt()) }
        val bg = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP; alpha = 0.28f
            if (android.os.Build.VERSION.SDK_INT >= 31) setRenderEffect(android.graphics.RenderEffect.createBlurEffect(60f, 60f, android.graphics.Shader.TileMode.CLAMP))
        }
        frame.addView(bg, FrameLayout.LayoutParams(-1, -1))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding((32 * dp).toInt(), 0, (32 * dp).toInt(), 0) }
        val cover = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER; adjustViewBounds = true
            elevation = 12 * dp
        }
        row.addView(cover, LinearLayout.LayoutParams((150 * dp).toInt(), (200 * dp).toInt()).apply { rightMargin = (28 * dp).toInt() })
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(this).apply {
            this.text = cfg.optString("sysName").ifEmpty { system.alias.removePrefix("n:").uppercase() }.uppercase()
            setTextColor(gold); textSize = 12f; letterSpacing = 0.18f; typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        col.addView(TextView(this).apply {
            this.text = cfg.optString("title").ifEmpty { cfg.optString("file").substringAfterLast('/').substringBeforeLast('.') }
                .replace('_', ' ').replace(Regex("\\s+"), " ").trim()
            setTextColor(0xFFF4E9D2.toInt()); textSize = 24f; typeface = android.graphics.Typeface.DEFAULT_BOLD
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, (4 * dp).toInt(), 0, (14 * dp).toInt())
        })
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true; max = 100
            progressTintList = android.content.res.ColorStateList.valueOf(gold)
            indeterminateTintList = android.content.res.ColorStateList.valueOf(gold)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x33E4B15A)
            visibility = if (progress) android.view.View.VISIBLE else android.view.View.GONE
        }
        col.addView(bar, LinearLayout.LayoutParams(-1, (6 * dp).toInt()))
        val tv = TextView(this).apply {
            setTextColor(0xFFB8A88A.toInt()); textSize = 14f; setPadding(0, (10 * dp).toInt(), 0, 0); this.text = text
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) {
                    val pct = Regex("(\\d{1,3})%").find(e ?: "")?.groupValues?.get(1)?.toIntOrNull()
                    if (pct != null) { bar.isIndeterminate = false; bar.setProgress(pct, true) } else bar.isIndeterminate = true
                }
            })
        }
        col.addView(tv)
        if (!progress) col.addView(Button(this).apply {
            this.text = "Back"; setOnClickListener { finishWith("error") }
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = (14 * dp).toInt() })
        row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        frame.addView(row, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        root.removeAllViews()
        root.addView(frame, FrameLayout.LayoutParams(-1, -1))
        status = tv
        val art = cfg.optString("art")
        if (art.isNotEmpty()) lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                runCatching {
                    val u = if (art.startsWith("http")) art else cfg.optString("origin").trimEnd('/') + "/" + art.trimStart('/')
                    (java.net.URL(u).openConnection() as java.net.HttpURLConnection).run {
                        connectTimeout = 5000; readTimeout = 8000
                        inputStream.use { android.graphics.BitmapFactory.decodeStream(it) }
                    }
                }.getOrNull()
            }
            if (bmp != null) { cover.setImageBitmap(bmp); bg.setImageBitmap(bmp) } else cover.visibility = android.view.View.GONE
        } else cover.visibility = android.view.View.GONE
    }

    private suspend fun prepareAndStart() {
        try {
            val core = withContext(Dispatchers.IO) {
                NativeCores.ensure(this@NativePlayerActivity, system) { msg -> runOnUiThread { status?.text = msg } }
            }
            val sysDir = File(filesDir, "libretro/system").apply { mkdirs() }
            val sysId = cfg.optString("sys"); val fileId = cfg.optString("file")
            val kept = OfflineStore.rom(this@NativePlayerActivity, sysId, fileId)
            if (kept != null) {
                offline = withContext(Dispatchers.IO) { !OfflineStore.reachable(cfg.optString("origin")) }
                if (offline) runOnUiThread { status?.text = "Playing offline from this phone…" }
            }
            if (!offline) withContext(Dispatchers.IO) {
                api.ensureBios(sysDir, cfg.optString("bios"))
                for (b in system.bios) when {
                    b.contains("=>") -> api.ensureBiosAs(sysDir, b.substringBefore("=>"), b.substringAfter("=>"))
                    b.endsWith("/") -> api.ensureBiosDir(sysDir, b.trimEnd('/'))
                    else -> api.ensureBios(sysDir, b)
                }
            }
            if (system.core == "ppsspp") withContext(Dispatchers.IO) { unpackAsset("native/PPSSPP.zip", sysDir, "PPSSPP/.rv-ok") }
            val file = cfg.optString("file")
            val archive = Regex("\\.(zip|7z|rar)$", RegexOption.IGNORE_CASE).containsMatchIn(file)
            val rom = kept ?: withContext(Dispatchers.IO) {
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
            romFile = rom
            val km = if (kept != null) OfflineStore.meta(this@NativePlayerActivity, sysId, fileId) else null
            val localSrm = if (kept != null) OfflineStore.readSrm(this@NativePlayerActivity, sysId, fileId) else null
            var srm = withContext(Dispatchers.IO) {
                if (cfg.optBoolean("signedIn") && !offline) api.getSrm(sysId, fileId) else null
            }
            // A save made offline wins over the PC's copy it was based on; push it now.
            if (localSrm != null && (offline || srm == null || km?.optBoolean("srmDirty") == true)) {
                srm = Pair(localSrm, km?.optString("srmVersion")?.ifEmpty { null } ?: srm?.second)
            }
            srmVersion = srm?.second
            srmLastHash = if (km?.optBoolean("srmDirty") == true && !offline) 0L else srm?.first?.let { hash(it) } ?: 0L
            var state = withContext(Dispatchers.IO) { if (offline) null else api.getState(sysId, fileId) }
            if (kept != null && (state == null || km?.optBoolean("stateDirty") == true)) {
                OfflineStore.readState(this@NativePlayerActivity, sysId, fileId)?.let { local ->
                    state = local
                    if (!offline && km?.optBoolean("stateDirty") == true) withContext(Dispatchers.IO) {
                        if (api.putState(sysId, fileId, local)) OfflineStore.writeState(this@NativePlayerActivity, sysId, fileId, local, false)
                    }
                }
            }
            state?.let { st -> if (st.isNotEmpty()) resumeState = askResume(st) }
            start(core, rom, srm?.first)
        } catch (e: Exception) {
            Log.w(TAG, "start failed", e)
            showStatus("Couldn't start the game: ${e.message ?: e.javaClass.simpleName}", progress = false)
        }
    }

    /** "Continue where you left off?" Returns the state to load, or null to start over. */
    private suspend fun askResume(state: ByteArray): ByteArray? = kotlinx.coroutines.suspendCancellableCoroutine { k ->
        AlertDialog.Builder(this)
            .setTitle(cfg.optString("title", "Game"))
            .setMessage("Continue where you left off?")
            .setPositiveButton("Continue") { _, _ -> if (k.isActive) k.resumeWith(Result.success(state)) }
            .setNegativeButton("Start over") { _, _ -> if (k.isActive) k.resumeWith(Result.success(null)) }
            .setOnCancelListener { if (k.isActive) k.resumeWith(Result.success(state)) }
            .show()
    }

    /** Support files shipped in the APK (PSP fonts/firmware data), unpacked once. */
    private fun unpackAsset(asset: String, dir: File, marker: String) {
        val done = File(dir, marker)
        if (done.exists()) return
        runOnUiThread { status?.text = "Preparing the emulator (first time only)…" }
        java.util.zip.ZipInputStream(assets.open(asset).buffered()).use { zip ->
            var e = zip.nextEntry
            while (e != null) {
                val out = File(dir, e.name)
                if (!out.canonicalPath.startsWith(dir.canonicalPath + File.separator)) { e = zip.nextEntry; continue }
                if (e.isDirectory) out.mkdirs() else { out.parentFile?.mkdirs(); out.outputStream().use { zip.copyTo(it) } }
                e = zip.nextEntry
            }
        }
        done.parentFile?.mkdirs(); done.writeText("ok")
    }

    /**
     * b2 (BBC Micro) types CHAIN"<last [tag] in the path>" at boot, so TOSEC
     * names like "[bootfile]" fail with "Bad name". Without brackets it holds
     * Shift instead and the disc's own !BOOT runs. Disc images are small: copy.
     */
    private fun bracketFree(rom: File): File {
        if (system.core != "b2" || !rom.absolutePath.contains('[')) return rom
        val dir = File(cacheDir, "b2-boot").apply { deleteRecursively(); mkdirs() }
        val out = File(dir, rom.name.replace(Regex("[\\[\\]]"), "_"))
        return runCatching { rom.copyTo(out, overwrite = true) }.getOrDefault(rom)
    }

    /** RV-45: a MAME command file (machine, BIOS path, boot script, media last). */
    private fun mameCmd(spec: String, rom: File, sysDir: File): File {
        val dir = File(cacheDir, "mame").apply { mkdirs() }
        val game = bracketFree(rom).absolutePath.replace("\"", "")
        val lua = File(dir, "boot.lua")
        val pre = system.autotype?.let { "RV_TYPE = \"" + it.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "\\r") + "\"\n" } ?: ""
        val tapeFile = File(dir, "tape").apply { delete() }
        val pre2 = if (spec.contains("-cass")) "RV_TAPEFILE = \"${tapeFile.absolutePath}\"\n" else ""
        lua.writeText(pre + pre2 + assets.open("native/mame/keys.lua").bufferedReader().readText())
        val (machine, media) = spec.split(" ", limit = 2)
        return File(dir, "game.cmd").apply {
            writeText("$machine -rompath \"${File(sysDir, "mame").absolutePath}\" -autoboot_script \"${lua.absolutePath}\" $media \"$game\"\n")
        }
    }

    private fun start(core: String, rom: File, srm: ByteArray?) {
        val sysDir = File(filesDir, "libretro/system").apply { mkdirs() }
        val saveDir = File(filesDir, "libretro/saves").apply { mkdirs() }
        ngageFresh = core.contains("eka2l1") && !File(sysDir, "eka2l1/devices.yml").exists()
        val data = GLRetroViewData(this).apply {
            coreFilePath = core
            gameFilePath = (system.mame?.let { mameCmd(it, rom, sysDir) } ?: bracketFree(rom)).absolutePath.also { gamePath = it }
            systemDirectory = sysDir.absolutePath
            savesDirectory = saveDir.absolutePath
            variables = system.variables.map { Variable(it.key, it.value) }.toTypedArray()
            saveRAMState = srm
            shader = shaderFor(screenFilter())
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

        attachControls()

        lifecycleScope.launch {
            view.getGLRetroErrors().flowWithLifecycle(lifecycle, Lifecycle.State.RESUMED).collect {
                coreFailed = true
                Log.w(TAG, "core error $it sys=${system.alias} file=${cfg.optString("file")}")
                showStatus(when (it) {
                    1 -> "This game didn't load in the native player. Its files may need a BIOS the PC doesn't have."
                    0 -> "The emulator couldn't be loaded on this phone."
                    else -> "The emulator stopped (error $it)."
                }, progress = false)
            }
        }
        lifecycleScope.launch {
            view.getGLRetroEvents().collect {
                if (it is GLRetroView.GLRetroEvents.FrameRendered) {
                    frames++
                    // Load the quick-resume state once the core is really running.
                    if (frames == 40 && enabledCheats().isNotEmpty()) launch { loadCheats(); applyCheats() }
                    if (frames == 90 && rewindOn()) startRewind()
                    if (system.core == "neocd") neoCdTick(frames)
                    if (system.mame?.contains("-cass") == true && frames % 30 == 0) tapeTick()
                    // EKA2L1 installs the N-Gage firmware on its first start but
                    // can't install the game card in that same session: start once more.
                    if (frames == 120 && ngageFresh) { ngageFresh = false; toast("N-Gage is set up. Starting the game…"); recreate() }
                    if (frames == 60 && guest == null && !offline) {
                        Cheevos.listener = this@NativePlayerActivity
                        cheevosOn = Cheevos.startGame(this@NativePlayerActivity, cfg.optString("sys"), gamePath)
                    }
                    if (frames == 20) resumeState?.let { st ->
                        resumeState = null; resumed = true
                        launch(Dispatchers.IO) {
                            val ok = try { view.unserializeState(st) } catch (e: Exception) { false }
                            Log.i(TAG, "resume state ${st.size} bytes ok=$ok")
                            if (!ok) runOnUiThread { toast("Couldn't continue from the last save point; starting fresh.") }
                        }
                    }
                }
            }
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
        if (savesOn()) srmJob = lifecycleScope.launch {
            while (isActive) { delay(60000); uploadSrm(false) }
        }
    }

    // --- input from Bluetooth / USB pads ---------------------------------------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        remapCapture?.let { cap ->
            if (KeyEvent.isGamepadButton(event.keyCode)) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) cap(event.keyCode)
                return true
            }
        }
        val k = keyMap[event.keyCode] ?: event.keyCode
        if ((retroView != null || guest != null) && k != KeyEvent.KEYCODE_BACK && k != KeyEvent.KEYCODE_VOLUME_UP && k != KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (k == KeyEvent.KEYCODE_BUTTON_MODE) { if (event.action == KeyEvent.ACTION_DOWN) askExit(); return true }
            sendKey(event.action, k)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (retroView == null && guest == null) return super.dispatchGenericMotionEvent(event)
        sendMotion(GLRetroView.MOTION_SOURCE_DPAD, event.getAxisValue(MotionEvent.AXIS_HAT_X), event.getAxisValue(MotionEvent.AXIS_HAT_Y))
        sendMotion(GLRetroView.MOTION_SOURCE_ANALOG_LEFT, event.getAxisValue(MotionEvent.AXIS_X), event.getAxisValue(MotionEvent.AXIS_Y))
        sendMotion(GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, event.getAxisValue(MotionEvent.AXIS_Z), event.getAxisValue(MotionEvent.AXIS_RZ))
        return true
    }

    // --- saves -----------------------------------------------------------------

    private fun hash(b: ByteArray): Long {
        var h = 1125899906842597L
        for (x in b) h = 31 * h + x
        return h xor b.size.toLong()
    }

    /** True when there is nothing left to back up (saved, unchanged or no save). */
    private suspend fun uploadSrm(force: Boolean): Boolean {
        val v = retroView ?: return true
        if (coreFailed) return true
        // serializeSRAM waits on the emulator thread; never let a stuck core
        // freeze the exit (it held every later game on "Saving…").
        val bytes = withTimeoutOrNull(4000) {
            withContext(Dispatchers.IO) { try { v.serializeSRAM() } catch (e: Exception) { null } }
        } ?: return !force
        if (bytes.isEmpty() || bytes.all { it == 0.toByte() } || bytes.all { it == 0xFF.toByte() }) return true
        val h = hash(bytes)
        if (h == srmLastHash) return true
        val sysId = cfg.optString("sys"); val fileId = cfg.optString("file")
        if (!cfg.optBoolean("signedIn")) {
            // No account: nothing to upload; a kept game still keeps its save here.
            withContext(Dispatchers.IO) { OfflineStore.writeSrm(this@NativePlayerActivity, sysId, fileId, bytes, false, null) }
            srmLastHash = h
            return true
        }
        val r = withContext(Dispatchers.IO) {
            if (offline) null else api.putSrm(sysId, fileId, bytes, srmVersion)
        }
        if (r == null) {
            // Kept games save on the phone and upload next time the PC answers.
            if (!OfflineStore.has(this, sysId, fileId)) return false
            withContext(Dispatchers.IO) { OfflineStore.writeSrm(this@NativePlayerActivity, sysId, fileId, bytes, true, srmVersion) }
            srmLastHash = h
            return true
        }
        withContext(Dispatchers.IO) { OfflineStore.writeSrm(this@NativePlayerActivity, sysId, fileId, bytes, false, r.first ?: srmVersion) }
        srmLastHash = h
        if (r.first != null) srmVersion = r.first
        if (r.second) runOnUiThread {
            android.widget.Toast.makeText(this, "A newer save from another device is on the PC; this one was kept as a backup.", android.widget.Toast.LENGTH_LONG).show()
        }
        return true
    }

    // --- cheats (the PC's libretro cheat lists, same as the browser player) ---
    private var cheats: List<Pair<String, String>>? = null
    private val cheatPrefs by lazy { getSharedPreferences("rv-cheats", MODE_PRIVATE) }
    private val cheatKey get() = cfg.optString("sys") + "/" + cfg.optString("file")

    private fun enabledCheats(): Set<Int> =
        cheatPrefs.getString(cheatKey, "")!!.split(',').mapNotNull { it.toIntOrNull() }.toSet()

    private fun applyCheats() {
        val list = cheats ?: return
        val on = enabledCheats()
        val v = retroView ?: return
        v.queueEvent {
            runCatching {
                com.swordfish.libretrodroid.LibretroDroid.resetCheat()
                list.forEachIndexed { i, c -> if (i in on) com.swordfish.libretrodroid.LibretroDroid.setCheat(i, true, c.second) }
            }.onFailure { Log.w(TAG, "cheats", it) }
        }
    }

    private suspend fun loadCheats(): List<Pair<String, String>> {
        cheats?.let { return it }
        val q = "sys=${RvApi.enc(cfg.optString("sys"))}&file=${RvApi.enc(cfg.optString("file"))}&name=${RvApi.enc(cfg.optString("title"))}"
        val arr = withContext(Dispatchers.IO) { runCatching { api.getJson("/cheats?$q").optJSONArray("cheats") }.getOrNull() }
        val list = (0 until (arr?.length() ?: 0)).map { arr!!.getJSONObject(it).let { o -> o.optString("desc") to o.optString("code") } }
        cheats = list
        return list
    }

    private fun showCheats() {
        lifecycleScope.launch {
            val list = loadCheats()
            if (list.isEmpty()) { toast("No cheats for this game."); retroView?.resumeGame(); return@launch }
            val on = enabledCheats().toMutableSet()
            val checked = BooleanArray(list.size) { it in on }
            AlertDialog.Builder(this@NativePlayerActivity)
                .setTitle("Cheats")
                .setMultiChoiceItems(list.map { it.first }.toTypedArray(), checked) { _, i, c -> if (c) on += i else on -= i }
                .setPositiveButton("Done") { _, _ ->
                    cheatPrefs.edit().putString(cheatKey, on.sorted().joinToString(",")).apply()
                    applyCheats(); retroView?.resumeGame()
                }
                .setOnCancelListener { retroView?.resumeGame() }
                .show()
        }
    }

    private fun changeDisc(disks: Int) {
        val cur = runCatching { retroView!!.getCurrentDisk() }.getOrDefault(0)
        AlertDialog.Builder(this).setTitle("Change disc")
            .setSingleChoiceItems((1..disks).map { "Disc $it" }.toTypedArray(), cur) { d, i ->
                runCatching { retroView?.changeDisk(i) }; d.dismiss(); retroView?.resumeGame()
                toast("Disc ${i + 1} inserted")
            }
            .setOnCancelListener { retroView?.resumeGame() }
            .show()
    }

    /** Quick resume: the whole emulator state to the PC, so any device continues here. */
    private suspend fun saveResumePoint() {
        val v = retroView ?: return
        if (coreFailed || frames < 60) return
        val st = withTimeoutOrNull(5000) { withContext(Dispatchers.IO) { try { v.serializeState() } catch (e: Exception) { null } } } ?: return
        if (st.isEmpty()) return
        val sysId = cfg.optString("sys"); val fileId = cfg.optString("file")
        val ok = if (offline) false else withTimeoutOrNull(20000) { withContext(Dispatchers.IO) { api.putState(sysId, fileId, st) } } ?: false
        withContext(Dispatchers.IO) { OfflineStore.writeState(this@NativePlayerActivity, sysId, fileId, st, !ok) }
        Log.i(TAG, "resume point ${st.size} bytes saved=$ok offline=$offline")
    }

    private fun askExit() {
        if (exiting) return
        if (guest != null) {
            AlertDialog.Builder(this).setTitle(cfg.optString("title", "Game"))
                .setItems(arrayOf("Keep playing", "Leave the game")) { _, w -> if (w == 1) { exiting = true; finishWith("ok") } }
                .show()
            return
        }
        retroView?.pauseGame()
        val disks = runCatching { retroView?.getAvailableDisks() ?: 0 }.getOrDefault(0)
        val items = mutableListOf<Pair<String, () -> Unit>>(
            "Keep playing" to { retroView?.resumeGame(); Unit },
            "Save and exit" to { exitGame() },
            "Screenshot" to { takeShot() },
            "Save slots…" to { showSlots() },
            *(Cheevos.summary()?.takeIf { cheevosOn && it[1] > 0 }?.let { s ->
                arrayOf("🏆 Achievements: ${s[0]} of ${s[1]}" to { toast("${s[2]} of ${s[3]} points in this game (RetroAchievements, softcore)"); retroView?.resumeGame(); Unit })
            } ?: emptyArray()),
            "Cheats" to { showCheats() },
            (if (padVis?.shown == true) "Hide touch controls" else "Show touch controls") to { padVis?.let { it.forced = !it.shown }; retroView?.resumeGame(); Unit },
            "Controls…" to { showControls() },
            "Screen filter: ${FILTERS.firstOrNull { it.first == screenFilter() }?.second ?: "Smooth"}" to { chooseFilter() },
        )
        if (netplay == null) items += (if (fast) "Normal speed" else "Fast forward (2×)") to { toggleFast() }
        if (netplay == null && guest == null) items += (if (rewindOn()) "Rewind: on for this game (turn off)" else "Rewind: off (turn on for this game)") to { toggleRewind() }
        if (guest == null && romFile != null) items += (if (OfflineStore.has(this, cfg.optString("sys"), cfg.optString("file"))) "✓ On this phone (remove)" else "Keep on this phone (play offline)") to { toggleKeep() }
        if (disks > 1) items += "Change disc (now ${runCatching { retroView!!.getCurrentDisk() + 1 }.getOrDefault(1)} of $disks)" to { changeDisc(disks) }
        items += (if (netplay == null) "Invite players (multiplayer)" else "Share the invite again") to { retroView?.resumeGame(); invitePlayers() }
        AlertDialog.Builder(this)
            .setTitle(cfg.optString("title", "Game"))
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .setOnCancelListener { retroView?.resumeGame() }
            .show()
    }

    /**
     * Hosts a room on the PC's netplay server. Friends open the invite in
     * RetroVerse (or any browser) and join as Players 2-4: they see this
     * phone's game and their buttons come back here.
     */
    private fun invitePlayers() {
        netplay?.room?.let { shareInvite(it); return }
        // Android only lets an app feed sound into a call through the
        // microphone path; the game audio replaces what the mic hears.
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) openRoom(true)
        else {
            toast("Allow the microphone so friends hear the game. Your voice isn't sent.")
            micAsk.launch(android.Manifest.permission.RECORD_AUDIO)
        }
    }

    private val micAsk = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok -> openRoom(ok) }

    private fun openRoom(withAudio: Boolean) {
        if (netplay != null) return
        if (fast) { fast = false; retroView?.frameSpeed = 1 } // guests need real-time frames
        stopRewind() // a rollback would desync the guests
        toast(if (withAudio) "Opening a room…" else "Opening a room (friends won't hear the game)…")
        val n = NativeNetplay(this, withAudio, api, { retroView }, cfg) { msg -> runOnUiThread { toast(msg) } }
        netplay = n
        n.start { room -> runOnUiThread { shareInvite(room) } }
    }

    private fun shareInvite(room: String) {
        val sys = cfg.optString("sys"); val file = cfg.optString("file")
        val hash = "#/play/" + RvApi.enc(sys) + "/" + file.split("/").joinToString("/") { RvApi.enc(it) }
        val link = cfg.optString("origin").trimEnd('/') + "/?join=" + RvApi.enc(room) + hash
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "Play ${cfg.optString("title", "a game")} with me in RetroVerse: $link")
        runCatching { startActivity(Intent.createChooser(send, "Invite players")) }
        toast("Room $room is open. Players join from the invite.")
    }

    // Screen filters built into LibretroDroid, remembered per console.
    private val FILTERS = listOf("default" to "Smooth", "sharp" to "Sharp pixels", "crt" to "CRT TV", "lcd" to "Handheld LCD", "cut" to "Smart upscale")
    private fun filterPrefs() = getSharedPreferences("rv-screen", MODE_PRIVATE)
    private fun screenFilter(): String = filterPrefs().getString(cfg.optString("sys"), "default") ?: "default"
    private fun shaderFor(id: String): ShaderConfig = when (id) {
        "sharp" -> ShaderConfig.Sharp
        "crt" -> ShaderConfig.CRT
        "lcd" -> ShaderConfig.LCD
        "cut" -> ShaderConfig.CUT2()
        else -> ShaderConfig.Default
    }
    private fun chooseFilter() {
        val cur = FILTERS.indexOfFirst { it.first == screenFilter() }.coerceAtLeast(0)
        AlertDialog.Builder(this).setTitle("Screen filter")
            .setSingleChoiceItems(FILTERS.map { it.second }.toTypedArray(), cur) { d, w ->
                val id = FILTERS[w].first
                filterPrefs().edit().putString(cfg.optString("sys"), id).apply()
                retroView?.shader = shaderFor(id)
                d.dismiss(); retroView?.resumeGame()
            }
            .setOnCancelListener { retroView?.resumeGame() }
            .show()
    }

    // ---- RV-42: controls ----
    private var keyMap: Map<Int, Int> = emptyMap()
    private var remapCapture: ((Int) -> Unit)? = null

    private fun reattachPads() {
        val forced = padVis?.forced
        padVis?.detach(); padVis = null
        attachControls()
        if (forced != null) padVis?.forced = forced
    }

    private fun showControls() {
        val dp = resources.displayMetrics.density
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), 0) }
        fun label(t: String) = TextView(this).apply { text = t; setPadding(0, (12 * dp).toInt(), 0, 0) }
        val sizeLbl = label(""); val alphaLbl = label("")
        var scale = NativePads.Prefs.scale(this); var alpha = NativePads.Prefs.alpha(this)
        fun refresh() { sizeLbl.text = "Touch controls size: ${(scale * 100).toInt()}%"; alphaLbl.text = "Touch controls opacity: ${(alpha * 100).toInt()}%" }
        refresh()
        val sizeBar = android.widget.SeekBar(this).apply { max = 70; progress = ((scale - 0.7f) * 100).toInt().coerceIn(0, 70)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: android.widget.SeekBar?, v: Int, u: Boolean) { scale = 0.7f + v / 100f; refresh() }
                override fun onStartTrackingTouch(b: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(b: android.widget.SeekBar?) {}
            }) }
        val alphaBar = android.widget.SeekBar(this).apply { max = 80; progress = ((alpha - 0.2f) * 100).toInt().coerceIn(0, 80)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: android.widget.SeekBar?, v: Int, u: Boolean) { alpha = 0.2f + v / 100f; refresh() }
                override fun onStartTrackingTouch(b: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(b: android.widget.SeekBar?) {}
            }) }
        val haptic = android.widget.Switch(this).apply { text = "Vibrate when a touch button is pressed"; isChecked = NativePads.Prefs.haptic(this@NativePlayerActivity)
            setPadding(0, (16 * dp).toInt(), 0, 0) }
        val n = keyMap.size
        val remapInfo = label(if (n == 0) "Controller buttons: as they come." else "Controller buttons: $n changed for this console.")
        listOf(sizeLbl, sizeBar, alphaLbl, alphaBar, haptic, remapInfo).forEach { box.addView(it) }
        AlertDialog.Builder(this).setTitle("Controls").setView(box)
            .setPositiveButton("Done") { _, _ ->
                NativePads.Prefs.set(this, scale = scale, alpha = alpha, haptic = haptic.isChecked)
                reattachPads(); retroView?.resumeGame()
            }
            .setNeutralButton("Remap controller…") { _, _ -> startRemap() }
            .setNegativeButton(if (n > 0) "Reset buttons" else "Cancel") { _, _ ->
                if (n > 0) { keyMap = emptyMap(); NativePads.Prefs.saveRemap(this, cfg.optString("sys"), keyMap); toast("Controller buttons reset") }
                retroView?.resumeGame()
            }
            .setOnCancelListener { retroView?.resumeGame() }
            .show()
    }

    /** Asks for each console button in turn; the player presses the controller button they want for it. */
    private fun startRemap() {
        val steps = listOf(KeyEvent.KEYCODE_BUTTON_A to "A", KeyEvent.KEYCODE_BUTTON_B to "B", KeyEvent.KEYCODE_BUTTON_X to "X",
            KeyEvent.KEYCODE_BUTTON_Y to "Y", KeyEvent.KEYCODE_BUTTON_L1 to "L / LB", KeyEvent.KEYCODE_BUTTON_R1 to "R / RB",
            KeyEvent.KEYCODE_BUTTON_L2 to "L2 / LT", KeyEvent.KEYCODE_BUTTON_R2 to "R2 / RT",
            KeyEvent.KEYCODE_BUTTON_START to "START", KeyEvent.KEYCODE_BUTTON_SELECT to "SELECT / COIN",
            KeyEvent.KEYCODE_BUTTON_THUMBL to "Left stick click", KeyEvent.KEYCODE_BUTTON_THUMBR to "Right stick click")
        val map = mutableMapOf<Int, Int>()
        var i = 0
        val dlg = AlertDialog.Builder(this).setTitle("Remap controller")
            .setMessage("")
            .setPositiveButton("Skip", null)
            .setNegativeButton("Cancel") { _, _ -> remapCapture = null; retroView?.resumeGame() }
            .setOnCancelListener { remapCapture = null; retroView?.resumeGame() }
            .create()
        fun finish() {
            remapCapture = null; dlg.dismiss()
            keyMap = map.filter { it.key != it.value }
            NativePads.Prefs.saveRemap(this, cfg.optString("sys"), keyMap)
            toast(if (keyMap.isEmpty()) "Controller buttons: as they come" else "Saved ${keyMap.size} changed button${if (keyMap.size == 1) "" else "s"} for this console")
            retroView?.resumeGame()
        }
        fun show() {
            if (i >= steps.size) { finish(); return }
            dlg.setMessage("Press the controller button you want for ${steps[i].second}.\n\n(${i + 1} of ${steps.size}. Press the same button, or Skip, to keep it.)")
        }
        remapCapture = { code -> map[code] = steps[i].first; i++; show() }
        dlg.setOnShowListener { dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { i++; show() } }
        // The dialog's window gets the keys, not the activity's.
        dlg.setOnKeyListener { _, code, ev ->
            val cap = remapCapture ?: return@setOnKeyListener false
            if (!KeyEvent.isGamepadButton(code)) return@setOnKeyListener false   // D-pad still moves around the dialog
            if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) cap(code)
            true
        }
        show(); dlg.show()
    }

    /** Saves are backed up for accounts, and kept beside games kept on the phone. */
    private fun savesOn() = cfg.optBoolean("signedIn") || OfflineStore.has(this, cfg.optString("sys"), cfg.optString("file"))

    private fun toggleKeep() {
        val sysId = cfg.optString("sys"); val fileId = cfg.optString("file")
        val rom = romFile ?: return
        if (OfflineStore.has(this, sysId, fileId)) {
            if (offline) { toast("You're playing it offline right now"); retroView?.resumeGame(); return }
            OfflineStore.remove(this, sysId, fileId)
            toast("Removed from this phone"); retroView?.resumeGame(); return
        }
        toast("Keeping ${cfg.optString("title", "the game")} on this phone…")
        lifecycleScope.launch {
            val size = withContext(Dispatchers.IO) { runCatching { OfflineStore.add(this@NativePlayerActivity, cfg, rom) }.getOrNull() }
            if (size == null) toast("Couldn't keep it (is the phone full?)")
            else {
                toast("✓ On this phone (${size / 1048576} MB). Play it from Settings › Games on this phone, even without the PC.")
                // Start the local copies of the saves now.
                // Copy the current save and spot now, so the first offline play has them.
                retroView?.let { v ->
                    val bytes = withTimeoutOrNull(4000) { withContext(Dispatchers.IO) { runCatching { v.serializeSRAM() }.getOrNull() } }
                    if (bytes != null && bytes.isNotEmpty()) withContext(Dispatchers.IO) {
                        OfflineStore.writeSrm(this@NativePlayerActivity, cfg.optString("sys"), cfg.optString("file"), bytes, false, srmVersion)
                    }
                }
                saveResumePoint()
                if (srmJob == null) srmJob = lifecycleScope.launch { while (isActive) { delay(60000); uploadSrm(false) } }
            }
            retroView?.resumeGame()
        }
    }

    // ---- RV-41: four manual save slots, kept on the PC with a picture ----
    private fun showSlots() {
        val v = retroView ?: return
        if (offline || !cfg.optBoolean("signedIn")) {
            toast(if (offline) "Save slots need the PC; quick resume still works offline" else "Sign in on RetroVerse to use save slots")
            v.resumeGame(); return
        }
        val sysId = cfg.optString("sys"); val fileId = cfg.optString("file")
        val dp = resources.displayMetrics.density
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((16 * dp).toInt(), (8 * dp).toInt(), (16 * dp).toInt(), 0) }
        val scroll = android.widget.ScrollView(this).apply { addView(list) }
        val dlg = AlertDialog.Builder(this).setTitle("Save slots").setView(scroll)
            .setNegativeButton("Close") { _, _ -> v.resumeGame() }
            .setOnCancelListener { v.resumeGame() }.create()
        for (n in 1..4) {
            val slot = "app$n"
            val pic = android.widget.ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams((128 * dp).toInt(), (96 * dp).toInt())
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(0xFF1A1A22.toInt())
            }
            val label = TextView(this).apply { text = "Slot $n\n…"; setPadding((12 * dp).toInt(), 0, 0, 0) }
            val save = android.widget.Button(this).apply { text = "Save" }
            val load = android.widget.Button(this).apply { text = "Load"; isEnabled = false }
            val buttons = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(save); addView(load) }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
                addView(pic); addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)); addView(buttons)
            }
            list.addView(row)
            lifecycleScope.launch {
                val meta = withContext(Dispatchers.IO) { api.stateMeta(sysId, fileId, slot) }
                if (meta == null) { label.text = "Slot $n\nEmpty"; return@launch }
                val at = meta.optLong("at")
                val ago = if (System.currentTimeMillis() - at < 60000) "Just now"
                    else android.text.format.DateUtils.getRelativeTimeSpanString(at, System.currentTimeMillis(), 60000L)
                val dev = meta.optString("device").takeIf { it.isNotEmpty() && it != "null" }?.let { "\n$it" } ?: ""
                label.text = "Slot $n\n$ago$dev"
                load.isEnabled = true
                if (meta.optBoolean("shot")) {
                    val jpg = withContext(Dispatchers.IO) { api.stateShot(sysId, fileId, slot) }
                    if (jpg != null) withContext(Dispatchers.Default) {
                        android.graphics.BitmapFactory.decodeByteArray(jpg, 0, jpg.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = 4 })
                    }?.let { pic.setImageBitmap(it) }
                }
            }
            save.setOnClickListener {
                dlg.dismiss()
                lifecycleScope.launch {
                    val st = withTimeoutOrNull(5000) { withContext(Dispatchers.IO) { runCatching { v.serializeState() }.getOrNull() } }
                    if (st == null || st.isEmpty()) { toast("Couldn't save this game's state"); v.resumeGame(); return@launch }
                    val ok = withTimeoutOrNull(20000) { withContext(Dispatchers.IO) { api.putState(sysId, fileId, st, slot = slot) } } ?: false
                    if (!ok) { toast("Couldn't reach the PC; slot $n not saved"); v.resumeGame(); return@launch }
                    // Picture after the state, so the server sees it as current.
                    Shots.capture(v) { jpeg ->
                        v.resumeGame()
                        if (jpeg != null) lifecycleScope.launch(Dispatchers.IO) { api.putState(sysId, fileId, jpeg, shot = true, slot = slot) }
                    }
                    Log.i(TAG, "slot $slot saved ${st.size} bytes")
                    toast("Saved to slot $n")
                }
            }
            load.setOnClickListener {
                dlg.dismiss()
                lifecycleScope.launch {
                    val st = withContext(Dispatchers.IO) { api.getState(sysId, fileId, slot) }
                    val ok = st != null && withContext(Dispatchers.IO) { runCatching { v.unserializeState(st) }.getOrDefault(false) }
                    Log.i(TAG, "slot $slot loaded ok=$ok")
                    toast(if (ok) "Loaded slot $n" else "Couldn't load slot $n")
                    v.resumeGame()
                }
            }
        }
        // RV-49: the browser's saves for this game. Same emulator family, so
        // most load; a different core version refuses and we say so.
        lifecycleScope.launch {
            val slots = withContext(Dispatchers.IO) { api.browserSlots(sysId, fileId) }
            if (slots.isEmpty()) return@launch
            list.addView(TextView(this@NativePlayerActivity).apply {
                text = "From the browser"; textSize = 16f; setPadding(0, (14 * dp).toInt(), 0, (4 * dp).toInt())
            })
            for ((slot, at) in slots.take(6)) {
                val name = if (slot == "auto") "Last browser session" else "Browser slot $slot"
                val ago = android.text.format.DateUtils.getRelativeTimeSpanString(at, System.currentTimeMillis(), 60000L)
                val load = android.widget.Button(this@NativePlayerActivity).apply { text = "Load" }
                val row = LinearLayout(this@NativePlayerActivity).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
                    addView(TextView(this@NativePlayerActivity).apply { text = "$name\n$ago" }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    addView(load)
                }
                list.addView(row)
                load.setOnClickListener {
                    dlg.dismiss()
                    lifecycleScope.launch {
                        val st = withContext(Dispatchers.IO) { api.getState(sysId, fileId, slot) }?.let { rastate(it) }
                        val ok = st != null && withContext(Dispatchers.IO) { runCatching { v.unserializeState(st) }.getOrDefault(false) }
                        Log.i(TAG, "browser slot $slot loaded ok=$ok size=${st?.size}")
                        toast(if (ok) "Loaded the browser save" else "This browser save doesn't open in the app (different emulator version)")
                        v.resumeGame()
                    }
                }
            }
        }
        dlg.show()
    }

    /** The browser (EmulatorJS = RetroArch) wraps states as "RASTATE" chunks; the core wants the "MEM " chunk. */
    private fun rastate(b: ByteArray): ByteArray {
        if (b.size < 16 || String(b, 0, 7, Charsets.US_ASCII) != "RASTATE") return b
        var i = 8
        while (i + 8 <= b.size) {
            val tag = String(b, i, 4, Charsets.US_ASCII)
            val len = (b[i + 4].toInt() and 0xff) or ((b[i + 5].toInt() and 0xff) shl 8) or
                ((b[i + 6].toInt() and 0xff) shl 16) or ((b[i + 7].toInt() and 0xff) shl 24)
            if (len < 0 || i + 8 + len > b.size) break
            if (tag == "MEM ") return b.copyOfRange(i + 8, i + 8 + len)
            i += 8 + ((len + 7) and 7.inv())
        }
        return b
    }

    private fun takeShot() {
        val v = retroView ?: return
        Shots.capture(v) { jpeg ->
            v.resumeGame()
            if (jpeg == null) { toast("Couldn't capture the screen"); return@capture }
            lifecycleScope.launch {
                val err = withContext(Dispatchers.IO) {
                    Shots.upload(cfg.optString("origin"), cfg.optString("auth"), cfg.optString("sys"), cfg.optString("file"), cfg.optString("title"), jpeg)
                }
                toast(err ?: "📷 Screenshot saved to your gallery")
            }
        }
    }

    private fun toast(msg: String) = android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()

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
            saveResumePoint()
            val ok = if (savesOn()) uploadSrm(true) else true
            finishWith(if (ok) "ok" else "saveFailed")
        }
    }

    /** Another game was started: save this one and close it quietly. */
    fun saveAndClose() {
        if (exiting) return
        exiting = true
        srmJob?.cancel()
        lifecycleScope.launch {
            saveResumePoint()
            if (savesOn()) uploadSrm(true)
            if (current === this@NativePlayerActivity) current = null
            finish()
        }
    }

    override fun onDestroy() {
        stopRewind()
        if (cheevosOn) { Cheevos.stopGame(); cheevosOn = false }
        if (Cheevos.listener === this) Cheevos.listener = null
        netplay?.stop(); netplay = null
        guest?.stop(); guest = null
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

    // Pause around menus: stop the render loop (each frame runs the core) and
    // the audio stream. Queued events (save states, disc swaps) still run on
    // the GL thread while paused. frameSpeed = 0 would hang LibretroDroid's
    // audio-paced loop, so it isn't used. Rooms keep running for the guests.
    private var paused = false
    private fun GLRetroView.pauseGame() {
        if (paused || netplay != null) return
        paused = true
        renderMode = android.opengl.GLSurfaceView.RENDERMODE_WHEN_DIRTY
        queueEvent { runCatching { com.swordfish.libretrodroid.LibretroDroid.pause() } }
    }
    private fun GLRetroView.resumeGame() {
        if (!paused) return
        paused = false
        queueEvent { runCatching { com.swordfish.libretrodroid.LibretroDroid.resume() } }
        renderMode = android.opengl.GLSurfaceView.RENDERMODE_CONTINUOUSLY
    }

    private var fast = false
    // ---- RV-47: Neo Geo CD boots to the BIOS CD player; "PUSH START BUTTON" boots the disc.
    private var resumed = false
    private var ngageFresh = false
    // When the CD player is ready for Start varies by disc, so watch the
    // picture instead of guessing: the first bright frame is the player; while
    // the screen still looks like it, press Start every 2 s; stop once it changes.
    private var ncdRef: IntArray? = null
    private var ncdDone = false
    private var ncdUpAt = -1
    private fun neoCdTick(f: Int) {
        if (f == ncdUpAt) sendKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_START)
        if (resumed || ncdDone || f < 60 || f % 120 != 0) return
        if (f > 3600) { ncdDone = true; return }
        thumb { px ->
            if (px == null || ncdDone) return@thumb
            val ref = ncdRef
            if (ref == null) {
                if (px.map { (Color.red(it) + Color.green(it) + Color.blue(it)) / 3 }.average() > 30) ncdRef = px
                return@thumb
            }
            val diff = px.indices.sumOf { i ->
                (Math.abs(Color.red(px[i]) - Color.red(ref[i])) + Math.abs(Color.green(px[i]) - Color.green(ref[i])) +
                    Math.abs(Color.blue(px[i]) - Color.blue(ref[i]))) / 3
            } / px.size
            if (diff < 14) {
                sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_START); ncdUpAt = frames + 6
                Log.i(TAG, "neocd: CD player still up (diff $diff), pressing Start")
            } else { ncdDone = true; Log.i(TAG, "neocd: disc booting (diff $diff)") }
        }
    }
    private fun thumb(cb: (IntArray?) -> Unit) {
        val v = retroView ?: return cb(null)
        val b = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888)
        runCatching {
            PixelCopy.request(v, b, { r ->
                val px = if (r == PixelCopy.SUCCESS) IntArray(32 * 18).also { b.getPixels(it, 0, 32, 0, 0, 32, 18) } else null
                b.recycle(); cb(px)
            }, Handler(Looper.getMainLooper()))
        }.onFailure { b.recycle(); cb(null) }
    }

    // ---- RV-44: RetroAchievements ----
    private var gamePath = ""
    private var cheevosOn = false

    override fun onGameLoaded(unlocked: Int, total: Int, error: String?) {
        when {
            error != null -> { Log.i(TAG, "achievements: $error"); if (!error.contains("Unknown game", true)) toast("RetroAchievements: $error") }
            total > 0 -> toast("🏆 $unlocked of $total achievements · RetroAchievements")
        }
    }

    override fun onUnlock(title: String, description: String, badgeUrl: String?, points: Int) =
        banner("🏆 Achievement unlocked · $points pts", title, description, badgeUrl)

    override fun onMastered(title: String, badgeUrl: String?) =
        banner("👑 Game mastered", title, "Every achievement in this game, done.", badgeUrl)

    private fun banner(head: String, title: String, line: String, badgeUrl: String?) {
        val dp = resources.displayMetrics.density
        val pic = android.widget.ImageView(this).apply { layoutParams = LinearLayout.LayoutParams((52 * dp).toInt(), (52 * dp).toInt()) }
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding((12 * dp).toInt(), 0, 0, 0)
            addView(TextView(context).apply { text = head; setTextColor(0xFFF0C36A.toInt()); textSize = 12f })
            addView(TextView(context).apply { text = title; setTextColor(0xFFFFFFFF.toInt()); textSize = 16f; setTypeface(typeface, android.graphics.Typeface.BOLD) })
            if (line.isNotEmpty()) addView(TextView(context).apply { text = line; setTextColor(0xCCFFFFFF.toInt()); textSize = 12f; maxLines = 2 })
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding((12 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (10 * dp).toInt())
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = 14 * dp; setColor(0xE6141018.toInt()); setStroke((1.5f * dp).toInt(), 0xFFE4B15A.toInt()) }
            addView(pic); addView(text)
            alpha = 0f; translationY = -40 * dp
        }
        root.addView(box, FrameLayout.LayoutParams((360 * dp).toInt(), -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = (12 * dp).toInt() })
        box.animate().alpha(1f).translationY(0f).setDuration(250).start()
        box.postDelayed({ box.animate().alpha(0f).translationY(-40 * dp).setDuration(300).withEndAction { root.removeView(box) }.start() }, 4500)
        if (badgeUrl != null) lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) { runCatching { java.net.URL(badgeUrl).openStream().use { android.graphics.BitmapFactory.decodeStream(it) } }.getOrNull() }
            bmp?.let { pic.setImageBitmap(it) }
        }
    }

    // ---- RV-50: rewind, opt-in per game (off by default: it costs memory and a
    // little speed). A snapshot every 0.5 s in a ring kept under ~64 MB; holding
    // ◀◀ steps back one snapshot every 100 ms (5× real time).
    private val rewindRing = ArrayDeque<ByteArray>()
    private var rewindJob: Job? = null
    private var rewindBtn: View? = null
    private var rewinding = false
    private fun rewindKey() = "rw:" + cfg.optString("sys") + "/" + cfg.optString("file")
    private fun rewindOn() = getSharedPreferences("rv-rewind", MODE_PRIVATE).getBoolean(rewindKey(), false)

    private fun toggleRewind() {
        val on = !rewindOn()
        getSharedPreferences("rv-rewind", MODE_PRIVATE).edit().putBoolean(rewindKey(), on).apply()
        if (on) startRewind() else stopRewind()
        toast(if (on) "Rewind on: hold ◀◀ to go back" else "Rewind off")
        retroView?.resumeGame()
    }

    private fun startRewind() {
        if (rewindJob != null || netplay != null || guest != null) return
        val v = retroView ?: return
        rewindJob = lifecycleScope.launch {
            var cap = 120
            while (isActive) {
                delay(500)
                if (paused || rewinding || netplay != null) continue
                val st = withContext(Dispatchers.IO) { runCatching { v.serializeState() }.getOrNull() } ?: continue
                if (st.isEmpty()) continue
                if (st.size > 6 * 1048576) {
                    stopRewind(); toast("Rewind isn't available for this console (its save points are too big)"); return@launch
                }
                cap = (64 * 1048576 / st.size).coerceIn(10, 240)
                rewindRing.addLast(st)
                while (rewindRing.size > cap) rewindRing.removeFirst()
            }
        }
        if (rewindBtn == null) {
            val dp = resources.displayMetrics.density
            rewindBtn = TextView(this).apply {
                text = "◀◀"; setTextColor(0xCCFFD23D.toInt()); textSize = 18f
                setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (10 * dp).toInt())
                background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = 40 * dp; setColor(0x55000000) ; setStroke((1.5f * dp).toInt(), 0x88FFD23D.toInt()) }
                contentDescription = "Hold to rewind"
                setOnTouchListener { b, e ->
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> { b.isPressed = true; holdRewind() }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { b.isPressed = false; rewinding = false }
                    }
                    true
                }
            }
            root.addView(rewindBtn, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = (8 * dp).toInt() })
        }
    }

    private fun holdRewind() {
        val v = retroView ?: return
        if (rewinding) return
        rewinding = true
        lifecycleScope.launch {
            var n = 0
            while (rewinding) {
                val st = rewindRing.removeLastOrNull() ?: break
                withContext(Dispatchers.IO) { runCatching { v.unserializeState(st) } }
                n++
                delay(100)
            }
            if (n == 0) toast("Nothing to rewind yet")
            Log.i(TAG, "rewind stepped back $n (${n / 2.0}s), ${rewindRing.size} left")
            rewinding = false
        }
    }

    private fun stopRewind() {
        rewindJob?.cancel(); rewindJob = null
        rewinding = false
        rewindRing.clear()
        rewindBtn?.let { root.removeView(it) }; rewindBtn = null
    }

    // RV-56: run tapes at 6x while they load (keys.lua writes cache/mame/tape).
    private var tapeFast = false
    private fun tapeTick() {
        val v = retroView ?: return
        val on = runCatching { File(cacheDir, "mame/tape").readText().trim() == "1" }.getOrDefault(false)
        if (on == tapeFast || fast) return
        tapeFast = on
        v.frameSpeed = if (on) 6 else 1
        Log.i(TAG, "tape ${if (on) "loading: 6x" else "done: normal speed"}")
        if (on) toast("⏩ Loading the tape at 6× speed")
    }

    private fun toggleFast() {
        val v = retroView ?: return
        fast = !fast
        v.frameSpeed = if (fast) 2 else 1
        v.resumeGame()
        toast(if (fast) "⏩ Fast forward on (2×)" else "Normal speed")
    }
}
