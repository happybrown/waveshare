package com.waveshare.app.ui

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.waveshare.app.R

/**
 * One row of a [WaveSheet] action menu.
 *
 * [iconRes] 0 leaves the icon column empty (the label still lines up with the icon rows of the
 * same sheet); [destructive] paints icon and label danger red; [checked] shows a trailing
 * accent check for the current choice (e.g. the active HEX grouping).
 */
data class ActionItem(
    val label: String,
    val iconRes: Int = 0,
    val subtitle: String? = null,
    val destructive: Boolean = false,
    val checked: Boolean = false,
    val onClick: () -> Unit,
)

/** Colours of one [WaveSheet] surface: the app tokens or the fixed viewer dark chrome. */
data class WaveSheetPalette(
    val surface: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val icon: Int,
    val accent: Int,
    val danger: Int,
    val handle: Int,
    val divider: Int,
)

/**
 * The shared rounded action menu that replaces every stock OS popup menu (v0.29.0).
 *
 * A bottom-anchored Ocean card with a drag handle, optional title/subtitle, icon-tinted rows
 * (52dp touch target, rounded ripple), a trailing check for the current choice and danger-red
 * emphasis for destructive actions. The app file manager and settings use the day/night `ws_*`
 * tokens (`darkMode = false`); the built-in viewers pass `darkMode = true` for the fixed
 * `#1B2028` viewer chrome that blends with their black canvas regardless of the system theme.
 *
 * Width, bottom gravity and the navigation-bar bottom padding are all applied before `show()`
 * through [DialogLayout.prepareBottomSheet], so the first frame is already the final layout (no
 * two-step jump). Long menus (17 actions in the text viewer, 13 in file selection) cap the list
 * to the room left on screen and scroll inside the card instead of pushing it off-screen.
 */
object WaveSheet {

    /** Widest a menu sheet gets on tablets; phones use the screen minus the side margins. */
    const val MAX_WIDTH_DP = 480

    /** Smallest touch target of a row; rows with a subtitle grow past it. */
    const val ROW_MIN_HEIGHT_DP = 52

    /** Height estimate of a single-line row, used only to decide whether the list must scroll. */
    const val ROW_ESTIMATE_DP = 56

    /** Height estimate of a row that carries a subtitle. */
    const val ROW_ESTIMATE_SUBTITLE_DP = 68

    private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    /**
     * Fixed dark palette for the built-in viewers (`darkMode = true`): the `#1B2028` sheet
     * surface, `#F3F6FA` ink, ocean-blue accent and soft red danger, matching the viewer bars.
     */
    fun viewerDarkPalette(): WaveSheetPalette = WaveSheetPalette(
        surface = 0xFF1B2028.toInt(),
        textPrimary = 0xFFF3F6FA.toInt(),
        textSecondary = 0xFFA9B6C7.toInt(),
        icon = 0xFFA9B6C7.toInt(),
        accent = 0xFF5AA9FF.toInt(),
        danger = 0xFFFF8A8A.toInt(),
        handle = 0xFF3D4859.toInt(),
        divider = 0xFF2A3341.toInt(),
    )

    /** Palette for a sheet: the fixed viewer dark palette or the app's light/dark `ws_*` tokens. */
    fun paletteFor(context: Context, darkMode: Boolean): WaveSheetPalette {
        if (darkMode) return viewerDarkPalette()
        return WaveSheetPalette(
            surface = ContextCompat.getColor(context, R.color.ws_card),
            textPrimary = ContextCompat.getColor(context, R.color.ws_text_primary),
            textSecondary = ContextCompat.getColor(context, R.color.ws_text_secondary),
            icon = ContextCompat.getColor(context, R.color.ws_text_secondary),
            accent = ContextCompat.getColor(context, R.color.ws_accent),
            danger = ContextCompat.getColor(context, R.color.ws_danger),
            handle = ContextCompat.getColor(context, R.color.ws_stroke),
            divider = ContextCompat.getColor(context, R.color.ws_divider),
        )
    }

