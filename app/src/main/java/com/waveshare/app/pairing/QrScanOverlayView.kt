package com.waveshare.app.pairing

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.waveshare.app.R

/**
 * Viewfinder drawn over the camera preview: dims everything outside a centred rounded square
 * (with a real transparent hole, so the preview shows through) and marks its four corners in
 * the Ocean accent color.
 */
class QrScanOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val windowFraction = 0.68f
    private val cornerLength = 26f * density
    private val windowRadius = 22f * density

    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        alpha = 190
    }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.ws_qr_corner)
        style = Paint.Style.STROKE
        strokeWidth = 4f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val window = RectF()
    private val dimPath = Path()
    private val framePath = Path()
    private val cornerPath = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val side = minOf(w, h) * windowFraction
        val left = (w - side) / 2f
        val top = (h - side) / 2f
        window.set(left, top, left + side, top + side)

        // Dim everything except the rounded scan window (even-odd hole).
        dimPath.reset()
        dimPath.fillType = Path.FillType.EVEN_ODD
        dimPath.addRect(0f, 0f, w, h, Path.Direction.CW)
        dimPath.addRoundRect(window, windowRadius, windowRadius, Path.Direction.CW)
        canvas.drawPath(dimPath, dimPaint)

        framePath.reset()
        framePath.addRoundRect(window, windowRadius, windowRadius, Path.Direction.CW)
        canvas.drawPath(framePath, framePaint)

        val inset = 2f * density
        cornerPath.reset()
        addCorner(window.left + inset, window.top + inset, 1f, 1f)
        addCorner(window.right - inset, window.top + inset, -1f, 1f)
        addCorner(window.left + inset, window.bottom - inset, 1f, -1f)
        addCorner(window.right - inset, window.bottom - inset, -1f, -1f)
        canvas.drawPath(cornerPath, cornerPaint)
    }

    private fun addCorner(x: Float, y: Float, dx: Float, dy: Float) {
        cornerPath.moveTo(x + dx * cornerLength, y)
        cornerPath.lineTo(x, y)
        cornerPath.lineTo(x, y + dy * cornerLength)
    }
}
