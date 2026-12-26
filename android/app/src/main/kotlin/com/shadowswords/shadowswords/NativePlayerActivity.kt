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
            withContext(Dispatchers.IO) {
                api.ensureBios(sysDir, cfg.optString("bios"))
                for (b in system.bios) if (b.endsWith("/")) api.ensureBiosDir(sysDir, b.trimEnd('/')) else api.ensureBios(sysDir, b)
                if (system.core == "ppsspp") unpackAsset("native/PPSSPP.zip", sysDir, "PPSSPP/.rv-ok")
            }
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
            val state = withContext(Dispatchers.IO) { api.getState(cfg.optString("sys"), cfg.optString("file")) }
            if (state != null && state.isNotEmpty()) resumeState = askResume(state)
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

    private fun start(core: String, rom: File, srm: ByteArray?) {
        val sysDir = File(filesDir, "libretro/system").apply { mkdirs() }
        val saveDir = File(filesDir, "libretro/saves").apply { mkdirs() }
        val data = GLRetroViewData(this).apply {
            coreFilePath = core
            gameFilePath = bracketFree(rom).absolutePath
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
                    if (frames == 20) resumeState?.let { st ->
                        resumeState = null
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
        if (cfg.optBoolean("signedIn")) srmJob = lifecycleScope.launch {
            while (isActive) { delay(60000); uploadSrm(false) }
        }
    }

    // --- input from Bluetooth / USB pads ---------------------------------------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val k = event.keyCode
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
        val ok = withTimeoutOrNull(20000) { withContext(Dispatchers.IO) { api.putState(cfg.optString("sys"), cfg.optString("file"), st) } } ?: false
        Log.i(TAG, "resume point ${st.size} bytes saved=$ok")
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
            "Cheats" to { showCheats() },
            (if (padVis?.shown == true) "Hide touch controls" else "Show touch controls") to { padVis?.let { it.forced = !it.shown }; retroView?.resumeGame(); Unit },
            "Screen filter: ${FILTERS.firstOrNull { it.first == screenFilter() }?.second ?: "Smooth"}" to { chooseFilter() },
        )
        if (netplay == null) items += (if (fast) "Normal speed" else "Fast forward (2×)") to { toggleFast() }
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
            saveResumePoint()
            if (cfg.optBoolean("signedIn")) uploadSrm(true)
            if (current === this@NativePlayerActivity) current = null
            finish()
        }
    }

    override fun onDestroy() {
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
    private fun toggleFast() {
        val v = retroView ?: return
        fast = !fast
        v.frameSpeed = if (fast) 2 else 1
        v.resumeGame()
        toast(if (fast) "⏩ Fast forward on (2×)" else "Normal speed")
    }
}
