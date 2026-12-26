package com.shadowswords.shadowswords

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * RV-44: RetroAchievements in the app's own emulator (rcheevos rc_client,
 * compiled into liblibretrodroid.so — tool/libretrodroid-tap patch 4).
 *
 * Sign-in: the player types their RetroAchievements password once in Settings;
 * only the login token RetroAchievements returns is kept ("rv-ra" prefs).
 * Softcore: quick resume, rewind, cheats and fast forward keep working.
 */
object Cheevos {
    private const val TAG = "RVCheevos"
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(2)
    private var app: Context? = null
    private var ready = false
    private var nativeSignedIn = false
    private var userAgent = "RetroVerse"

    /** The game screen showing unlock banners. Called on the main thread. */
    interface Listener {
        fun onUnlock(title: String, description: String, badgeUrl: String?, points: Int)
        fun onMastered(title: String, badgeUrl: String?)
        fun onGameLoaded(unlocked: Int, total: Int, error: String?)
    }
    var listener: Listener? = null

    private var loginCb: ((Boolean, String?) -> Unit)? = null
    private var pendingLoad: Pair<Int, String>? = null

    /** RetroVerse system id -> RetroAchievements console id. */
    val CONSOLES = mapOf(
        "genesis" to 1, "megadrive" to 1, "megadrivejp" to 1, "n64" to 2, "snes" to 3, "sfc" to 3, "satellaview" to 3, "sufami" to 3,
        "gb" to 4, "gba" to 5, "gbc" to 6, "nes" to 7, "famicom" to 7, "fds" to 7, "pcengine" to 8, "tg16" to 8, "supergrafx" to 8,
        "segacd" to 9, "megacd" to 9, "sega32x" to 10, "mastersystem" to 11, "psx" to 12, "atarilynx" to 13, "ngp" to 14, "ngpc" to 14,
        "gamegear" to 15, "jaguar" to 17, "nds" to 18, "pokemini" to 24, "atari2600" to 25, "arcade" to 27, "fbneo" to 27,
        "virtualboy" to 28, "msx" to 29, "msx1" to 29, "msx2" to 29, "odyssey2" to 23, "sg-1000" to 33, "amstradcpc" to 37,
        "apple2" to 38, "saturn" to 39, "dreamcast" to 40, "psp" to 41, "3do" to 43, "colecovision" to 44, "intellivision" to 45,
        "vectrex" to 46, "pc88" to 47, "pcfx" to 49, "atari5200" to 50, "atari7800" to 51, "x68000" to 52, "wonderswan" to 53,
        "wonderswancolor" to 53, "neogeocd" to 56, "channelf" to 57, "supervision" to 63, "tic80" to 65, "megaduck" to 69,
        "arduboy" to 71, "wasm4" to 72, "arcadia" to 73, "pcenginecd" to 76,
    )

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("rv-ra", Context.MODE_PRIVATE)

    fun init(ctx: Context) {
        if (ready) return
        app = ctx.applicationContext
        try {
            System.loadLibrary("libretrodroid")
            nInit()
            val ver = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "1"
            userAgent = "RetroVerse/$ver ${nUserAgentClause()}"
            ready = true
        } catch (e: Throwable) { Log.w(TAG, "init failed", e) }
    }

    /** Signed in (a token is stored), whether or not this process has logged in yet. */
    fun signedIn(ctx: Context) = prefs(ctx).getString("token", "")!!.isNotEmpty()
    fun displayName(ctx: Context): String? = prefs(ctx).getString("name", null)?.takeIf { signedIn(ctx) }

    /** Password sign-in from Settings. The password is passed straight to rcheevos and not kept. */
    fun login(ctx: Context, user: String, pass: String, cb: (Boolean, String?) -> Unit) {
        init(ctx)
        if (!ready) { cb(false, "Achievements aren't available on this phone"); return }
        loginCb = cb
        nLoginPassword(user, pass)
    }

    fun logout(ctx: Context) {
        prefs(ctx).edit().clear().apply()
        if (ready) nLogout()
        nativeSignedIn = false
    }

