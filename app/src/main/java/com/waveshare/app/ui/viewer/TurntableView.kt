package com.waveshare.app.ui.viewer

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.min

/**
 * Hero turntable + vinyl LP drawn with plain Android Canvas (no images, no extra libraries,
 * API 22 safe). While playing the LP spins smoothly and the tonearm swings onto the record;
 * pausing stops the disc and animates the arm back to its parked (vertical) position.
 *
 * All animators are owned by this view and cancelled in [stopAnimations] (called from the
 * activity's onPause/onDestroy) and on detach, so nothing leaks while audio keeps playing in
 * the background via PlaybackService.
 */
internal class TurntableView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val maxWidthPx = d(420f).toInt()

    private var playing = false
    private var lpAngle = 0f
    private var armAngle = ARM_PARK_DEG
    private var armTarget = ARM_PARK_DEG
    private var armAnimator: ValueAnimator? = null
    private var spinning = false
    private var lastFrameMs = 0L
    /** True while the view is attached to a window. */
    private var attached = false
    /** True between the activity's onResume and onPause ([stopAnimations]/[resumeAnimations]). */
    private var active = true

    private var albumArt: Bitmap? = null
    private var artShader: BitmapShader? = null
    private var artShaderBitmap: Bitmap? = null
    private var artShaderLabelR = 0f
    private var artShaderCx = 0f
    private var artShaderCy = 0f

    // ---- cached geometry (rebuilt on size change) ----
    private var geometryWidth = 0f
    private var geometryHeight = 0f
    private var cardW = 0f
    private var cardH = 0f
    private var cardRadius = 0f
    private var lpCx = 0f
    private var lpCy = 0f
    private var lpR = 0f
    private var labelR = 0f
    private var pivotX = 0f
    private var pivotY = 0f
    private var armLen = 0f
    private val cardRect = RectF()
    private val shadowRect = RectF()
    private val noteHeadRect = RectF()
    private val stemRect = RectF()
    private val cartRect = RectF()
    private val noteFlagPath = Path()

    // ---- paints ----
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val discardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val hingePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF2A2C33.toInt()
    }
    private val lpShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val groovePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        isFilterBitmap = true
    }
    private val labelRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x52000000
    }
    private val scratchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val spindlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF0A0A0D.toInt()
    }
    private val spindleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x66FFFFFF
    }
    private val notePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xEBFFFFFF.toInt()
    }
    private val armPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val armShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = 0x33000000
    }
    private val armHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = 0x40FFFFFF
    }
    private val cartPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stripePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val tipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pivotOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pivotInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pivotCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val stripeColors = intArrayOf(0xFFFF5A63.toInt(), 0xFFFFD24D.toInt(), 0xFF4ED97B.toInt(), 0xFF4D8BFF.toInt())

    private val spinRunnable = object : Runnable {
        override fun run() {
            if (!spinning || !playing) return
            val now = System.nanoTime() / 1_000_000L
            val dt = if (lastFrameMs == 0L) 0L else (now - lastFrameMs).coerceIn(0L, 64L)
            lastFrameMs = now
            lpAngle = (lpAngle + dt * DEG_PER_MS) % 360f
            invalidate()
            postOnAnimation(this)
        }
    }

    private fun d(v: Float): Float = v * density

    // ---- public API ----

    fun setPlaying(value: Boolean) {
        if (playing == value) return
        playing = value
        armTarget = if (value) ARM_PLAY_DEG else ARM_PARK_DEG
        if (isLive()) {
            animateArmTo(armTarget)
            if (value) startSpinIfVisible() else stopSpin()
        } else {
            // In the background: settle the arm without animating and never spin.
            armAnimator?.cancel()
            armAnimator = null
            armAngle = armTarget
            stopSpin()
        }
        invalidate()
    }

    fun setAlbumArt(bitmap: Bitmap?) {
        if (albumArt === bitmap) return
        albumArt = bitmap
        artShader = null
        artShaderBitmap = null
        invalidate()
    }

    /** Cancels the spin loop and the tonearm animation (activity onPause/onStop/onDestroy). */
    fun stopAnimations() {
        active = false
        stopSpin()
        armAnimator?.cancel()
        armAnimator = null
    }

    /** Re-enables animations and snaps the arm / spin loop back to the current play state. */
    fun resumeAnimations() {
        active = true
        if (!isLive()) return
        armTarget = if (playing) ARM_PLAY_DEG else ARM_PARK_DEG
        animateArmTo(armTarget)
        if (playing) startSpinIfVisible() else stopSpin()
        invalidate()
    }

    private fun isLive(): Boolean = attached && active

    // ---- lifecycle ----

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        if (active) {
            armTarget = if (playing) ARM_PLAY_DEG else ARM_PARK_DEG
            animateArmTo(armTarget)
            if (playing) startSpinIfVisible()
        }
    }

    override fun onDetachedFromWindow() {
        attached = false
        stopSpin()
        armAnimator?.cancel()
        armAnimator = null
        super.onDetachedFromWindow()
    }

    private fun startSpinIfVisible() {
        if (!playing || spinning || !isLive()) return
        spinning = true
        lastFrameMs = 0L
        postOnAnimation(spinRunnable)
    }

    private fun stopSpin() {
        spinning = false
        removeCallbacks(spinRunnable)
    }

    private fun animateArmTo(target: Float) {
        // The 200ms UI ticker re-applies the same state; never restart a running swing to
        // the same target, or the arm would stutter every tick.
        if (armAnimator?.isRunning == true && armTarget == target) return
        armAnimator?.cancel()
        armAnimator = null
        if (!isLive()) {
            armAngle = target
            return
        }
        if (kotlin.math.abs(armAngle - target) <= 0.01f) {
            armAngle = target
            invalidate()
            return
        }
        val anim = ValueAnimator.ofFloat(armAngle, target)
        anim.duration = ARM_ANIM_MS
        anim.interpolator = DecelerateInterpolator()
        anim.addUpdateListener {
            armAngle = it.animatedValue as Float
            invalidate()
        }
        armAnimator = anim
        anim.start()
    }

    // ---- measure ----

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wMode = MeasureSpec.getMode(widthMeasureSpec)
        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        val wSize = if (wMode == MeasureSpec.UNSPECIFIED) maxWidthPx else MeasureSpec.getSize(widthMeasureSpec)
        val hSize = if (hMode == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE else MeasureSpec.getSize(heightMeasureSpec)
        var w = min(wSize, maxWidthPx)
        var h = (w / ASPECT).toInt()
        if (h > hSize) {
            h = hSize
            w = min(w, (h * ASPECT).toInt())
        }
        setMeasuredDimension(kotlin.math.max(w, 0), kotlin.math.max(h, 0))
    }

    // ---- drawing ----

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (geometryWidth != w || geometryHeight != h) computeGeometry(w, h)

        drawShadow(canvas)
        canvas.drawRoundRect(cardRect, cardRadius, cardRadius, cardPaint)
        drawHinges(canvas)
        drawVinyl(canvas)
        drawTonearm(canvas)
    }

    private fun computeGeometry(w: Float, h: Float) {
        geometryWidth = w
        geometryHeight = h
        val topPad = d(5f)
        val shadowPad = d(10f)
        cardRect.set(d(1.5f), topPad, w - d(1.5f), h - shadowPad)
        cardRadius = d(6f)
        cardW = cardRect.width()
        cardH = cardRect.height()

        lpCx = cardRect.left + cardW * 0.37f
        lpCy = cardRect.centerY() + cardH * 0.012f
        lpR = cardW * 0.30f
        labelR = lpR * 0.335f

        pivotX = cardRect.left + cardW * 0.818f
        pivotY = cardRect.top + cardH * 0.235f
        armLen = cardH * 0.66f

        cardPaint.shader = LinearGradient(
            0f, cardRect.top, 0f, cardRect.bottom,
            0xFFFAFBFC.toInt(), 0xFFE6E8ED.toInt(), Shader.TileMode.CLAMP
        )
        discPaint.shader = RadialGradient(
            lpCx, lpCy, lpR,
            intArrayOf(0xFF2E3037.toInt(), 0xFF191A1F.toInt(), 0xFF0A0A0D.toInt()),
            floatArrayOf(0f, 0.70f, 1f), Shader.TileMode.CLAMP
        )
        lpShadowPaint.shader = RadialGradient(
            lpCx, lpCy + d(3f), lpR * 1.12f,
            intArrayOf(0x66000000, 0x3D000000, 0x00000000),
            floatArrayOf(0.78f, 0.90f, 1f), Shader.TileMode.CLAMP
        )
        sheenPaint.shader = LinearGradient(
            lpCx - lpR, lpCy - lpR, lpCx + lpR, lpCy + lpR,
            intArrayOf(0x00FFFFFF, 0x26FFFFFF, 0x00FFFFFF),
            floatArrayOf(0.15f, 0.34f, 0.56f), Shader.TileMode.CLAMP
        )
        labelPaint.shader = LinearGradient(
            lpCx - labelR, lpCy - labelR, lpCx + labelR, lpCy + labelR,
            intArrayOf(0xFF4E8CFF.toInt(), 0xFF9B5CFF.toInt(), 0xFFD96BFF.toInt()),
            null, Shader.TileMode.CLAMP
        )

        // Default label glyph (an eighth note), sized from the label radius.
        val s = labelR * 0.52f
        noteHeadRect.set(-s * 0.62f, s * 0.28f, s * 0.18f, s * 0.88f)
        stemRect.set(s * 0.05f, -s * 0.95f, s * 0.21f, s * 0.60f)
        noteFlagPath.reset()
        noteFlagPath.moveTo(s * 0.21f, -s * 0.95f)
        noteFlagPath.quadTo(s * 0.95f, -s * 0.78f, s * 0.72f, -s * 0.22f)
        noteFlagPath.quadTo(s * 0.62f, -s * 0.58f, s * 0.21f, -s * 0.55f)
        noteFlagPath.close()

        artShader = null
        artShaderBitmap = null
    }

    private fun drawShadow(canvas: Canvas) {
        for (i in 3 downTo 1) {
            val grow = d(1.6f) * i
            shadowPaint.color = when (i) {
                3 -> 0x10000000
                2 -> 0x1C000000
                else -> 0x2A000000
            }
            shadowRect.set(
                cardRect.left - grow,
                cardRect.top + d(2f),
                cardRect.right + grow,
                cardRect.bottom + d(3f) + grow
            )
            canvas.drawRoundRect(shadowRect, cardRadius + grow, cardRadius + grow, shadowPaint)
        }
    }

    private fun drawHinges(canvas: Canvas) {
        if (cardW <= 0f) return
        val hingeW = cardW * 0.105f
        val hingeH = d(5.5f)
        val top = cardRect.top - d(3f)
        val r = d(1.8f)
        val leftCx = cardRect.left + cardW * 0.165f
        val rightCx = cardRect.left + cardW * 0.850f
        canvas.drawRoundRect(leftCx - hingeW / 2f, top, leftCx + hingeW / 2f, top + hingeH, r, r, hingePaint)
        canvas.drawRoundRect(rightCx - hingeW / 2f, top, rightCx + hingeW / 2f, top + hingeH, r, r, hingePaint)
    }

    private fun drawVinyl(canvas: Canvas) {
        // Soft shadow under the record.
        canvas.drawCircle(lpCx, lpCy + d(2.5f), lpR * 1.12f, lpShadowPaint)
        // Black disc with radial shading.
        canvas.drawCircle(lpCx, lpCy, lpR, discPaint)

        // Concentric grooves (rotation invariant, so drawn unrotated every frame).
        var r = lpR * 0.42f
        var i = 0
        while (r < lpR * 0.985f) {
            groovePaint.color = if (i % 3 == 0) 0x22FFFFFF else 0x12FFFFFF
            groovePaint.strokeWidth = if (i % 4 == 0) d(1.1f) else d(0.7f)
            canvas.drawCircle(lpCx, lpCy, r, groovePaint)
            r += lpR * 0.041f
            i++
        }
        groovePaint.color = 0x38FFFFFF
        groovePaint.strokeWidth = d(1.4f)
        canvas.drawCircle(lpCx, lpCy, lpR - d(0.7f), groovePaint)

        // Fixed specular sheen from the upper left.
        canvas.drawCircle(lpCx, lpCy, lpR, sheenPaint)

        // Rotating layer: album label and a faint scratch line near the rim.
        canvas.save()
        canvas.rotate(lpAngle, lpCx, lpCy)
        drawLabel(canvas)
        scratchPaint.color = 0x1FFFFFFF
        scratchPaint.strokeWidth = d(1.2f)
        canvas.drawLine(lpCx, lpCy - lpR * 0.60f, lpCx, lpCy - lpR * 0.90f, scratchPaint)
        canvas.restore()

        // Spindle hole.
        val spindleR = lpR * 0.045f
        canvas.drawCircle(lpCx, lpCy, spindleR, spindlePaint)
        spindleRingPaint.strokeWidth = d(1.2f)
        canvas.drawCircle(lpCx, lpCy, spindleR + d(0.8f), spindleRingPaint)
    }

    private fun drawLabel(canvas: Canvas) {
        val art = albumArt
        if (art != null && !art.isRecycled && art.width > 0 && art.height > 0) {
            ensureArtShader(art)
            artPaint.shader = artShader
            canvas.drawCircle(lpCx, lpCy, labelR, artPaint)
        } else {
            canvas.drawCircle(lpCx, lpCy, labelR, labelPaint)
            canvas.save()
            canvas.translate(lpCx, lpCy)
            canvas.rotate(-16f)
            canvas.drawOval(noteHeadRect, notePaint)
            canvas.drawRoundRect(stemRect, stemRect.width() * 0.4f, stemRect.width() * 0.4f, notePaint)
            canvas.drawPath(noteFlagPath, notePaint)
            canvas.restore()
        }
        labelRimPaint.strokeWidth = d(1.2f)
        canvas.drawCircle(lpCx, lpCy, labelR, labelRimPaint)
    }

    private fun ensureArtShader(art: Bitmap) {
        if (artShader != null && artShaderBitmap === art &&
            artShaderLabelR == labelR && artShaderCx == lpCx && artShaderCy == lpCy
        ) return
        val shader = BitmapShader(art, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val side = min(art.width, art.height).toFloat()
        val scale = (labelR * 2f) / side
        val m = Matrix()
        m.setScale(scale, scale)
        m.postTranslate(lpCx - art.width * scale / 2f, lpCy - art.height * scale / 2f)
        shader.setLocalMatrix(m)
        artShader = shader
        artShaderBitmap = art
        artShaderLabelR = labelR
        artShaderCx = lpCx
        artShaderCy = lpCy
    }

    private fun drawTonearm(canvas: Canvas) {
        if (cardW <= 0f) return
        // Counterweight above the pivot.
        discardPaint.color = 0xFF2A2C33.toInt()
        canvas.drawCircle(pivotX + d(0.5f), pivotY - cardH * 0.085f, cardW * 0.030f, discardPaint)

        canvas.save()
        canvas.rotate(armAngle, pivotX, pivotY)
        val endX = pivotX
        val endY = pivotY + armLen

        // Arm shadow + body + highlight.
        armShadowPaint.strokeWidth = cardW * 0.0165f
        canvas.drawLine(pivotX + d(1.8f), pivotY + d(1.2f), endX + d(1.8f), endY + d(1.2f), armShadowPaint)
        armPaint.color = 0xFF34363E.toInt()
        armPaint.strokeWidth = cardW * 0.0165f
        canvas.drawLine(pivotX, pivotY, endX, endY, armPaint)
        armHighlightPaint.strokeWidth = cardW * 0.0035f
        canvas.drawLine(pivotX - cardW * 0.0042f, pivotY, endX - cardW * 0.0042f, endY, armHighlightPaint)

        // Cartridge with the little rainbow stripes and stylus dot.
        val cw = cardW * 0.046f
        val ch = cardH * 0.112f
        val cartCx = endX
        val cartCy = endY - ch * 0.12f
        cartRect.set(cartCx - cw / 2f, cartCy - ch / 2f, cartCx + cw / 2f, cartCy + ch / 2f)
        cartPaint.color = 0xFF23252B.toInt()
        canvas.drawRoundRect(cartRect, d(3.5f), d(3.5f), cartPaint)

        val stripeW = cw * 0.60f
        val stripeH = d(1.8f)
        var sy = cartCy - ch * 0.30f
        for (c in stripeColors) {
            stripePaint.color = c
            canvas.drawRoundRect(
                cartCx - stripeW / 2f, sy, cartCx + stripeW / 2f, sy + stripeH,
                stripeH / 2f, stripeH / 2f, stripePaint
            )
            sy += stripeH + d(1.7f)
        }
        tipPaint.color = 0xFFF2F2F4.toInt()
        canvas.drawCircle(cartCx, cartCy + ch * 0.32f, d(2.1f), tipPaint)
        canvas.restore()

        // Pivot base drawn over the arm's start.
        pivotOuterPaint.color = 0xFF2B2D34.toInt()
        canvas.drawCircle(pivotX, pivotY, cardW * 0.050f, pivotOuterPaint)
        pivotInnerPaint.color = 0xFF3C3F48.toInt()
        canvas.drawCircle(pivotX, pivotY, cardW * 0.036f, pivotInnerPaint)
        pivotCorePaint.color = 0xFF1B1C21.toInt()
        canvas.drawCircle(pivotX, pivotY, cardW * 0.017f, pivotCorePaint)
    }

    companion object {
        private const val ASPECT = 1.47f
        private const val ARM_PARK_DEG = 0f
        private const val ARM_PLAY_DEG = 15f
        private const val ARM_ANIM_MS = 420L
        private const val DEG_PER_MS = AudioPlayerLogic.LP_DEGREES_PER_SECOND / 1000f
    }
}
