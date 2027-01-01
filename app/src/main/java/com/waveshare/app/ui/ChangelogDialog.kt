package com.waveshare.app.ui

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.waveshare.app.R
import com.waveshare.app.update.ChangelogText
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * The changelog sheet opened from Settings → 이전 변경 내역.
 *
 * Draws the bundled CHANGELOG.md ([ChangelogText.VersionEntry]) as Ocean-styled version cards
 * on one centred sheet: the newest version is expanded first with a 최신 badge and an accent
 * outline, older versions start collapsed and open on tap. Each section has a coloured Korean
 * chip (추가·수정·변경·보안…) and nested bullets are indented. Colours come from the ws_*
 * palette so light and dark themes both read well, and width / bottom inset are set before
 * `show()` (via [DialogLayout.prepareCenteredSheet]) so the sheet does not jump on first frame.
 */
internal object ChangelogDialog {

    private const val MAX_WIDTH_DP = 560
    private const val MAX_HEIGHT_DP = 640

    private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    fun show(
        activity: AppCompatActivity,
        entries: List<ChangelogText.VersionEntry>,
        onDismiss: () -> Unit = {},
    ) {
        val density = activity.resources.displayMetrics.density
        fun px(dp: Int): Int = (dp * density + 0.5f).toInt()
        fun color(id: Int): Int = ContextCompat.getColor(activity, id)

        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            // Base spacing above the navigation bar; DialogLayout adds the bar's own inset.
            setPadding(0, 0, 0, px(12))
        }

