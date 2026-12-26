package com.shadowswords.shadowswords

import android.view.Gravity
import android.view.KeyEvent
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.flowWithLifecycle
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
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/**
 * Touch controls for the native player (RadialGamePad). Button ids are
 * Android keycodes, which LibretroDroid maps onto the libretro RetroPad:
 * BUTTON_A = east, B = south, X = north, Y = west. Labels follow each
 * console's own pad and its core's RetroPad mapping.
 */
object NativePads {
    private const val A = KeyEvent.KEYCODE_BUTTON_A
    private const val B = KeyEvent.KEYCODE_BUTTON_B
    private const val X = KeyEvent.KEYCODE_BUTTON_X
    private const val Y = KeyEvent.KEYCODE_BUTTON_Y
    private const val L1 = KeyEvent.KEYCODE_BUTTON_L1
    private const val R1 = KeyEvent.KEYCODE_BUTTON_R1
    private const val L2 = KeyEvent.KEYCODE_BUTTON_L2
    private const val R2 = KeyEvent.KEYCODE_BUTTON_R2
    private const val START = KeyEvent.KEYCODE_BUTTON_START
    private const val SELECT = KeyEvent.KEYCODE_BUTTON_SELECT
    const val MENU = KeyEvent.KEYCODE_BUTTON_MODE

    private data class Layout(
        /** Face buttons, listed clockwise from the right. */
        val face: List<Pair<Int, String>>,
        val l1: String? = null, val l2: String? = null,
        val r1: String? = null, val r2: String? = null,
        val select: String? = "SELECT", val start: String? = "START",
        /** Left stick as the main left control (N64) or as an extra. */
        val stickMain: Boolean = false, val stickExtra: Boolean = false,
        /** Right analog as a 4-way cross (N64 C buttons) or a stick. */
        val rightCross: String? = null, val rightStick: Boolean = false,
        val faceRotation: Float = 0f,
    )

    private fun layout(pad: NativeSystems.Pad) = when (pad) {
        // mupen64plus-next: RetroPad B = A, Y = B, L2 = Z, right analog = C.
        NativeSystems.Pad.N64 -> Layout(listOf(B to "A", Y to "B"), l1 = "L", l2 = "Z", r1 = "R",
            select = null, stickMain = true, rightCross = "C", faceRotation = 30f)
        NativeSystems.Pad.SNES -> Layout(listOf(A to "A", X to "X", Y to "Y", B to "B"), l1 = "L", r1 = "R")
        NativeSystems.Pad.GBA -> Layout(listOf(A to "A", B to "B"), l1 = "L", r1 = "R", faceRotation = 30f)
        NativeSystems.Pad.TWO -> Layout(listOf(A to "A", B to "B"), faceRotation = 30f)
        NativeSystems.Pad.FOUR -> Layout(listOf(A to "A", X to "X", Y to "Y", B to "B"), l1 = "L", r1 = "R")
        // genesis_plus_gx / picodrive: Y = A, B = B, A = C, L = X, X = Y, R = Z.
        NativeSystems.Pad.GENESIS -> Layout(listOf(A to "C", X to "Y", Y to "A", B to "B"), l1 = "X", r1 = "Z", select = "MODE")
        // Beetle PCE / PC-FX: A = I, B = II.
        NativeSystems.Pad.PCE -> Layout(listOf(A to "I", B to "II"), select = "SELECT", start = "RUN", faceRotation = 30f)
        NativeSystems.Pad.PSX -> Layout(listOf(A to "○", X to "△", Y to "□", B to "✕"), l1 = "L1", l2 = "L2", r1 = "R1", r2 = "R2", stickExtra = true)
        NativeSystems.Pad.PSP -> Layout(listOf(A to "○", X to "△", Y to "□", B to "✕"), l1 = "L", r1 = "R", stickExtra = true)
        NativeSystems.Pad.NDS -> Layout(listOf(A to "A", X to "X", Y to "Y", B to "B"), l1 = "L", r1 = "R")
        // FBNeo / MAME: buttons 1-4 on B A Y X, 5-6 on L R; SELECT = coin.
        NativeSystems.Pad.ARCADE -> Layout(listOf(A to "2", X to "4", Y to "3", B to "1"), l1 = "5", r1 = "6", select = "COIN")
        // VICE / PUAE / DOSBox Pure: RetroPad, SELECT opens their on-screen keyboard.
        // EKA2L1: A = OK, B = 5, Y = 7, X = 0, L/R = soft keys, L2/R2 = * #, Start = call, Select = C.
        NativeSystems.Pad.NGAGE -> Layout(listOf(A to "OK", X to "0", Y to "7", B to "5"), l1 = "◀", l2 = "*", r1 = "▶", r2 = "#",
            select = "C", start = "CALL")
        // MAME computers: keys.lua holds these keys while the button is down.
        NativeSystems.Pad.KEYS -> Layout(listOf(A to "RET", X to "X", Y to "Z", B to "SPACE"), l1 = "1", r1 = "2",
            select = "ESC", start = "RET", stickExtra = true)
        NativeSystems.Pad.COMPUTER -> Layout(listOf(A to "A", X to "X", Y to "Y", B to "FIRE"), l1 = "L", r1 = "R", select = "KEYS", stickExtra = true)
    }

