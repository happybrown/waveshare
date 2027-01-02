package com.waveshare.app.ui.viewer

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.waveshare.app.R

/**
 * Shared chrome for the built-in viewers so every one of them has the same commercial
 * file-manager tone: a 56dp toolbar with a 48dp touch-target back button and bold single-line
 * title, rounded count pills (`1 / 12`), and a bottom action bar whose buttons are at least
 * 48dp tall with a ripple.
 *
 * Full-screen viewers (image, media, PDF) float these bars over the content with a
 * transparent gradient scrim; document-style viewers (text, book, hex, HTML, font, APK) use
 * the solid dark bar. The bars carry no insets themselves: the activity root is padded by
 * [com.waveshare.app.ui.SystemBarInsets], so the bars sit clear of the system bars without a
 * second jump.
 */
internal object ViewerChrome {

    const val TOOLBAR_HEIGHT_DP = 56
    const val BOTTOM_BAR_HEIGHT_DP = 52
    const val TOUCH_TARGET_DP = 48

    const val TEXT_PRIMARY = 0xFFFFFFFF.toInt()
    private const val PILL_BG = 0x33FFFFFF
    private const val DISABLED_ALPHA = 0.35f

    private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    private fun px(context: Context, dp: Int): Int =
        (dp * context.resources.displayMetrics.density + 0.5f).toInt()

    /** Toolbar with a back icon, title and a trailing slot for count pills / prev-next arrows. */
    class TopBar internal constructor(
        val view: LinearLayout,
        val title: TextView,
        val trailing: LinearLayout,
        private val context: Context,
    ) {
        /** Adds a rounded count/info pill ("1 / 12") to the right of the title. */
        fun addPill(initial: String = ""): TextView {
            val pill = pill(context, initial)
            trailing.addView(
                pill,
                LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = px(context, 4) }
            )
            return pill
        }

