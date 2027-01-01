package com.waveshare.app

import com.waveshare.app.update.UpdateProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateProgressTest {

    // ---- percentOf: determinate download progress ----

    @Test
    fun zeroReadIsZeroPercent() {
        assertEquals(0, UpdateProgress.percentOf(read = 0L, total = 2_735_141L))
    }

    @Test
    fun ordinaryProgressTruncatesDown() {
        // 42.0 % of 1,000,000 bytes: every byte in up to 419,999 is still 41 %.
        assertEquals(42, UpdateProgress.percentOf(read = 420_000L, total = 1_000_000L))
        assertEquals(41, UpdateProgress.percentOf(read = 419_999L, total = 1_000_000L))
        // one third never rounds up to 34
        assertEquals(33, UpdateProgress.percentOf(read = 1L, total = 3L))
    }

    @Test
    fun firstByteIsNotYetOnePercentOfABigFile() {
        assertEquals(0, UpdateProgress.percentOf(read = 1L, total = 1_000L))
        assertEquals(1, UpdateProgress.percentOf(read = 10L, total = 1_000L))
    }

    @Test
    fun lastByteBeforeTheEndStaysBelow100() {
        assertEquals(99, UpdateProgress.percentOf(read = 999L, total = 1_000L))
        assertEquals(99, UpdateProgress.percentOf(read = 2_735_140L, total = 2_735_141L))
    }

    @Test
    fun exactEndIs100Percent() {
        assertEquals(100, UpdateProgress.percentOf(read = 2_735_141L, total = 2_735_141L))
        assertEquals(100, UpdateProgress.percentOf(read = 1L, total = 1L))
    }

    @Test
    fun readPastTotalClampsTo100() {
        assertEquals(100, UpdateProgress.percentOf(read = 3_000_000L, total = 2_735_141L))
        assertEquals(100, UpdateProgress.percentOf(read = Long.MAX_VALUE, total = 2_735_141L))
    }

    @Test
    fun negativeReadClampsTo0() {
        assertEquals(0, UpdateProgress.percentOf(read = -1L, total = 1_000L))
        assertEquals(0, UpdateProgress.percentOf(read = Long.MIN_VALUE, total = 1_000L))
    }

    @Test
    fun unknownOrEmptyTotalIsIndeterminate() {
        // total <= 0: nothing to fill against -> null, the bar spins indeterminate.
        assertNull(UpdateProgress.percentOf(read = 0L, total = 0L))
        assertNull(UpdateProgress.percentOf(read = 500L, total = 0L))
        assertNull(UpdateProgress.percentOf(read = 500L, total = -1L))
        assertNull(UpdateProgress.percentOf(read = 0L, total = Long.MIN_VALUE))
    }

    @Test
    fun hugeTotalDoesNotOverflow() {
        // read * 100 would overflow Long here; the result must still be a sane percent.
        val total = Long.MAX_VALUE
        assertEquals(50, UpdateProgress.percentOf(read = total / 2L, total = total))
        assertEquals(100, UpdateProgress.percentOf(read = total - 1L, total = total))
        assertEquals(0, UpdateProgress.percentOf(read = 1L, total = total))
    }

    @Test
    fun neverReturnsOutside0To100() {
        val totals = longArrayOf(1L, 2L, 3L, 999L, 1_000L, 2_735_141L, 6_228_502L, Long.MAX_VALUE)
        val reads = longArrayOf(Long.MIN_VALUE, -5L, 0L, 1L, 17L, 999L, 1_000L, 2_735_141L, Long.MAX_VALUE)
        for (total in totals) {
            for (read in reads) {
                val p = UpdateProgress.percentOf(read, total)!!
                assert(p in 0..100) { "read=$read total=$total -> $p" }
            }
        }
    }

    // ---- label: the number beside the bar ----

    @Test
    fun labelShowsPercentOrNothing() {
        assertEquals("0%", UpdateProgress.label(0))
        assertEquals("42%", UpdateProgress.label(42))
        assertEquals("100%", UpdateProgress.label(100))
        assertEquals("", UpdateProgress.label(null))
    }

    @Test
    fun labelClampsOutOfRangeValues() {
        assertEquals("0%", UpdateProgress.label(-3))
        assertEquals("100%", UpdateProgress.label(140))
    }
}
