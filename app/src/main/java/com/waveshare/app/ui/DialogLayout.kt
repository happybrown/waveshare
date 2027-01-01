package com.waveshare.app.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding

/**
 * Placement for the centered Ocean sheets (the update sheet and the my-QR sheet).
 *
 * Both used to take their final size and bottom padding only after `show()`: a
 * `setOnShowListener` changed the window width and asked for insets again, so the first frame
 * drew at the dialog's default size and then jumped to the final size and position. Here the
 * width, gravity, background and the navigation-bar bottom padding are all set on the window and
 * the root *before* `show()`, so the first frame is already the final layout.
 */
object DialogLayout {

    /** Space kept free around a centered sheet: 16dp on each side. */
    const val SIDE_MARGIN_DP = 16

    /** Space kept free under a bottom sheet above the navigation bar / screen edge: 12dp. */
    const val BOTTOM_MARGIN_DP = 12

    /**
     * Width in px of a centered sheet on a screen [screenWidthPx] px wide: the screen minus the
     * side margins, capped at [maxWidthDp]. Never less than 1px, because a window width of 0
     * would mean MATCH_PARENT.
     */
    fun sheetWidthPx(
        screenWidthPx: Int,
        density: Float,
        maxWidthDp: Int,
        sideMarginDp: Int = SIDE_MARGIN_DP,
    ): Int {
        val marginsPx = (sideMarginDp * 2 * density).toInt()
        val maxWidthPx = (maxWidthDp * density).toInt()
        return minOf(screenWidthPx - marginsPx, maxWidthPx).coerceAtLeast(1)
    }

    /**
     * Bottom padding of a sheet root: its own bottom padding plus the bottom system-bar inset,
     * so the sheet's answers sit clear of 3-button and gesture navigation bars.
     */
    fun bottomPaddingPx(baseBottomPaddingPx: Int, systemBarsBottomPx: Int): Int =
        baseBottomPaddingPx + systemBarsBottomPx.coerceAtLeast(0)

    /**
     * Prepares [dialog] as a transparent, centered sheet of at most [maxWidthDp] around [root],
     * shown from [activity]. Call it after `dialog.setContentView(root)` and before
     * `dialog.show()`.
     *
     * The dialog window has no insets of its own before it is shown, so the starting
     * navigation-bar inset is read from the activity's decor view. The listener installed here
     * then follows any later change of the system bars (rotation, 3-button <-> gesture switch).
     */
    fun prepareCenteredSheet(dialog: Dialog, activity: Activity, root: View, maxWidthDp: Int) {
        val metrics = root.resources.displayMetrics
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.CENTER)
            setLayout(sheetWidthPx(metrics.widthPixels, metrics.density, maxWidthDp), ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val baseBottomPadding = root.paddingBottom
        val initialInset = activity.window?.decorView?.let { decor ->
            ViewCompat.getRootWindowInsets(decor)?.getInsets(WindowInsetsCompat.Type.systemBars())?.bottom
        } ?: 0
        applyBottomInsetPadding(root, baseBottomPadding, initialInset)
    }

    /**
     * Prepares [dialog] as a bottom-anchored sheet of at most [maxWidthDp] around [root], shown
     * from [activity] (the action sheet [WaveSheet] uses). Width, bottom-centering gravity,
     * transparent window and the navigation-bar bottom padding are all applied before
     * `show()`, so the first frame is already the final layout — no two-step jump.
     *
     * Like [prepareCenteredSheet], the starting navigation-bar inset is read from the
     * activity's decor view because the dialog window has no insets of its own before it is
     * shown; the listener then follows later changes (rotation, 3-button <-> gesture bars).
     */
    fun prepareBottomSheet(dialog: Dialog, activity: Activity, root: View, maxWidthDp: Int) {
        val metrics = root.resources.displayMetrics
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            setLayout(sheetWidthPx(metrics.widthPixels, metrics.density, maxWidthDp), ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val baseBottomPadding = root.paddingBottom
        val initialInset = activity.window?.decorView?.let { decor ->
            ViewCompat.getRootWindowInsets(decor)?.getInsets(WindowInsetsCompat.Type.systemBars())?.bottom
        } ?: 0
        applyBottomInsetPadding(root, baseBottomPadding, initialInset)
    }

    /**
     * Pads [root]'s bottom by the system-bar inset, starting from [initialInsetPx] now and
     * following later inset changes. A dispatch carrying the inset already applied is skipped,
     * so the dialog's first insets pass does not re-pad the root (and cannot make it jump).
     */
    fun applyBottomInsetPadding(root: View, baseBottomPaddingPx: Int, initialInsetPx: Int) {
        var appliedInsetPx = initialInsetPx.coerceAtLeast(0)
        root.updatePadding(bottom = bottomPaddingPx(baseBottomPaddingPx, appliedInsetPx))
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val barsBottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            if (barsBottom != appliedInsetPx) {
                appliedInsetPx = barsBottom
                view.updatePadding(bottom = bottomPaddingPx(baseBottomPaddingPx, barsBottom))
            }
            insets
        }
    }
}