    /** Estimated height of one row at [density] for [hasSubtitle]. */
    fun estimatedRowHeightPx(hasSubtitle: Boolean, density: Float): Int =
        ((if (hasSubtitle) ROW_ESTIMATE_SUBTITLE_DP else ROW_ESTIMATE_DP) * density + 0.5f).toInt()

    /**
     * Height of the scrollable list for [itemCount] rows of [rowHeightPx], never taller than
     * [maxHeightPx]. Callers use WRAP_CONTENT while the estimated content is no taller than the
     * cap, so a short menu has no inner padding and a long menu scrolls inside the sheet.
     */
    fun listHeightPx(itemCount: Int, rowHeightPx: Int, maxHeightPx: Int): Int {
        val total = itemCount.coerceAtLeast(0).toLong() * rowHeightPx.coerceAtLeast(0).toLong()
        return total.coerceAtMost(maxHeightPx.coerceAtLeast(0).toLong()).toInt()
    }

    /**
     * Room left for the item list on a screen [screenHeightPx] px tall: the screen minus the top
     * and bottom system-bar insets, the fixed sheet chrome (handle, header, paddings) and a
     * breathing strip, but never below [minListHeightPx] (at least two rows stay reachable).
     */
    fun maxListHeightPx(
        screenHeightPx: Int,
        topInsetPx: Int,
        bottomInsetPx: Int,
        chromeHeightPx: Int,
        minListHeightPx: Int,
    ): Int {
        val available = screenHeightPx -
            topInsetPx.coerceAtLeast(0) -
            bottomInsetPx.coerceAtLeast(0) -
            chromeHeightPx.coerceAtLeast(0)
        return available.coerceAtLeast(minListHeightPx.coerceAtLeast(0))
    }

    /**
     * Shows [items] as a rounded action sheet over [activity] and returns the shown dialog, or
     * null when there is nothing to show. Tapping a row dismisses the sheet and then runs its
     * [ActionItem.onClick]; tapping outside or Back closes it without a choice.
     */
    fun show(
        activity: AppCompatActivity,
        items: List<ActionItem>,
        title: String? = null,
        subtitle: String? = null,
        darkMode: Boolean = false,
    ): Dialog? {
        if (items.isEmpty()) return null

        val density = activity.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()
        fun sp(value: Float): Float = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, value, activity.resources.displayMetrics
        )

        val palette = paletteFor(activity, darkMode)
        val surfaceRes = if (darkMode) R.drawable.bg_sheet_menu_dark else R.drawable.bg_sheet_menu
        val rippleRes = if (darkMode) R.drawable.bg_ripple_menu_row_dark else R.drawable.bg_ripple_menu_row
        val hasHeader = !title.isNullOrBlank() || !subtitle.isNullOrBlank()

