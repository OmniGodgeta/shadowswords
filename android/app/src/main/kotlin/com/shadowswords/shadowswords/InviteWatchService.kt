package com.shadowswords.shadowswords

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * RV-24: checks for invites and game night reminders while the app is in the
 * background. Samsung freezes a backgrounded app's process within seconds,
 * so a Handler loop in the activity stopped after one check; a foreground
 * service is not frozen. It shows one silent, minimised notification and
 * stops as soon as the app is back on screen.
 */
class InviteWatchService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var loop: Runnable? = null

    companion object {
        const val WATCH_CHANNEL = "retroverse_watch"
        const val INVITE_CHANNEL = "retroverse_invites"
        const val NIGHT_CHANNEL = "retroverse_nights"
        private const val FG_ID = 4242
        private val notified = LinkedHashSet<String>()

        fun start(ctx: Context, cid: String, origin: String, key: String, auth: String,
                  invites: Boolean, nights: Boolean): Boolean = try {
            val i = Intent(ctx, InviteWatchService::class.java).apply {
                putExtra("cid", cid); putExtra("origin", origin); putExtra("key", key)
                putExtra("auth", auth); putExtra("invites", invites); putExtra("nights", nights)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
            true
        } catch (_: Exception) { false }   // e.g. background start not allowed

        fun stop(ctx: Context) {
            try { ctx.stopService(Intent(ctx, InviteWatchService::class.java)) } catch (_: Exception) { }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cid = intent?.getStringExtra("cid") ?: ""
        val origin = intent?.getStringExtra("origin") ?: ""
        if (cid.isBlank() || origin.isBlank()) { stopSelf(); return START_NOT_STICKY }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(WATCH_CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(WATCH_CHANNEL, "Watching for invites", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Shown while the app is in the background and listening for invites and game nights"
                setShowBadge(false)
            })
        }
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).apply { addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK) },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val fg = NotificationCompat.Builder(this, WATCH_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle("Listening for invites")
            .setContentText("Turn off in RetroVerse Settings → Notifications")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true).setSilent(true).setShowWhen(false)
            .setContentIntent(open)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(FG_ID, fg, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(FG_ID, fg)
        } catch (_: Exception) { stopSelf(); return START_NOT_STICKY }
        startLoop(origin.trimEnd('/'), cid, intent!!.getStringExtra("key") ?: "", intent.getStringExtra("auth") ?: "",
            intent.getBooleanExtra("invites", true), intent.getBooleanExtra("nights", true))
        return START_NOT_STICKY
    }

    private fun startLoop(base: String, cid: String, key: String, auth: String, invites: Boolean, nights: Boolean) {
        loop?.let { handler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                Thread { poll(base, cid, key, auth, invites, nights) }.start()
                handler.postDelayed(this, 20000)
            }
        }
        loop = r
        handler.postDelayed(r, 1500)
    }

    private fun poll(base: String, cid: String, key: String, auth: String, invites: Boolean, nights: Boolean) {
        try {
            val c = (URL("$base/play/invites?cid=" + URLEncoder.encode(cid, "UTF-8")).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000; readTimeout = 8000; requestMethod = "GET"
                if (key.isNotBlank()) setRequestProperty("x-ssw-notify", key)
                if (auth.isNotBlank()) setRequestProperty("x-ssw-auth", auth)
            }
            val json = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val rem = if (nights) json.optJSONArray("reminders") else null
            if (rem != null) for (i in 0 until rem.length()) {
                val n = rem.getJSONObject(i)
                val id = "night:" + n.optString("id")
                if (n.optString("id").isEmpty() || !remember(id)) continue
                val mins = ((n.optLong("at") - System.currentTimeMillis()) / 60000).toInt()
                val whenTxt = if (mins > 0) "starts in $mins min" else "is starting now"
                val title = n.optString("name", "Game night"); val host = n.optString("host", "")
                handler.post { postNight(this, title, whenTxt, host, "$base/#/") }
            }
            val arr = if (invites) json.optJSONArray("invites") else null
            if (arr != null) {
                val enc = { s: String -> URLEncoder.encode(s, "UTF-8").replace("+", "%20") }
                for (i in 0 until arr.length()) {
                    val inv = arr.getJSONObject(i)
                    val id = inv.optString("id")
                    if (id.isEmpty() || !remember(id)) continue
                    val room = inv.optString("room"); val sys = inv.optString("sys"); val file = inv.optString("file")
                    val party = inv.optString("party")
                    // Encode each segment: ROM names contain spaces, brackets and sub-directories.
                    val filePath = file.split("/").joinToString("/") { enc(it) }
                    val partyQ = if (party.isNotEmpty()) "&party=" + enc(party) else ""
                    val join = if (room.isNotEmpty()) "$base/?join=" + enc(room) + partyQ + "#/play/" + enc(sys) + "/" + filePath else "$base/"
                    val from = inv.optString("fromName", "Someone"); val game = inv.optString("name", "a game")
                    handler.post { postInvite(this, from, game, join) }
                }
            }
        } catch (_: Exception) { /* offline or nothing new */ }
    }

    private fun remember(id: String): Boolean = synchronized(notified) {
        if (!notified.add(id)) return false
        while (notified.size > 60) notified.remove(notified.first())
        true
    }

    override fun onTaskRemoved(rootIntent: Intent?) { stopSelf() }   // app swiped away: stop listening

    override fun onDestroy() {
        loop?.let { handler.removeCallbacks(it) }
        loop = null
        super.onDestroy()
    }

    private fun postNight(ctx: Context, game: String, whenTxt: String, host: String, url: String) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(NIGHT_CHANNEL) == null)
                nm.createNotificationChannel(NotificationChannel(NIGHT_CHANNEL, "Game night reminders", NotificationManager.IMPORTANCE_HIGH))
            val intent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                putExtra("joinUrl", url)
            }
            val pi = PendingIntent.getActivity(ctx, (game + whenTxt).hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            nm.notify(("night" + game).hashCode(), NotificationCompat.Builder(ctx, NIGHT_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_my_calendar)
                .setContentTitle("Game night $whenTxt")
                .setContentText(if (host.isNotEmpty()) "$game with $host" else game)
                .setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_HIGH).setContentIntent(pi).build())
        } catch (_: Exception) { /* notifications not permitted */ }
    }

    private fun postInvite(ctx: Context, from: String, game: String, joinUrl: String) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(INVITE_CHANNEL) == null)
                nm.createNotificationChannel(NotificationChannel(INVITE_CHANNEL, "Netplay invites", NotificationManager.IMPORTANCE_HIGH))
            val intent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                putExtra("joinUrl", joinUrl)
            }
            val pi = PendingIntent.getActivity(ctx, joinUrl.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            nm.notify(joinUrl.hashCode(), NotificationCompat.Builder(ctx, INVITE_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("$from invited you")
                .setContentText("Tap to play $game together")
                .setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_HIGH).setContentIntent(pi).build())
        } catch (_: Exception) { /* notifications not permitted */ }
    }
}
