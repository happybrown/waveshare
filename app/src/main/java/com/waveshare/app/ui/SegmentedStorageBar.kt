package com.waveshare.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.waveshare.app.R

/**
 * Rounded horizontal track that renders a multi-color segmented breakdown
 * (Image / Video / Audio / Document / Other) with thin gaps between slices.
 * Falls back to a single Ocean-Blue used-space fill while counts are unknown.
 */
class SegmentedStorageBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    data class Segment(val color: Int, val fraction: Float)

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.ws_subtle)
    }
    private var segments: List<Segment> = emptyList()
    private var fallbackFraction: Float = 0f
    private var fallbackColor: Int = ContextCompat.getColor(context, R.color.ws_accent)

    fun setSegments(value: List<Segment>) {
        segments = value
        invalidate()
    }

    fun setFallback(fraction: Float, color: Int) {
        fallbackFraction = fraction.coerceIn(0f, 1f)
        fallbackColor = color
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val radius = h / 2f
        canvas.drawRoundRect(0f, 0f, w, h, radius, radius, trackPaint)
        if (segments.isNotEmpty()) {
            val gap = 2f * density
            val usable = (w - gap * (segments.size - 1)).coerceAtLeast(1f)
            var x = 0f
            segments.forEachIndexed { index, segment ->
                val segWidth = if (index == segments.lastIndex) {
                    (w - x).coerceAtLeast(0f)
                } else {
                    usable * segment.fraction
                }
                val right = (x + segWidth).coerceAtMost(w)
                val slice = right - x
                if (slice > 0.5f) {
                    paint.color = segment.color
                    val r = radius.coerceAtMost(slice / 2f)
                    canvas.drawRoundRect(x, 0f, right, h, r, r, paint)
                }
                x = right + gap
            }
        } else if (fallbackFraction > 0f) {
            paint.color = fallbackColor
            val minWidth = h.coerceAtMost(w)
            val right = (w * fallbackFraction).coerceAtLeast(minWidth).coerceAtMost(w)
            canvas.drawRoundRect(0f, 0f, right, h, radius, radius, paint)
        }
    }
}