    private val theme = RadialGamePadTheme(
        normalColor = 0x66201A12, pressedColor = 0x99E4B15A.toInt(),
        backgroundColor = 0x22000000, textColor = 0xDDFFE7B0.toInt(),
        normalStrokeColor = 0x66E4B15A, backgroundStrokeColor = 0x44E4B15A,
    )

    private fun btn(id: Int, label: String) = ButtonConfig(id = id, label = label, contentDescription = label)

    private fun left(l: Layout): RadialGamePadConfig {
        val dials = mutableListOf<SecondaryDialConfig>()
        l.l1?.let { dials += SecondaryDialConfig.SingleButton(3, 1f, 0f, btn(L1, it)) }
        l.l2?.let { dials += SecondaryDialConfig.SingleButton(2, 1f, 0f, btn(L2, it)) }
        l.select?.let { dials += SecondaryDialConfig.SingleButton(4, 1f, 0f, btn(SELECT, it)) }
        if (l.stickMain) dials += SecondaryDialConfig.Cross(8, 2, 2.2f, 0.1f, CrossConfig(GLRetroView.MOTION_SOURCE_DPAD))
        else if (l.stickExtra) dials += SecondaryDialConfig.Stick(9, 2, 2.2f, 0.1f, GLRetroView.MOTION_SOURCE_ANALOG_LEFT, contentDescription = "Stick")
        return RadialGamePadConfig(
            sockets = 12, theme = theme, haptic = hapticNow,
            primaryDial = if (l.stickMain) PrimaryDialConfig.Stick(GLRetroView.MOTION_SOURCE_ANALOG_LEFT, contentDescription = "Stick")
                else PrimaryDialConfig.Cross(CrossConfig(GLRetroView.MOTION_SOURCE_DPAD)),
            secondaryDials = dials,
        )
    }

    private fun right(l: Layout): RadialGamePadConfig {
        val dials = mutableListOf<SecondaryDialConfig>()
        l.r1?.let { dials += SecondaryDialConfig.SingleButton(3, 1f, 0f, btn(R1, it)) }
        l.r2?.let { dials += SecondaryDialConfig.SingleButton(2, 1f, 0f, btn(R2, it)) }
        l.start?.let { dials += SecondaryDialConfig.SingleButton(4, 1f, 0f, btn(START, it)) }
        dials += SecondaryDialConfig.SingleButton(10, 1f, -0.1f, btn(MENU, "MENU"))
        if (l.rightCross != null) dials += SecondaryDialConfig.Cross(8, 2, 2.2f, 0.1f,
            CrossConfig(GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, shape = CrossConfig.Shape.CIRCLE))
        else if (l.rightStick) dials += SecondaryDialConfig.Stick(8, 2, 2.2f, 0.1f, GLRetroView.MOTION_SOURCE_ANALOG_RIGHT)
        return RadialGamePadConfig(
            sockets = 12, theme = theme, haptic = hapticNow,
            primaryDial = PrimaryDialConfig.PrimaryButtons(l.face.map { btn(it.first, it.second) }, rotationInDegrees = l.faceRotation),
            secondaryDials = dials,
        )
    }