    /** Start tracking a game (after the core runs). Logs in with the stored token first if needed. */
    fun startGame(ctx: Context, sys: String, romPath: String): Boolean {
        val console = CONSOLES[sys] ?: return false
        if (!signedIn(ctx)) return false
        init(ctx)
        if (!ready) return false
        if (nativeSignedIn) { nLoadGame(console, romPath); return true }
        pendingLoad = console to romPath
        val p = prefs(ctx)
        loginCb = null
        nLoginToken(p.getString("user", "")!!, p.getString("token", "")!!)
        return true
    }

    fun stopGame() {
        pendingLoad = null
        if (ready) nUnloadGame()
    }

    /** [unlocked, total, points unlocked, points total], or null. */
    fun summary(): IntArray? = if (ready) nSummary() else null

    // ---- called from native ----

    @JvmStatic fun http(id: Long, url: String, post: String?, contentType: String?) {
        pool.execute {
            var status = 0
            var body: ByteArray? = null
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 15000; c.readTimeout = 30000
                c.setRequestProperty("User-Agent", userAgent)
                if (post != null) {
                    c.requestMethod = "POST"; c.doOutput = true
                    c.setRequestProperty("Content-Type", contentType ?: "application/x-www-form-urlencoded")
                    c.outputStream.use { it.write(post.toByteArray()) }
                }
                status = c.responseCode
                body = (if (status in 200..399) c.inputStream else c.errorStream)?.use { it.readBytes() }
                c.disconnect()
            } catch (e: Exception) {
                status = -2 // RC_API_SERVER_RESPONSE_RETRYABLE_CLIENT_ERROR
                Log.w(TAG, "request failed: ${e.javaClass.simpleName}")
            }
            nHttpDone(id, status, body)
        }
    }

    @JvmStatic fun onEvent(type: Int, title: String?, desc: String?, badge: String?, points: Int) {
        main.post {
            when (type) {
                1 -> listener?.onUnlock(title ?: "", desc ?: "", badge, points)     // ACHIEVEMENT_TRIGGERED
                15 -> listener?.onMastered(title ?: "", badge)                       // GAME_COMPLETED
                else -> Log.i(TAG, "event $type ${title ?: ""} ${desc ?: ""}")
            }
        }
    }

    @JvmStatic fun onResult(what: Int, result: Int, msg: String?) {
        main.post {
            val ok = result == 0
            if (what == 1) {
                nativeSignedIn = ok
                val ctx = app
                if (ok && ctx != null) nUser()?.let { u ->
                    prefs(ctx).edit().putString("name", u[0]).putString("token", u[1]).putString("user", u[3]).apply()
                }
                if (!ok && loginCb == null && ctx != null && (result == -34 || result == -35) /* RC_INVALID_CREDENTIALS, RC_EXPIRED_TOKEN */) logout(ctx)
                loginCb?.invoke(ok, msg); loginCb = null
                Log.i(TAG, "login ${if (ok) "ok" else "failed: $msg"}")
                val p = pendingLoad; pendingLoad = null
                if (p != null) {
                    if (ok) nLoadGame(p.first, p.second) else listener?.onGameLoaded(0, 0, msg ?: "Couldn't sign in to RetroAchievements")
                }
            } else if (what == 2) {
                val s = if (ok) nSummary() else null
                Log.i(TAG, "game ${if (ok) "loaded ${s?.getOrNull(0)}/${s?.getOrNull(1)}" else "not loaded: $msg"}")
                listener?.onGameLoaded(s?.getOrNull(0) ?: 0, s?.getOrNull(1) ?: 0, if (ok) null else msg)
            }
        }
    }

    @JvmStatic private external fun nInit()
    @JvmStatic private external fun nUserAgentClause(): String
    @JvmStatic private external fun nHttpDone(id: Long, status: Int, body: ByteArray?)
    @JvmStatic private external fun nLoginPassword(user: String, pass: String)
    @JvmStatic private external fun nLoginToken(user: String, token: String)
    @JvmStatic private external fun nUser(): Array<String>?
    @JvmStatic private external fun nLogout()
    @JvmStatic private external fun nLoadGame(console: Int, path: String)
    @JvmStatic private external fun nUnloadGame()
    @JvmStatic private external fun nSummary(): IntArray?
    @JvmStatic external fun nIdle()
}