        // Outer transparent container: its bottom padding is the floating margin above the
        // navigation bar; DialogLayout adds the bar's own inset on top of it before show().
        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(DialogLayout.BOTTOM_MARGIN_DP))
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(activity, surfaceRes)
            clipToOutline = true
        }
        outer.addView(card, LinearLayout.LayoutParams(MATCH, WRAP))

        // ---- drag handle pill ----
        val handleBlock = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(10), 0, dp(4))
        }
        handleBlock.addView(
            View(activity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(2).toFloat()
                    setColor(palette.handle)
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(dp(40), dp(4))
        )
        card.addView(handleBlock, LinearLayout.LayoutParams(MATCH, WRAP))

        // ---- optional title / subtitle ----
        if (hasHeader) {
            val header = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(22), dp(6), dp(22), dp(12))
            }
            if (!title.isNullOrBlank()) {
                header.addView(
                    TextView(activity).apply {
                        text = title
                        setTextColor(palette.textPrimary)
                        setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(18f))
                        setTypeface(typeface, Typeface.BOLD)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        includeFontPadding = false
                    },
                    LinearLayout.LayoutParams(MATCH, WRAP)
                )
            }
            if (!subtitle.isNullOrBlank()) {
                header.addView(
                    TextView(activity).apply {
                        text = subtitle
                        setTextColor(palette.textSecondary)
                        setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(13f))
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        includeFontPadding = false
                    },
                    LinearLayout.LayoutParams(MATCH, WRAP).apply {
                        if (!title.isNullOrBlank()) topMargin = dp(3)
                    }
                )
            }
            card.addView(header, LinearLayout.LayoutParams(MATCH, WRAP))
            card.addView(
                View(activity).apply { setBackgroundColor(palette.divider) },
                LinearLayout.LayoutParams(MATCH, dp(1))
            )
        }

        // ---- action rows ----
        val anyIcon = items.any { it.iconRes != 0 }
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        var dialogRef: Dialog? = null
        val labelTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        items.forEach { item ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(ROW_MIN_HEIGHT_DP)
                setPadding(dp(12), dp(8), dp(14), dp(8))
                background = ContextCompat.getDrawable(activity, rippleRes)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialogRef?.dismiss()
                    item.onClick()
                }
            }

            if (anyIcon) {
                val iconTint = when {
                    item.destructive -> palette.danger
                    item.checked -> palette.accent
                    else -> palette.icon
                }
                val iconView = if (item.iconRes != 0) {
                    ImageView(activity).apply {
                        setImageResource(item.iconRes)
                        imageTintList = ColorStateList.valueOf(iconTint)
                        scaleType = ImageView.ScaleType.CENTER_INSIDE
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                } else {
                    Space(activity)
                }
                row.addView(
                    iconView,
                    LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(14) }
                )
            }

            val textColumn = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            textColumn.addView(
                TextView(activity).apply {
                    text = item.label
                    setTextColor(if (item.destructive) palette.danger else palette.textPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(15.5f))
                    typeface = labelTypeface
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    includeFontPadding = false
                    setLineSpacing(0f, 1.15f)
                },
                LinearLayout.LayoutParams(MATCH, WRAP)
            )
            if (!item.subtitle.isNullOrBlank()) {
                textColumn.addView(
                    TextView(activity).apply {
                        text = item.subtitle
                        setTextColor(palette.textSecondary)
                        setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f))
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        includeFontPadding = false
                    },
                    LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(2) }
                )
            }
            row.addView(textColumn, LinearLayout.LayoutParams(0, WRAP, 1f))

            if (item.checked) {
                row.addView(
                    ImageView(activity).apply {
                        setImageResource(R.drawable.ic_check)
                        imageTintList = ColorStateList.valueOf(palette.accent)
                        scaleType = ImageView.ScaleType.CENTER_INSIDE
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(10) }
                )
            }
            list.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
        }

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(list, ViewGroup.LayoutParams(MATCH, WRAP))
        }

        // Cap the list to the room left on screen so a 17-item menu scrolls inside the card.
        val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
            ?.getInsets(WindowInsetsCompat.Type.systemBars())
        val topInset = insets?.top ?: 0
        val bottomInset = insets?.bottom ?: 0
        val headerPx = if (hasHeader) {
            dp(6 + 12 + 1) + dp(24) + (if (!subtitle.isNullOrBlank()) dp(20) else 0)
        } else 0
        val chromeHeightPx = dp(18) + headerPx + dp(12) + dp(DialogLayout.BOTTOM_MARGIN_DP + 8)
        val maxListHeight = maxListHeightPx(
            screenHeightPx = activity.resources.displayMetrics.heightPixels,
            topInsetPx = topInset,
            bottomInsetPx = bottomInset,
            chromeHeightPx = chromeHeightPx,
            minListHeightPx = dp(ROW_MIN_HEIGHT_DP * 2),
        )
        val hasSubtitle = items.any { !it.subtitle.isNullOrBlank() }
        val estimatedContent = listHeightPx(
            itemCount = items.size,
            rowHeightPx = estimatedRowHeightPx(hasSubtitle, density),
            maxHeightPx = Int.MAX_VALUE,
        )
        val listHeight = if (estimatedContent > maxListHeight) maxListHeight else WRAP
        card.addView(scroll, LinearLayout.LayoutParams(MATCH, listHeight))

        val dialog = Dialog(activity)
        dialogRef = dialog
        dialog.setContentView(outer)
        dialog.window?.setDimAmount(if (darkMode) 0.62f else 0.42f)
        DialogLayout.prepareBottomSheet(dialog, activity, outer, MAX_WIDTH_DP)
        dialog.show()
        return dialog
    }
}
