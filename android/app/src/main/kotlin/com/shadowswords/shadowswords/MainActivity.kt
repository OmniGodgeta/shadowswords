package com.shadowswords.shadowswords

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyEvent
import android.view.PixelCopy
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.LinkedHashSet
import java.util.Locale

class MainActivity : FlutterActivity() {

    private var channel: MethodChannel? = null

    // --- native netplay-invite notifications ---------------------------------
    // The WebView is throttled while the app is backgrounded, so it can miss
    // invites. While backgrounded (Dart tells us via start/stopInviteWatch) we
    // poll /play/invites here and post a notification that deep-links back in.
    private var pendingJoinUrl: String? = null
    // Two independent call sites can both invoke "requestMic" close together:
    // the WebView's own onPlatformPermissionRequest (fired by getUserMedia)
    // and a fire-and-forget SSNotify{mic:true} ping the site sends to nudge
    // the OS dialog open early. A single pendingMicResult slot meant the
    // second call clobbered the first with success(false) *before the user
    // had answered anything* — the dialog the user actually saw and allowed
    // belonged to whichever call registered last, while the earlier call
    // (often the one whose result actually decided request.grant/deny) had
    // already been resolved false. That's the "I allow every time and it
    // still says denied" bug. Fix: queue every pending result and resolve
    // them all with the real answer once the user actually responds, instead
    // of only the most recently stored one.
    private val pendingMicResults = mutableListOf<MethodChannel.Result>()
    private val MIC_REQ = 4711
    private val NOTIFY_REQ = 4712
    private val NATIVE_REQ = 4713
    private val ACTION_PACKAGE_INSTALL_STATUS = "com.shadowswords.shadowswords.PACKAGE_INSTALL_STATUS"

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val ch = MethodChannel(
            flutterEngine.dartExecutor.binaryMessenger, "shadowswords/native"
        )
        channel = ch
        ch.setMethodCallHandler { call, result ->
            when (call.method) {
                "screenshot" -> takeScreenshot(result)
                "nativeSystems" -> result.success(NativeSystems.siteIds() + "@stream")
                "nativePlay" -> {
                    val cfg = call.arguments as? String
                    val running = NativePlayerActivity.current
                    if (cfg != null && runCatching { org.json.JSONObject(cfg).optString("kind") }.getOrNull() == "stream") {
                        // A PC stream (Selkies): the native stream player.
                        startActivityForResult(Intent(this, NativeStreamActivity::class.java)
                            .putExtra(NativeStreamActivity.EXTRA_CONFIG, cfg), NATIVE_REQ)
                        result.success(true)
                    } else if (cfg != null && running != null && !running.isFinishing &&
                        running.gameKey == NativePlayerActivity.keyOf(org.json.JSONObject(cfg))) {
                        // Same game already open (page reloaded behind it): just show it.
                        startActivity(Intent(this, NativePlayerActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                        result.success(true)
                    } else if (cfg == null) result.success(false) else {
                        startActivityForResult(
                            Intent(this, NativePlayerActivity::class.java)
                                .putExtra(NativePlayerActivity.EXTRA_CONFIG, cfg),
                            NATIVE_REQ
                        )
                        result.success(true)
                    }
                }
                "isTv" -> result.success(isTv(this))
                // RV-43: games kept on the phone.
                // RV-44: RetroAchievements sign-in (Settings).
                "raStatus" -> result.success(Cheevos.displayName(this))
                "raLogin" -> {
                    val a = call.arguments as? Map<*, *>
                    Cheevos.login(this, a?.get("user") as? String ?: "", a?.get("pass") as? String ?: "") { ok, msg ->
                        result.success(mapOf("ok" to ok, "msg" to msg))
                    }
                }
                "raLogout" -> { Cheevos.logout(this); result.success(null) }
                "offlineList" -> result.success(org.json.JSONObject()
                    .put("games", OfflineStore.list(this)).put("bytes", OfflineStore.totalBytes(this)).toString())
                "offlineRemove" -> {
                    val a = call.arguments as? Map<*, *>
                    OfflineStore.remove(this, a?.get("sys") as? String ?: "", a?.get("file") as? String ?: "")
                    result.success(true)
                }
                "offlinePlay" -> {
                    val a = call.arguments as? Map<*, *>
                    val m = OfflineStore.meta(this, a?.get("sys") as? String ?: "", a?.get("file") as? String ?: "")
                    if (m == null) result.success(false) else {
                        startActivityForResult(Intent(this, NativePlayerActivity::class.java)
                            .putExtra(NativePlayerActivity.EXTRA_CONFIG, m.getJSONObject("cfg").toString()), NATIVE_REQ)
                        result.success(true)
                    }
                }
                "ringerNormal" -> {
                    val am = getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
                    // Vibrate doesn't mute media on Android, so it doesn't mute the intro either
                    // (the owner never heard it: his phone stays on vibrate). Only Silent does.
                    result.success(am != null && am.ringerMode != android.media.AudioManager.RINGER_MODE_SILENT)
                }
                "updateMusic" -> {
                    val i = Intent(this, MusicService::class.java).apply {
                        action = MusicService.ACTION_UPDATE
                        putExtra(MusicService.EXTRA_STATE, call.arguments as? String)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                        startForegroundService(i) else startService(i)
                    result.success(true)
                }
                "stopMusic" -> {
                    startService(
                        Intent(this, MusicService::class.java)
                            .setAction(MusicService.ACTION_STOP)
                    )
                    result.success(true)
                }
                "partyStart" -> {
                    val m = call.arguments as? Map<*, *>
                    val muted = m?.get("muted") as? Boolean ?: false
                    val i = Intent(this, PartyService::class.java).apply {
                        action = PartyService.ACTION_START
                        putExtra(PartyService.EXTRA_MUTED, muted)
                        putExtra(PartyService.EXTRA_ORIGIN, m?.get("origin") as? String)
                        putExtra(PartyService.EXTRA_PARTY, m?.get("partyId") as? String)
                        putExtra(PartyService.EXTRA_CID, m?.get("cid") as? String)
                        putExtra(PartyService.EXTRA_WATCHER, m?.get("watcher") as? Boolean ?: false)
                        putExtra(PartyService.EXTRA_KEY, m?.get("notifyKey") as? String)
                    }
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                            startForegroundService(i) else startService(i)
                        result.success(true)
                    } catch (e: Exception) {
                        result.success(false)
                    }
                }
                "partyStop" -> {
                    startService(
                        Intent(this, PartyService::class.java)
                            .setAction(PartyService.ACTION_STOP)
                            .putExtra(PartyService.EXTRA_FROM_PAGE, true)
                    )
                    result.success(true)
                }
                "partyMute" -> {
                    val muted = (call.arguments as? Boolean) ?: true
                    startService(
                        Intent(this, PartyService::class.java)
                            .setAction(PartyService.ACTION_MUTE)
                            .putExtra(PartyService.EXTRA_MUTED, muted)
                    )
                    result.success(true)
                }
                "canOverlay" -> result.success(
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
                )
                "setPadKeysForGame" -> {
                    padFallbackBlocked = call.arguments as? Boolean ?: false
                    result.success(true)
                }
                "backgroundApp" -> {
                    // Used while a party call is live so back doesn't kill the call.
                    moveTaskToBack(true)
                    result.success(true)
                }
                "requestOverlay" -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
                        try {
                            startActivity(
                                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        } catch (_: Exception) { /* */ }
                    }
                    result.success(true)
                }
                "installApk" -> {
                    val path = call.arguments as? String
                    if (path.isNullOrBlank()) {
                        result.error("bad", "missing path", null)
                        return@setMethodCallHandler
                    }
                    result.success(installApk(path))
                }
                "startInviteWatch" -> {
                    val m = call.arguments as? Map<*, *>
                    val cid = m?.get("cid") as? String
                    val origin = m?.get("origin") as? String
                    val key = m?.get("notifyKey") as? String ?: ""
                    val auth = m?.get("auth") as? String ?: ""
                    val invites = m?.get("invites") as? Boolean ?: true
                    val nights = m?.get("nights") as? Boolean ?: true
                    if (cid.isNullOrBlank() || origin.isNullOrBlank()) result.success(false)
                    else { startInviteWatch(cid, origin, key, auth, invites, nights); result.success(true) }
                }
                "consumePartyEngine" -> result.success(PartyService.engineSnapshot())
                "partyEngineRelease" -> {
                    PartyService.releaseEngine()
                    result.success(true)
                }
                "stopInviteWatch" -> { stopInviteWatch(); result.success(true) }
                "consumeJoinUrl" -> {
                    val url = pendingJoinUrl
                    pendingJoinUrl = null
                    result.success(url)
                }
                "requestMic" -> {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        result.success(true)
                    } else {
                        val alreadyPending = pendingMicResults.isNotEmpty()
                        pendingMicResults.add(result)
                        // A dialog is already up for an earlier caller — queue behind
                        // it instead of firing requestPermissions again (that's what
                        // used to clobber the earlier call's result with false).
                        if (!alreadyPending) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC_REQ)
                    }
                }
                else -> result.notImplemented()
            }
        }
        // Forward MediaSession transport events from the service to Dart.
        InstallStatusReceiver.statusSink = { msg ->
            Handler(Looper.getMainLooper()).post { channel?.invokeMethod("installStatus", msg) }
        }
        MusicService.transportSink = { event ->
            Handler(Looper.getMainLooper()).post {
                channel?.invokeMethod("transport", event)
            }
        }
        // Notification / floating-bubble controls for the party call.
        PartyService.actionSink = { action ->
            Handler(Looper.getMainLooper()).post {
                channel?.invokeMethod("partyAction", action)
            }
        }
        // Tapping an invite notification when the app was killed delivers the
        // join URL as the launch intent. Posting it on the next loop turn
        // races Dart's setMethodCallHandler and the message is dropped.
        // Hold it until Dart calls consumeJoinUrl.
        intent?.getStringExtra("joinUrl")?.let { url ->
            intent.removeExtra("joinUrl")
            if (url.isNotBlank()) pendingJoinUrl = url
        }
    }

    // Android turns a controller button the page did not consume into a
    // fallback key (Generic.kcm: B/Y -> BACK, A/X/Start -> DPAD_CENTER, Select
    // -> MENU). In a game or stream that closed the stream or clicked its ✕
    // (phone test 2026-12-17). The game still reads the real button through
    // the Gamepad API; only the converted copy is dropped, and only while
    // Dart says a game or stream is open. The phone's own Back is not a
    // fallback, so it keeps working.
    @Volatile private var padFallbackBlocked = false
    private fun isPadSource(source: Int): Boolean =
        (source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (padFallbackBlocked && (event.flags and KeyEvent.FLAG_FALLBACK) != 0 && isPadSource(event.source)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        MusicService.transportSink = null
        PartyService.actionSink = null
        InstallStatusReceiver.statusSink = null
        stopService(Intent(this, MusicService::class.java))
        // Swiping the app away destroys the activity WebView. If a party is
        // live, hand the call to the service's own page instead of hanging up.
        val handoff = PartyService.partyLive && !PartyService.savedParty.isNullOrBlank()
        if (handoff) {
            val i = Intent(this, PartyService::class.java).setAction(PartyService.ACTION_ENGINE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
        } else {
            stopService(
                Intent(this, PartyService::class.java)
                    .setAction(PartyService.ACTION_STOP)
                    .putExtra(PartyService.EXTRA_FROM_PAGE, true)
            )
        }
        stopInviteWatch()
        channel = null
        super.onDestroy()
    }

    @Deprecated("FlutterActivity still routes results here")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == NATIVE_REQ) {
            val r = data?.getStringExtra(NativePlayerActivity.EXTRA_RESULT) ?: "{\"result\":\"closed\"}"
            channel?.invokeMethod("nativeExit", r)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra("joinUrl")?.let { url ->
            intent.removeExtra("joinUrl")
            if (url.isBlank()) return@let
            val ch = channel
            if (ch == null) pendingJoinUrl = url
            else Handler(Looper.getMainLooper()).post { ch.invokeMethod("openInvite", url) }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == MIC_REQ) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            pendingMicResults.forEach { it.success(granted) }
            pendingMicResults.clear()
        }
    }

    private fun ensureNotifyPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFY_REQ)
        }
    }

    private fun startInviteWatch(cid: String, origin: String, notifyKey: String,
                                 auth: String = "", invites: Boolean = true, nights: Boolean = true) {
        ensureNotifyPermission()
        InviteWatchService.start(this, cid, origin, notifyKey, auth, invites, nights)
    }

    private fun stopInviteWatch() { InviteWatchService.stop(this) }

    private fun takeScreenshot(result: MethodChannel.Result) {
        val window = window ?: run { result.success(null); return }
        val view = window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PixelCopy.request(window, bitmap, { copyResult ->
                if (copyResult == PixelCopy.SUCCESS) result.success(save(bitmap))
                else result.success(null)
            }, Handler(Looper.getMainLooper()))
        } else {
            @Suppress("DEPRECATION")
            view.draw(android.graphics.Canvas(bitmap))
            result.success(save(bitmap))
        }
    }

    private fun save(bitmap: Bitmap): String? {
        val name = "RetroVerse_" +
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/RetroVerse"
                )
            }
        }
        return try {
            val uri = contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
            ) ?: return null
            contentResolver.openOutputStream(uri)?.use { out: OutputStream ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            uri.toString()
        } catch (e: Exception) {
            null
        }
    }

    private fun installApk(path: String): String {
        val file = File(path)
        if (!file.exists()) return "missing"
        
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !packageManager.canRequestPackageInstalls()
        ) {
            startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                    .setData(Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return "needPermission"
        }

        // --- Robust PackageInstaller Session Approach ---
        return try {
            val packageInstaller = packageManager.packageInstaller
            val params = android.content.pm.PackageInstaller.SessionParams(
                android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL
            )
            val sessionId = packageInstaller.createSession(params)
            val session = packageInstaller.openSession(sessionId)

            session.openWrite("package", 0, file.length()).use { outputStream ->
                file.inputStream().use { inputStream -> inputStream.copyTo(outputStream) }
                session.fsync(outputStream)
            }

            // Result goes to a broadcast receiver, not this Activity: Android 14+
            // blocks the system's PendingIntent activity start (see InstallStatusReceiver).
            val statusIntent = Intent(this, InstallStatusReceiver::class.java).apply {
                action = ACTION_PACKAGE_INSTALL_STATUS
            }
            // MUTABLE is required: the system fills in the status extras.
            val pendingIntentFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            val pendingIntent = PendingIntent.getBroadcast(this, sessionId, statusIntent, pendingIntentFlags)
            session.commit(pendingIntent.intentSender)
            session.close()
            "ok"
        } catch (e: Exception) {
            // Fallback to the traditional method if Session fails
            try {
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri("", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
                "fallback_ok"
            } catch (fallbackEx: Exception) {
                "installer: ${fallbackEx.javaClass.simpleName}"
            }
        }
    }
}

/** Android TV / Google TV (leanback UI mode, or no touchscreen at all). */
fun isTv(ctx: android.content.Context): Boolean {
    val um = ctx.getSystemService(android.content.Context.UI_MODE_SERVICE) as? android.app.UiModeManager
    return um?.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
        !ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN)
}
