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
 * Android keycodes, which LibretroDroid maps onto the libretro RetroPad.
 *
 * N64 on mupen64plus-next: RetroPad B = A, Y = B, L2 = Z, L1 = L, R1 = R,
 * right analog = C buttons, left analog = stick.
 */
object NativePads {
    private val theme = RadialGamePadTheme(
        normalColor = 0x66201A12, pressedColor = 0x99E4B15A.toInt(),
        backgroundColor = 0x22000000, textColor = 0xDDFFE7B0.toInt(),
        normalStrokeColor = 0x66E4B15A, backgroundStrokeColor = 0x44E4B15A,
    )

    private fun btn(id: Int, label: String) = ButtonConfig(id = id, label = label, contentDescription = label)

    private fun n64Left() = RadialGamePadConfig(
        sockets = 12, theme = theme,
        primaryDial = PrimaryDialConfig.Stick(GLRetroView.MOTION_SOURCE_ANALOG_LEFT, contentDescription = "Stick"),
        secondaryDials = listOf(
            SecondaryDialConfig.DoubleButton(2, 0f, btn(KeyEvent.KEYCODE_BUTTON_L2, "Z")),
            SecondaryDialConfig.SingleButton(4, 1f, 0f, btn(KeyEvent.KEYCODE_BUTTON_L1, "L")),
            SecondaryDialConfig.Cross(8, 2, 2.2f, 0.1f, CrossConfig(GLRetroView.MOTION_SOURCE_DPAD)),
        ),
    )

    private fun n64Right() = RadialGamePadConfig(
        sockets = 12, theme = theme,
        primaryDial = PrimaryDialConfig.PrimaryButtons(
            listOf(btn(KeyEvent.KEYCODE_BUTTON_B, "A"), btn(KeyEvent.KEYCODE_BUTTON_Y, "B")),
            rotationInDegrees = 30f,
        ),
        secondaryDials = listOf(
            SecondaryDialConfig.DoubleButton(2, 0f, btn(KeyEvent.KEYCODE_BUTTON_R1, "R")),
            SecondaryDialConfig.SingleButton(4, 1f, 0f, btn(KeyEvent.KEYCODE_BUTTON_START, "START")),
            SecondaryDialConfig.SingleButton(10, 1f, -0.1f, btn(KeyEvent.KEYCODE_BUTTON_MODE, "MENU")),
            SecondaryDialConfig.Cross(8, 2, 2.2f, 0.1f, CrossConfig(GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, shape = CrossConfig.Shape.CIRCLE)),
        ),
    )

    private fun retroLeft() = RadialGamePadConfig(
        sockets = 12, theme = theme,
        primaryDial = PrimaryDialConfig.Cross(CrossConfig(GLRetroView.MOTION_SOURCE_DPAD)),
        secondaryDials = listOf(
            SecondaryDialConfig.DoubleButton(2, 0f, btn(KeyEvent.KEYCODE_BUTTON_L1, "L")),
            SecondaryDialConfig.SingleButton(4, 1f, 0f, btn(KeyEvent.KEYCODE_BUTTON_SELECT, "SELECT")),
            SecondaryDialConfig.SingleButton(3, 1f, 0f, btn(KeyEvent.KEYCODE_BUTTON_L2, "L2")),
            SecondaryDialConfig.Stick(9, 2, 2.2f, 0.1f, GLRetroView.MOTION_SOURCE_ANALOG_LEFT, contentDescription = "Stick"),
        ),
    )

    private fun retroRight() = RadialGamePadConfig(
        sockets = 12, theme = theme,
        primaryDial = PrimaryDialConfig.PrimaryButtons(listOf(
            btn(KeyEvent.KEYCODE_BUTTON_A, "A"), btn(KeyEvent.KEYCODE_BUTTON_X, "X"),
            btn(KeyEvent.KEYCODE_BUTTON_Y, "Y"), btn(KeyEvent.KEYCODE_BUTTON_B, "B"),
        )),
        secondaryDials = listOf(
            SecondaryDialConfig.DoubleButton(2, 0f, btn(KeyEvent.KEYCODE_BUTTON_R1, "R")),
            SecondaryDialConfig.SingleButton(4, 1f, 0f, btn(KeyEvent.KEYCODE_BUTTON_START, "START")),
            SecondaryDialConfig.SingleButton(3, 1f, 0f, btn(KeyEvent.KEYCODE_BUTTON_R2, "R2")),
            SecondaryDialConfig.SingleButton(10, 1f, -0.1f, btn(KeyEvent.KEYCODE_BUTTON_MODE, "MENU")),
        ),
    )

    fun attach(act: ComponentActivity, root: FrameLayout, pad: NativeSystems.Pad, onEvent: (Event) -> Unit) {
        val (lc, rc) = when (pad) {
            NativeSystems.Pad.N64 -> n64Left() to n64Right()
            NativeSystems.Pad.RETRO -> retroLeft() to retroRight()
        }
        val left = RadialGamePad(lc, 8f, act).apply { gravityX = -1f; gravityY = 1f }
        val right = RadialGamePad(rc, 8f, act).apply { gravityX = 1f; gravityY = 1f }
        val size = (act.resources.displayMetrics.heightPixels.coerceAtMost(act.resources.displayMetrics.widthPixels) * 0.55).toInt()
        root.addView(left, FrameLayout.LayoutParams(size, size, Gravity.BOTTOM or Gravity.START))
        root.addView(right, FrameLayout.LayoutParams(size, size, Gravity.BOTTOM or Gravity.END))
        act.lifecycleScope.launch {
            merge(left.events(), right.events())
                .flowWithLifecycle(act.lifecycle, Lifecycle.State.RESUMED)
                .collect { onEvent(it) }
        }
    }
}
