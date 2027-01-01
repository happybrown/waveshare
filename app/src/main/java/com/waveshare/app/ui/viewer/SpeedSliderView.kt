package com.waveshare.app.ui.viewer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.max

/**
 * Compact horizontal slider inside the `1× —●—` speed capsule. Drag reports a 0..1 fraction
 * through [Listener]; [MusicPlayerUi] maps it to 0.75×..2.0× with [AudioPlayerLogic].
 */
internal class SpeedSliderView(context: Context) : View(context) {

    interface Listener {
        fun onSpeedChanging(fraction: Float)
        fun onSpeedChanged(fraction: Float)
    }

    var listener: Listener? = null

    var fraction: Float = AudioPlayerLogic.sliderForSpeed(1.0f)
        private set

    private val density = resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = 0xFF3A3F50.toInt()
        strokeWidth = d(2.4f)
    }
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = 0xFF8C79E8.toInt()
        strokeWidth = d(2.4f)
    }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFD3D6E0.toInt()
    }

    private fun d(v: Float): Float = v * density

    fun setFraction(value: Float) {
        val v = if (value.isNaN()) 0f else value.coerceIn(0f, 1f)
        if (v != fraction) {
            fraction = v
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val pad = d(5f)
        val left = pad
        val right = max(left + 1f, w - pad)
        val cy = h / 2f
        canvas.drawLine(left, cy, right, cy, trackPaint)
        val knobX = left + (right - left) * fraction
        canvas.drawLine(left, cy, knobX, cy, activePaint)
        canvas.drawCircle(knobX, cy, d(4.6f), knobPaint)
    }

    private fun fractionAt(x: Float): Float {
        val pad = d(5f)
        val left = pad
        val right = max(left + 1f, width - pad)
        return AudioPlayerLogic.fractionForX(x, left, right - left)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (width <= 0) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isPressed = true
                fraction = fractionAt(event.x)
                invalidate()
                listener?.onSpeedChanging(fraction)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                fraction = fractionAt(event.x)
                invalidate()
                listener?.onSpeedChanging(fraction)
                return true
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                isPressed = false
                fraction = fractionAt(event.x)
                invalidate()
                performClick()
                listener?.onSpeedChanged(fraction)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                isPressed = false
                listener?.onSpeedChanged(fraction)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
