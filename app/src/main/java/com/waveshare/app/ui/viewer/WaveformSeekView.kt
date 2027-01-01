package com.waveshare.app.ui.viewer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.MotionEvent
import android.view.View
import kotlin.math.max

/**
 * Gradient waveform scrub bar for the music player (pure Android Canvas, API 22 safe).
 *
 * Rounded vertical bars: the played part runs cyan → blue, the unplayed part stays in muted
 * violet / rose / amber. A glowing white pill is the scrub thumb. Touch taps and drags call
 * [ScrubListener.onScrub]; `done = true` on finger up so the activity can seek once.
 */
internal class WaveformSeekView(context: Context) : View(context) {

    interface ScrubListener {
        fun onScrub(fraction: Float, done: Boolean)
    }

    var listener: ScrubListener? = null

    private var amplitudes: FloatArray =
        AudioPlayerLogic.buildWaveform(AudioPlayerLogic.waveformSeed("waveshare"))

    /** Playback progress 0..1 pushed by the activity ticker. */
    private var progress = 0f

    /** Non-null while the finger is dragging; shown instead of [progress]. */
    private var scrubFraction: Float? = null

    private val density = resources.displayMetrics.density

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private val barRect = RectF()
    private val thumbRect = RectF()

    private val playedColors = intArrayOf(
        0xFF4BE0FF.toInt(), // cyan
        0xFF3FA4FF.toInt(), // azure
        0xFF4E7DFF.toInt()  // blue
    )
    private val unplayedColors = intArrayOf(
        0xFF5E4B9E.toInt(), // violet
        0xFF7C4A8C.toInt(), // purple-rose
        0xFF8E4A66.toInt(), // rose
        0xFF8A6636.toInt()  // amber
    )

    private var playedShader: Shader? = null
    private var unplayedShader: Shader? = null
    private var shaderLeft = Float.NaN
    private var shaderRight = Float.NaN

    /** Bars pushed for the current track. Empty input falls back to a neutral shape. */
    fun setAmplitudes(values: FloatArray) {
        amplitudes = if (values.isEmpty()) {
            AudioPlayerLogic.buildWaveform(AudioPlayerLogic.waveformSeed("waveshare"))
        } else {
            values
        }
        invalidate()
    }

    fun setProgress(fraction: Float) {
        if (scrubFraction != null) return
        val v = if (fraction.isNaN()) 0f else fraction.coerceIn(0f, 1f)
        if (v != progress) {
            progress = v
            invalidate()
        }
    }

    private fun d(v: Float): Float = v * density

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val left = paddingLeft.toFloat()
        val right = w - paddingRight.toFloat()
        val avail = right - left
        if (avail <= 0f) return

        ensureShaders(left, right)

        val n = amplitudes.size
        if (n <= 0) return
        val slot = avail / n
        val barW = max(d(2.4f), slot * 0.60f)
        val maxBarH = max(d(10f), h - d(14f))
        val minBarH = barW
        val centerY = h / 2f
        val frac = (scrubFraction ?: progress).coerceIn(0f, 1f)
        val splitX = left + avail * frac
        val radius = barW / 2f

        for (i in 0 until n) {
            val cx = left + slot * (i + 0.5f)
            val amp = amplitudes[i].coerceIn(0f, 1f)
            val barH = minBarH + (maxBarH - minBarH) * amp
            barRect.set(cx - barW / 2f, centerY - barH / 2f, cx + barW / 2f, centerY + barH / 2f)
            barPaint.shader = if (cx <= splitX) playedShader else unplayedShader
            canvas.drawRoundRect(barRect, radius, radius, barPaint)
        }

        // Scrub thumb: soft white glow layers plus the bright core pill.
        val tx = left + avail * frac
        val thumbW = max(d(3.6f), barW * 0.42f)
        val thumbH = maxBarH * 1.12f
        drawThumbLayer(canvas, tx, centerY, thumbW + d(6f), thumbH + d(6f), 0x1FFFFFFF)
        drawThumbLayer(canvas, tx, centerY, thumbW + d(2.5f), thumbH + d(2.5f), 0x40FFFFFF)
        thumbRect.set(
            tx - thumbW / 2f,
            centerY - thumbH / 2f,
            tx + thumbW / 2f,
            centerY + thumbH / 2f
        )
        canvas.drawRoundRect(thumbRect, thumbW / 2f, thumbW / 2f, thumbPaint)
    }

    private fun drawThumbLayer(canvas: Canvas, cx: Float, cy: Float, w: Float, h: Float, color: Int) {
        glowPaint.color = color
        thumbRect.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
        canvas.drawRoundRect(thumbRect, w / 2f, w / 2f, glowPaint)
    }

    private fun ensureShaders(left: Float, right: Float) {
        if (playedShader != null && shaderLeft == left && shaderRight == right) return
        shaderLeft = left
        shaderRight = right
        playedShader = LinearGradient(
            left, 0f, right, 0f,
            playedColors, floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
        unplayedShader = LinearGradient(
            left, 0f, right, 0f,
            unplayedColors, floatArrayOf(0f, 0.38f, 0.72f, 1f), Shader.TileMode.CLAMP
        )
        // Slightly translucent unplayed region so the played gradient stands out.
        barPaint.alpha = 255
    }

    private fun scrubTo(x: Float, done: Boolean): Float {
        val left = paddingLeft.toFloat()
        val avail = (width - paddingLeft - paddingRight).toFloat()
        val f = AudioPlayerLogic.fractionForX(x, left, avail)
        if (done) {
            scrubFraction = null
        } else {
            scrubFraction = f
        }
        invalidate()
        return f
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val avail = (width - paddingLeft - paddingRight).toFloat()
        if (avail <= 0f) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isPressed = true
                val f = scrubTo(event.x, done = false)
                listener?.onScrub(f, false)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (scrubFraction != null) {
                    val f = scrubTo(event.x, done = false)
                    listener?.onScrub(f, false)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                isPressed = false
                val f = scrubTo(event.x, done = true)
                performClick()
                listener?.onScrub(f, true)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                isPressed = false
                val f = scrubFraction ?: progress
                scrubTo(0f, done = true)
                scrubFraction = null
                listener?.onScrub(f, true)
                invalidate()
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
