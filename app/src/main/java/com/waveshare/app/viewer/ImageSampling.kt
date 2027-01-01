package com.waveshare.app.viewer

/**
 * Pure bitmap sizing rules for the image viewer (no Android types).
 */
object ImageSampling {

    /**
     * Smallest power-of-two sample size whose decoded side stays at or above [maxDim].
     * Matches BitmapFactory.Options.inSampleSize semantics (values are rounded down to a power of 2).
     */
    fun sampleSizeFor(width: Int, height: Int, maxDim: Int): Int {
        if (width <= 0 || height <= 0 || maxDim <= 0) return 1
        var sample = 1
        while (width / (sample * 2) >= maxDim || height / (sample * 2) >= maxDim) sample *= 2
        return sample
    }

    /**
     * Exact size after shrinking [width]x[height] so the longest side is [maxDim],
     * preserving aspect ratio and never upscaling. Used for the resize edits, where
     * power-of-two sampling alone would land well above or below the requested size.
     */
    fun scaledSize(width: Int, height: Int, maxDim: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0 || maxDim <= 0) return width to height
        val longest = maxOf(width, height)
        if (longest <= maxDim) return width to height
        val scale = maxDim.toDouble() / longest
        val w = (width * scale).toInt().coerceAtLeast(1)
        val h = (height * scale).toInt().coerceAtLeast(1)
        return w to h
    }

    /**
     * Picks a power-of-two sample size that keeps the decoded bitmap within [budgetBytes]
     * (ARGB_8888 = 4 bytes per pixel by default) while respecting [maxDim].
     */
    fun chooseSample(
        width: Int,
        height: Int,
        maxDim: Int,
        budgetBytes: Long,
        bytesPerPixel: Int = 4
    ): Int {
        if (width <= 0 || height <= 0) return 1
        var sample = sampleSizeFor(width, height, maxDim)
        while (sample < 128) {
            val w = (width + sample - 1) / sample
            val h = (height + sample - 1) / sample
            if (w.toLong() * h.toLong() * bytesPerPixel <= budgetBytes) break
            sample *= 2
        }
        return sample
    }
}