        /** Adds previous/next file chevrons to the right of the title; returns them for state updates. */
        fun addNav(onPrev: () -> Unit, onNext: () -> Unit): NavButtons {
            val prev = iconButton(
                context, R.drawable.ic_chevron_left, context.getString(R.string.viewer_prev_item), onPrev
            )
            val next = iconButton(
                context, R.drawable.ic_chevron_right, context.getString(R.string.viewer_next_item), onNext
            )
            trailing.addView(prev, LinearLayout.LayoutParams(px(context, TOUCH_TARGET_DP), px(context, TOUCH_TARGET_DP)))
            trailing.addView(next, LinearLayout.LayoutParams(px(context, TOUCH_TARGET_DP), px(context, TOUCH_TARGET_DP)))
            return NavButtons(prev, next)
        }
    }

    /** The bottom action bar; buttons added through [text] / [icon] share size, colour and ripple. */
    class BottomBar internal constructor(val view: LinearLayout, private val context: Context) {
        private fun textButton(label: String, onClick: () -> Unit): TextView =
            TextView(context).apply {
                text = label
                setTextColor(TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                gravity = Gravity.CENTER
                maxLines = 1
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                minWidth = px(context, TOUCH_TARGET_DP)
                minHeight = px(context, TOUCH_TARGET_DP)
                setPadding(px(context, 12), px(context, 8), px(context, 12), px(context, 8))
                isClickable = true
                isFocusable = true
                background = ripple(context, borderless = true)
                setOnClickListener { onClick() }
            }

        fun text(label: String, onClick: () -> Unit): TextView {
            val button = textButton(label, onClick)
            view.addView(button, LinearLayout.LayoutParams(WRAP, px(context, TOUCH_TARGET_DP)))
            return button
        }

        fun icon(iconRes: Int, contentDesc: String, onClick: () -> Unit): ImageView {
            val button = iconButton(context, iconRes, contentDesc, onClick)
            view.addView(button, LinearLayout.LayoutParams(px(context, TOUCH_TARGET_DP), px(context, TOUCH_TARGET_DP)))
            return button
        }

        /** Text action that takes an equal share of the row width (5 actions fit 360dp). */
        fun weightedText(label: String, onClick: () -> Unit): TextView {
            val button = textButton(label, onClick)
            view.addView(button, LinearLayout.LayoutParams(0, px(context, TOUCH_TARGET_DP), 1f))
            return button
        }

        /** Icon action that takes an equal share of the row width. */
        fun weightedIcon(iconRes: Int, contentDesc: String, onClick: () -> Unit): ImageView {
            val button = iconButton(context, iconRes, contentDesc, onClick)
            view.addView(button, LinearLayout.LayoutParams(0, px(context, TOUCH_TARGET_DP), 1f))
            return button
        }
    }

    /** Previous/next pair whose disabled direction is dimmed and not clickable. */
    class NavButtons internal constructor(val prev: ImageView, val next: ImageView) {
        fun update(hasPrev: Boolean, hasNext: Boolean) {
            setIconEnabled(prev, hasPrev)
            setIconEnabled(next, hasNext)
        }
    }

    /**
     * Builds the 56dp toolbar. [scrim] draws the gradient overlay scrim (for full-screen
     * viewers over content); otherwise the solid dark bar is used. The caller sets the
     * layout params (e.g. `FrameLayout.LayoutParams ... gravity = Gravity.TOP`).
     */
    fun topBar(
        context: Context,
        title: String,
        scrim: Boolean = false,
        onBack: () -> Unit,
    ): TopBar {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = px(context, TOOLBAR_HEIGHT_DP)
            setPadding(px(context, 4), px(context, 4), px(context, 8), px(context, 4))
            background = ContextCompat.getDrawable(
                context,
                if (scrim) R.drawable.bg_viewer_scrim_top else R.drawable.bg_viewer_bar
            )
        }
        val back = iconButton(context, R.drawable.ic_back, context.getString(R.string.viewer_back), onBack)
        bar.addView(back, LinearLayout.LayoutParams(px(context, TOUCH_TARGET_DP), px(context, TOUCH_TARGET_DP)))
        val titleView = TextView(context).apply {
            text = title
            setTextColor(TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        bar.addView(
            titleView,
            LinearLayout.LayoutParams(0, WRAP, 1f).apply {
                marginStart = px(context, 2)
                marginEnd = px(context, 8)
            }
        )
        val trailing = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bar.addView(trailing, LinearLayout.LayoutParams(WRAP, WRAP))
        return TopBar(bar, titleView, trailing, context)
    }

    /**
     * Builds the bottom action bar. [scrim] draws the bottom gradient scrim; [transparent]
     * leaves it clear when the caller wraps it in its own scrimmed container (image viewer).
     */
    fun bottomBar(
        context: Context,
        scrim: Boolean = false,
        transparent: Boolean = false,
    ): BottomBar {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = px(context, BOTTOM_BAR_HEIGHT_DP)
            setPadding(px(context, 4), px(context, 2), px(context, 4), px(context, 2))
            if (!transparent) {
                background = ContextCompat.getDrawable(
                    context,
                    if (scrim) R.drawable.bg_viewer_scrim_bottom else R.drawable.bg_viewer_bar
                )
            }
        }
        return BottomBar(bar, context)
    }

    /**
     * A bare horizontal action row without its own background, for callers that stack it under
     * another row inside one scrimmed container (e.g. the video seek row + action row).
     */
    fun actionsRow(context: Context): BottomBar {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = px(context, BOTTOM_BAR_HEIGHT_DP)
            setPadding(px(context, 4), 0, px(context, 4), 0)
        }
        return BottomBar(row, context)
    }

    /** Rounded translucent pill used for counters and page positions. */
    fun pill(context: Context, initial: String = ""): TextView =
        TextView(context).apply {
            text = initial
            setTextColor(TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            maxLines = 1
            includeFontPadding = false
            minHeight = px(context, 26)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = px(context, 99).toFloat()
                setColor(PILL_BG)
            }
            setPadding(px(context, 10), px(context, 4), px(context, 10), px(context, 4))
        }

    /** 48dp icon button with tinted glyph, ripple and content description. */
    fun iconButton(context: Context, iconRes: Int, contentDesc: String, onClick: () -> Unit): ImageView =
        ImageView(context).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(TEXT_PRIMARY)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(px(context, 12), px(context, 12), px(context, 12), px(context, 12))
            this.contentDescription = contentDesc
            isClickable = true
            isFocusable = true
            background = ripple(context, borderless = true)
            setOnClickListener { onClick() }
        }

    /** Dims and disables an icon button (e.g. previous page on the first page). */
    fun setIconEnabled(button: ImageView, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else DISABLED_ALPHA
    }

    private fun ripple(context: Context, borderless: Boolean): Drawable? {
        val value = TypedValue()
        val attr = if (borderless) {
            android.R.attr.selectableItemBackgroundBorderless
        } else {
            android.R.attr.selectableItemBackground
        }
        if (!context.theme.resolveAttribute(attr, value, true)) return null
        return ContextCompat.getDrawable(context, value.resourceId)
    }
}