        // One fixed card height so the list scrolls inside the sheet instead of pushing it off
        // screen, capped so it stays a centred sheet on tablets.
        val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
            ?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val screenHeight = activity.resources.displayMetrics.heightPixels
        val chromeHeight = (insets?.top ?: 0) + (insets?.bottom ?: 0)
        val cardHeight = minOf(
            px(MAX_HEIGHT_DP),
            (screenHeight - chromeHeight - px(16) - px(12)).coerceAtLeast(px(240))
        )

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(activity, R.drawable.bg_sheet_update)
            layoutParams = LinearLayout.LayoutParams(MATCH, cardHeight)
        }
        outer.addView(card)

        // ---- header: title, latest-version badge, subtitle, hint ----
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(22), px(20), px(22), px(14))
        }
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(
            text(activity, activity.getString(R.string.settings_changelog_sheet_title), 20f, color(R.color.ws_text_primary), bold = true),
            LinearLayout.LayoutParams(0, WRAP, 1f)
        )
        entries.firstOrNull()?.let { latest ->
            headerRow.addView(latestBadge(activity, latest.label, ::px))
        }
        header.addView(headerRow)
        header.addView(
            text(activity, activity.getString(R.string.settings_changelog_sheet_sub), 13f, color(R.color.ws_text_secondary)).apply {
                setLineSpacing(0f, 1.2f)
            },
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = px(4) }
        )
        if (entries.size > 1) {
            header.addView(
                text(activity, activity.getString(R.string.settings_changelog_hint), 12f, color(R.color.ws_text_muted)),
                LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = px(6) }
            )
        }
        card.addView(header)
        card.addView(View(activity).apply { setBackgroundColor(color(R.color.ws_stroke)) }, LinearLayout.LayoutParams(MATCH, px(1)))

        // ---- scrollable version cards ----
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(14), px(12), px(14), px(14))
        }
        entries.forEachIndexed { i, entry ->
            list.addView(
                versionCard(activity, entry, isLatest = i == 0, expanded = i == 0),
                LinearLayout.LayoutParams(MATCH, WRAP).apply {
                    if (i != entries.lastIndex) bottomMargin = px(10)
                }
            )
        }
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH, 0, 1f)
            isFillViewport = true
            addView(list)
        }
        card.addView(scroll)

        // ---- footer: close ----
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(px(16), px(6), px(16), px(12))
        }
        lateinit var dialog: Dialog
        footer.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.help_close)
                setTextColor(color(R.color.ws_accent))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                minHeight = px(44)
                minWidth = px(64)
                includeFontPadding = false
                setPadding(px(20), px(10), px(20), px(10))
                isClickable = true
                isFocusable = true
                background = ContextCompat.getDrawable(activity, R.drawable.bg_ripple_pill)
                setOnClickListener { dialog.dismiss() }
            },
            LinearLayout.LayoutParams(WRAP, WRAP)
        )
        card.addView(footer)

        dialog = Dialog(activity)
        dialog.setContentView(outer)
        DialogLayout.prepareCenteredSheet(dialog, activity, outer, MAX_WIDTH_DP)
        dialog.setOnDismissListener { onDismiss() }
        dialog.show()
    }

    private fun versionCard(
        activity: AppCompatActivity,
        entry: ChangelogText.VersionEntry,
        isLatest: Boolean,
        expanded: Boolean,
    ): View {
        val density = activity.resources.displayMetrics.density
        fun px(dp: Int): Int = (dp * density + 0.5f).toInt()
        fun color(id: Int): Int = ContextCompat.getColor(activity, id)

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(
                activity,
                if (isLatest) R.drawable.bg_changelog_card_latest else R.drawable.bg_changelog_card
            )
        }

        val chevron = ImageView(activity).apply {
            setImageResource(R.drawable.ic_arrow_downward)
            imageTintList = ColorStateList.valueOf(color(R.color.ws_text_secondary))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            rotation = if (expanded) 180f else 0f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = px(52)
            setPadding(px(14), px(10), px(10), px(10))
            isClickable = true
            isFocusable = true
            background = boundedRipple(activity)
        }
        val titleColumn = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        val titleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(text(activity, entry.label, 16f, color(R.color.ws_text_primary), bold = true))
        if (isLatest) {
            titleRow.addView(
                TextView(activity).apply {
                    text = activity.getString(R.string.settings_changelog_latest)
                    setTextColor(color(R.color.ws_on_primary))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTypeface(typeface, Typeface.BOLD)
                    includeFontPadding = false
                    gravity = Gravity.CENTER
                    background = rounded(color(R.color.ws_accent), px(99))
                    setPadding(px(8), px(3), px(8), px(3))
                },
                LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = px(6) }
            )
        }
        titleColumn.addView(titleRow)
        formatDate(activity, entry.date)?.let { date ->
            titleColumn.addView(
                text(activity, date, 12f, color(R.color.ws_text_secondary)),
                LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = px(2) }
            )
        }
        header.addView(titleColumn, LinearLayout.LayoutParams(0, WRAP, 1f))
        header.addView(chevron, LinearLayout.LayoutParams(px(24), px(24)).apply { marginStart = px(4) })

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(14), 0, px(14), px(14))
            visibility = if (expanded) View.VISIBLE else View.GONE
        }
        entry.sections.forEach { section ->
            body.addView(sectionChip(activity, section, ::px))
            section.lines.forEach { line -> body.addView(lineRow(activity, line, section.category, ::px)) }
        }

        var open = expanded
        fun renderState() {
            body.visibility = if (open) View.VISIBLE else View.GONE
            chevron.animate().rotation(if (open) 180f else 0f).setDuration(160).start()
            header.contentDescription = activity.getString(
                if (open) R.string.settings_changelog_collapse_cd else R.string.settings_changelog_expand_cd,
                entry.label
            )
        }
        renderState()
        header.setOnClickListener {
            open = !open
            renderState()
        }

        card.addView(header)
        card.addView(body)
        return card
    }

    private fun sectionChip(
        activity: AppCompatActivity,
        section: ChangelogText.Section,
        px: (Int) -> Int,
    ): TextView {
        val (bg, fg) = categoryColors(activity, section.category)
        return TextView(activity).apply {
            text = section.category.label
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(typeface, Typeface.BOLD)
            includeFontPadding = false
            gravity = Gravity.CENTER
            background = rounded(bg, px(7))
            setPadding(px(9), px(4), px(9), px(4))
            contentDescription = activity.getString(
                R.string.settings_changelog_section_cd,
                section.category.label,
                section.lines.count { it.depth == 0 }
            )
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = px(10)
                bottomMargin = px(4)
            }
        }
    }

    private fun lineRow(
        activity: AppCompatActivity,
        line: ChangelogText.Line,
        category: ChangelogText.Category,
        px: (Int) -> Int,
    ): View {
        val (_, fg) = categoryColors(activity, category)
        val nested = line.depth > 0
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(if (nested) px(14) else 0, px(4), 0, px(4))
        }
        row.addView(
            TextView(activity).apply {
                text = if (nested) "–" else "•"
                setTextColor(if (nested) ContextCompat.getColor(activity, R.color.ws_text_muted) else fg)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                includeFontPadding = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(px(14), WRAP)
        )
        row.addView(
            TextView(activity).apply {
                text = line.text
                setTextColor(
                    ContextCompat.getColor(
                        activity,
                        if (nested) R.color.ws_text_secondary else R.color.ws_text_primary
                    )
                )
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (nested) 12.5f else 13.5f)
                setLineSpacing(0f, 1.32f)
                gravity = Gravity.START
            },
            LinearLayout.LayoutParams(0, WRAP, 1f)
        )
        return row
    }

    private fun latestBadge(activity: AppCompatActivity, label: String, px: (Int) -> Int): TextView =
        TextView(activity).apply {
            text = activity.getString(R.string.settings_changelog_latest_format, label)
            setTextColor(ContextCompat.getColor(activity, R.color.ws_accent))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            includeFontPadding = false
            gravity = Gravity.CENTER
            background = rounded(ContextCompat.getColor(activity, R.color.ws_accent_soft), px(99))
            setPadding(px(10), px(5), px(10), px(5))
        }

    private fun text(
        context: Context,
        value: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean = false,
    ): TextView = TextView(context).apply {
        text = value
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.START
    }

    private fun rounded(fill: Int, radiusPx: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(fill)
        }

    private fun categoryColors(activity: Context, category: ChangelogText.Category): Pair<Int, Int> {
        fun c(id: Int) = ContextCompat.getColor(activity, id)
        return when (category) {
            ChangelogText.Category.ADDED -> c(R.color.ws_teal_soft) to c(R.color.ws_teal)
            ChangelogText.Category.FIXED -> c(R.color.ws_accent_soft) to c(R.color.ws_accent)
            ChangelogText.Category.CHANGED -> c(R.color.ws_cat_video_bg) to c(R.color.ws_cat_video_fg)
            ChangelogText.Category.SECURITY -> c(R.color.ws_danger_soft) to c(R.color.ws_danger)
            ChangelogText.Category.REMOVED -> c(R.color.ws_cat_doc_bg) to c(R.color.ws_cat_doc_fg)
            ChangelogText.Category.DEPRECATED -> c(R.color.ws_cat_recent_bg) to c(R.color.ws_cat_recent_fg)
            ChangelogText.Category.OTHER -> c(R.color.ws_stroke) to c(R.color.ws_text_secondary)
        }
    }

    /** "2027-01-01" as "2027년 1월 1일"; anything else is shown unchanged. */
    private fun formatDate(activity: Context, raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val parser = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            val date = parser.parse(raw.trim()) ?: return raw
            val cal = java.util.Calendar.getInstance().apply { time = date }
            activity.getString(
                R.string.settings_changelog_date_format,
                cal.get(java.util.Calendar.YEAR),
                cal.get(java.util.Calendar.MONTH) + 1,
                cal.get(java.util.Calendar.DAY_OF_MONTH)
            )
        }.getOrDefault(raw)
    }

    private fun boundedRipple(context: Context): Drawable? {
        val value = TypedValue()
        if (!context.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)) return null
        return ContextCompat.getDrawable(context, value.resourceId)
    }
}
