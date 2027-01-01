package com.waveshare.app.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageSamplingTest {

    @Test
    fun sampleSizeGrowsUntilSideFitsMaxDim() {
        assertEquals(1, ImageSampling.sampleSizeFor(800, 600, 1024))
        assertEquals(2, ImageSampling.sampleSizeFor(4000, 3000, 1024))
        assertEquals(4, ImageSampling.sampleSizeFor(4000, 3000, 512))
        assertEquals(8, ImageSampling.sampleSizeFor(4000, 3000, 400))
    }

    @Test
    fun sampleSizeHandlesInvalidDimensions() {
        assertEquals(1, ImageSampling.sampleSizeFor(0, 0, 1024))
        assertEquals(1, ImageSampling.sampleSizeFor(100, 100, 0))
    }

    @Test
    fun chooseSampleKeepsBitmapInsideBudget() {
        val sample = ImageSampling.chooseSample(6000, 4000, 4096, 12L * 1024 * 1024)
        val w = (6000 + sample - 1) / sample
        val h = (4000 + sample - 1) / sample
        assertTrue("decoded ${w}x$h is over budget", w.toLong() * h * 4 <= 12L * 1024 * 1024)
        assertEquals(4, sample)
    }

    @Test
    fun chooseSampleRespectsMaxDimWhenBudgetIsGenerous() {
        assertEquals(2, ImageSampling.chooseSample(4000, 3000, 1024, 100L * 1024 * 1024))
    }

    @Test
    fun chooseSampleNeverGoesBelowOne() {
        assertEquals(1, ImageSampling.chooseSample(10, 10, 1024, 1024L))
    }
}
