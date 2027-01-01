package com.waveshare.app.ui

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Pads [root] by the system bars so content is never hidden behind them and never
 * leaves a gap when they are absent.
 *
 * With soft navigation buttons the bottom inset is the button bar's height; with
 * gesture navigation it is only the gesture strip; with the bars hidden it is zero.
 * The same applies to the status bar on top. Original padding is preserved and the
 * listener re-runs whenever the bars change (rotation, navigation mode switch),
 * so the layout always matches the device's current bars. The IME inset is not
 * included: the window resizes for the keyboard instead.
 */
object SystemBarInsets {

    fun apply(root: View) {
        val initialLeft = root.paddingLeft
        val initialTop = root.paddingTop
        val initialRight = root.paddingRight
        val initialBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(
                initialLeft + bars.left,
                initialTop + bars.top,
                initialRight + bars.right,
                initialBottom + bars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }
}