    // ---- RV-42: the player's own controls (per device; remaps per console) ----
    object Prefs {
        private fun p(ctx: android.content.Context) = ctx.getSharedPreferences("rv-pad", android.content.Context.MODE_PRIVATE)
        fun scale(ctx: android.content.Context) = p(ctx).getFloat("scale", 1f)
        fun alpha(ctx: android.content.Context) = p(ctx).getFloat("alpha", 1f)
        fun haptic(ctx: android.content.Context) = p(ctx).getBoolean("haptic", true)
        fun set(ctx: android.content.Context, scale: Float? = null, alpha: Float? = null, haptic: Boolean? = null) {
            p(ctx).edit().apply {
                scale?.let { putFloat("scale", it) }; alpha?.let { putFloat("alpha", it) }; haptic?.let { putBoolean("haptic", it) }
            }.apply()
        }
        /** Physical key -> console button, for one console. */
        fun remap(ctx: android.content.Context, sys: String): Map<Int, Int> = runCatching {
            val o = org.json.JSONObject(p(ctx).getString("map.$sys", "{}") ?: "{}")
            o.keys().asSequence().associate { it.toInt() to o.getInt(it) }
        }.getOrDefault(emptyMap())
        fun saveRemap(ctx: android.content.Context, sys: String, m: Map<Int, Int>) {
            val o = org.json.JSONObject(); m.forEach { (k, v) -> o.put(k.toString(), v) }
            p(ctx).edit().putString("map.$sys", o.toString()).apply()
        }
    }
    private var hapticNow = com.swordfish.radialgamepad.library.haptics.HapticConfig.PRESS

    /** No touchscreen (TV boxes): touch pads are useless, never show them. */
    fun noTouch(ctx: android.content.Context) = !ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN)

    /** A physical gamepad/joystick (Bluetooth or USB) is connected. */
    fun gamepadConnected(): Boolean = android.view.InputDevice.getDeviceIds().any { id ->
        val d = android.view.InputDevice.getDevice(id) ?: return@any false
        val src = d.sources
        !d.isVirtual && ((src and android.view.InputDevice.SOURCE_GAMEPAD) == android.view.InputDevice.SOURCE_GAMEPAD ||
            (src and android.view.InputDevice.SOURCE_JOYSTICK) == android.view.InputDevice.SOURCE_JOYSTICK)
    }

    /**
     * Hides the touch pads while a controller is connected (re-checked on
     * connect/disconnect). [forced] = the player's own choice from the menu:
     * null follows the controller, true/false overrides it.
     */
    class Visibility(private val act: ComponentActivity, private val views: List<android.view.View>) : android.hardware.input.InputManager.InputDeviceListener {
        var forced: Boolean? = null
            set(v) { field = v; apply() }
        val shown get() = views.firstOrNull()?.visibility == android.view.View.VISIBLE
        private val im = act.getSystemService(android.hardware.input.InputManager::class.java)
        init { im.registerInputDeviceListener(this, android.os.Handler(android.os.Looper.getMainLooper())); apply()
            act.lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
                override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) { im.unregisterInputDeviceListener(this@Visibility) }
            })
        }
        fun detach() {
            im.unregisterInputDeviceListener(this)
            views.forEach { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        }
        fun apply() {
            val show = if (noTouch(act)) false else forced ?: !gamepadConnected()
            views.forEach { it.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE }
        }
        override fun onInputDeviceAdded(id: Int) = apply()
        override fun onInputDeviceRemoved(id: Int) = apply()
        override fun onInputDeviceChanged(id: Int) = apply()
    }

    fun attach(act: ComponentActivity, root: FrameLayout, pad: NativeSystems.Pad, onEvent: (Event) -> Unit): Visibility {
        val l = layout(pad)
        hapticNow = if (Prefs.haptic(act)) com.swordfish.radialgamepad.library.haptics.HapticConfig.PRESS
            else com.swordfish.radialgamepad.library.haptics.HapticConfig.OFF
        val leftPad = RadialGamePad(left(l), 8f, act).apply { gravityX = -1f; gravityY = 1f; alpha = Prefs.alpha(act) }
        val rightPad = RadialGamePad(right(l), 8f, act).apply { gravityX = 1f; gravityY = 1f; alpha = Prefs.alpha(act) }
        val dm = act.resources.displayMetrics
        val size = (minOf(dm.heightPixels, dm.widthPixels) * 0.55 * Prefs.scale(act)).toInt()
        root.addView(leftPad, FrameLayout.LayoutParams(size, size, Gravity.BOTTOM or Gravity.START))
        root.addView(rightPad, FrameLayout.LayoutParams(size, size, Gravity.BOTTOM or Gravity.END))
        act.lifecycleScope.launch {
            merge(leftPad.events(), rightPad.events())
                .flowWithLifecycle(act.lifecycle, Lifecycle.State.RESUMED)
                .collect { onEvent(it) }
        }
        return Visibility(act, listOf(leftPad, rightPad))
    }
}
