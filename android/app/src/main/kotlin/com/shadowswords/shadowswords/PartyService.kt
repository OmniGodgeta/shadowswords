package com.shadowswords.shadowswords

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import java.net.URLEncoder
import kotlin.math.abs

/**
 * Keeps a RetroVerse party call alive while the app is in the background and
 * shows a floating bubble over other apps.
 *
 * While the activity is open, the call runs in the main WebView and this
 * service only holds the process and the bubble. Swiping the app away used to
 * destroy that WebView. The activity then starts ACTION_ENGINE, and this
 * service loads the same party in its own hidden WebView so the call stays up.
 */
class PartyService : Service() {

    companion object {
        /** Set by MainActivity; receives "mute" | "unmute" | "leave". */
        var actionSink: ((String) -> Unit)? = null
        @Volatile var partyLive = false
        var savedOrigin: String? = null
        var savedParty: String? = null
        var savedCid: String? = null
        var savedWatcher = false
        var savedKey: String? = null
        private var instance: PartyService? = null

        /** Non-null only while the hidden call WebView is the one in the call. */
        fun engineSnapshot(): HashMap<String, Any>? {
            val svc = instance ?: return null
            val id = savedParty
            if (svc.engine == null || id.isNullOrBlank()) return null
            return hashMapOf("id" to id, "watcher" to savedWatcher, "muted" to svc.muted)
        }

        fun releaseEngine() {
            instance?.destroyEngineOnly()
        }

        const val ACTION_START = "com.shadowswords.shadowswords.PARTY_START"
        const val ACTION_STOP = "com.shadowswords.shadowswords.PARTY_STOP"
        const val ACTION_MUTE = "com.shadowswords.shadowswords.PARTY_MUTE"
        const val ACTION_ENGINE = "com.shadowswords.shadowswords.PARTY_ENGINE"
        const val EXTRA_MUTED = "muted"
        const val EXTRA_ORIGIN = "origin"
        const val EXTRA_PARTY = "partyId"
        const val EXTRA_CID = "cid"
        const val EXTRA_WATCHER = "watcher"
        const val EXTRA_KEY = "notifyKey"
        /** Stop requested by the page. Do not tell the page to leave again. */
        const val EXTRA_FROM_PAGE = "fromPage"
        private const val CHANNEL = "ssw_party"
        private const val NOTIF_ID = 43
    }

    private var engine: WebView? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var bubble: TextView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var wm: WindowManager? = null
    private var muted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            // START_STICKY used to relaunch this after the process died, with
            // no WebView left to run the call, and without startForeground —
            // which crashes a microphone foreground service on recent SDKs.
            try { startInForeground() } catch (_: Exception) { /* */ }
            removeBubble()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_STOP -> {
                // The page already called partyLeave. Echoing "leave" posted
                // party:false again, which started this service again, forever.
                // The notification's Leave button is the one case that must
                // tell the page. When the hidden engine owns the call, it
                // answers by calling AndroidParty.leave(), which stops us.
                if (!intent.getBooleanExtra(EXTRA_FROM_PAGE, false)) {
                    if (engine != null) {
                        tellPage("leave")
                        return START_NOT_STICKY
                    }
                    actionSink?.invoke("leave")
                }
                partyLive = false
                destroyEngineOnly()
                removeBubble()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_MUTE -> {
                muted = intent.getBooleanExtra(EXTRA_MUTED, !muted)
                tellPage(if (muted) "mute" else "unmute")
                updateNotification()
                updateBubble()
            }
            ACTION_ENGINE -> {
                startInForeground()
                showBubble()
                startEngine()
                updateNotification()
                updateBubble()
            }
            ACTION_START -> {
                muted = intent.getBooleanExtra(EXTRA_MUTED, false)
                intent.getStringExtra(EXTRA_ORIGIN)?.let { savedOrigin = it }
                intent.getStringExtra(EXTRA_PARTY)?.let { savedParty = it }
                intent.getStringExtra(EXTRA_CID)?.let { savedCid = it }
                if (intent.hasExtra(EXTRA_WATCHER)) savedWatcher = intent.getBooleanExtra(EXTRA_WATCHER, false)
                intent.getStringExtra(EXTRA_KEY)?.let { savedKey = it }
                partyLive = !savedParty.isNullOrBlank()
                startInForeground()
                showBubble()
                // showBubble() no-ops when the bubble already exists; still
                // refresh emoji + notification when the site re-posts mute state.
                updateNotification()
                updateBubble()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (instance == this) instance = null
        partyLive = false
        destroyEngineOnly()
        removeBubble()
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) { /* already stopped */ }
        super.onDestroy()
    }

    private fun tellPage(action: String) {
        val web = engine
        if (web != null) {
            web.post {
                web.evaluateJavascript(
                    "window.__sswPartyAction&&window.__sswPartyAction('$action')",
                    null
                )
            }
        } else {
            actionSink?.invoke(action)
        }
    }

    private fun startEngine() {
        if (engine != null) return
        val origin = savedOrigin?.trimEnd('/') ?: return
        val id = savedParty ?: return
        val cid = savedCid ?: return
        val web = WebView(applicationContext)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.settings.userAgentString = web.settings.userAgentString + " ShadowSwordsApp"
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                request.grant(request.resources)
            }
        }
        web.addJavascriptInterface(object {
            @JavascriptInterface
            fun muted(on: Boolean) {
                mainHandler.post {
                    muted = on
                    updateNotification()
                    updateBubble()
                }
            }

            @JavascriptInterface
            fun leave() {
                // The page still has to POST /party/leave. Destroying the
                // WebView on this same turn cancels that request.
                mainHandler.postDelayed({
                    partyLive = false
                    destroyEngineOnly()
                    removeBubble()
                    try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) { /* */ }
                    stopSelf()
                }, 400)
            }
        }, "AndroidParty")
        val watcher = if (savedWatcher) "1" else "0"
        val url = "$origin/?partyEngine=" + URLEncoder.encode(id, "UTF-8") +
            "&cid=" + URLEncoder.encode(cid, "UTF-8") +
            "&watcher=$watcher"
        web.loadUrl(url)
        engine = web
    }

    private fun destroyEngineOnly() {
        val web = engine ?: return
        engine = null
        web.post {
            try { web.stopLoading() } catch (_: Exception) { /* */ }
            try { web.destroy() } catch (_: Exception) { /* */ }
        }
    }

    private fun startInForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Party call", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val mute = PendingIntent.getService(
            this, 1,
            Intent(this, PartyService::class.java).setAction(ACTION_MUTE).putExtra(EXTRA_MUTED, !muted),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val leave = PendingIntent.getService(
            this, 2, Intent(this, PartyService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("RetroVerse party")
            .setContentText(if (muted) "On a call · microphone muted" else "On a call · microphone live")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, if (muted) "Unmute" else "Mute", mute)
            .addAction(0, "Leave", leave)
            .build()
    }

    // ---- floating bubble (needs SYSTEM_ALERT_WINDOW) ----------------------
    private fun showBubble() {
        if (bubble != null) return
        if (!Settings.canDrawOverlays(this)) return
        val manager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = manager
        val density = resources.displayMetrics.density
        val size = (56 * density).toInt()
        val view = TextView(this).apply {
            text = if (muted) "🔇" else "🎙"
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#CC06060C"))
                setStroke((2 * density).toInt(), Color.parseColor("#FFD23D"))
            }
        }
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        val params = WindowManager.LayoutParams(size, size, type, flags, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (24 * density).toInt()
            y = (resources.displayMetrics.heightPixels * 0.28).toInt()
        }
        lp = params
        view.setOnTouchListener(object : View.OnTouchListener {
            private var downX = 0f; private var downY = 0f
            private var startX = 0; private var startY = 0
            private var dragged = false
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX; downY = e.rawY
                        startX = params.x; startY = params.y; dragged = false; return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (e.rawX - downX).toInt(); val dy = (e.rawY - downY).toInt()
                        if (abs(dx) > 12 || abs(dy) > 12) dragged = true
                        params.x = startX + dx; params.y = startY + dy
                        wm?.updateViewLayout(v, params); return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!dragged) openApp()
                        return true
                    }
                    else -> return false
                }
            }
        })
        view.setOnLongClickListener {
            muted = !muted
            tellPage(if (muted) "mute" else "unmute")
            updateNotification(); updateBubble(); true
        }
        bubble = view
        try {
            manager.addView(view, params)
        } catch (e: Exception) {
            bubble = null
        }
    }

    private fun updateBubble() { bubble?.text = if (muted) "🔇" else "🎙" }

    private fun removeBubble() {
        bubble?.let { runCatching { wm?.removeView(it) } }
        bubble = null
        wm = null
        lp = null
    }

    private fun openApp() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
    }
}
