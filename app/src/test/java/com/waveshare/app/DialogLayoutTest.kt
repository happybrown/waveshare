package com.waveshare.app

import com.waveshare.app.ui.DialogLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DialogLayoutTest {

    // ---- sheetWidthPx: centered sheet width before show() ----

    @Test
    fun phoneWidthUsesScreenMinusBothSideMargins() {
        // 411dp-wide phone (1080px at 2.625): margins are 32dp = 84px, the 560dp cap is 1470px.
        assertEquals(1080 - 84, DialogLayout.sheetWidthPx(screenWidthPx = 1080, density = 2.625f, maxWidthDp = 560))
    }

    @Test
    fun wideScreenIsCappedAtMaxWidthDp() {
        // Tablet at 2.0 density: 2496px available, but the sheet stops at 560dp = 1120px.
        assertEquals(1120, DialogLayout.sheetWidthPx(screenWidthPx = 2560, density = 2.0f, maxWidthDp = 560))
    }

    @Test
    fun qrSheetCapIs420Dp() {
        // 360dp-wide phone at 3.0: 984px available, under the 420dp = 1260px cap.
        assertEquals(1080 - 96, DialogLayout.sheetWidthPx(screenWidthPx = 1080, density = 3.0f, maxWidthDp = 420))
        // Tablet at 2.0: 1536px available, capped at 420dp = 840px.
        assertEquals(840, DialogLayout.sheetWidthPx(screenWidthPx = 1600, density = 2.0f, maxWidthDp = 420))
    }

    @Test
    fun widthNeverExceedsEitherLimit() {
        val screens = listOf(480, 720, 1080, 1440, 1600, 2560)
        val densities = listOf(1.0f, 1.5f, 2.0f, 2.625f, 2.75f, 3.0f, 3.5f)
        for (screen in screens) for (density in densities) for (maxDp in listOf(420, 560)) {
            val width = DialogLayout.sheetWidthPx(screen, density, maxDp)
            assertTrue("width $width > max", width <= (maxDp * density).toInt())
            assertTrue("width $width leaves no margins", width <= screen - (32 * density).toInt())
        }
    }

    @Test
    fun fractionalDensityRoundsTruncatedLikePadding() {
        // (32 * 2.75f).toInt() == 88, (560 * 2.75f).toInt() == 1540.
        assertEquals(1080 - 88, DialogLayout.sheetWidthPx(screenWidthPx = 1080, density = 2.75f, maxWidthDp = 560))
    }

    @Test
    fun screenTooNarrowStillGetsPositiveWidth() {
        // A window width of 0 would mean MATCH_PARENT, so the result never drops below 1px.
        val width = DialogLayout.sheetWidthPx(screenWidthPx = 20, density = 3.0f, maxWidthDp = 560)
        assertEquals(1, width)
    }

    @Test
    fun defaultSideMarginIs16DpEachSide() {
        assertEquals(
            DialogLayout.sheetWidthPx(screenWidthPx = 1080, density = 2.625f, maxWidthDp = 560),
            DialogLayout.sheetWidthPx(1080, 2.625f, 560, sideMarginDp = 16),
        )
        assertEquals(16, DialogLayout.SIDE_MARGIN_DP)
    }

    // ---- bottomPaddingPx: root padding + navigation-bar inset ----

    @Test
    fun bottomPaddingAddsSystemBarInsetToRootPadding() {
        assertEquals(72, DialogLayout.bottomPaddingPx(baseBottomPaddingPx = 24, systemBarsBottomPx = 48))
        assertEquals(48, DialogLayout.bottomPaddingPx(baseBottomPaddingPx = 0, systemBarsBottomPx = 48))
    }

    @Test
    fun zeroInsetKeepsBasePadding() {
        // Gesture navigation or a window that does not overlap the bar: padding is the root's own.
        assertEquals(24, DialogLayout.bottomPaddingPx(baseBottomPaddingPx = 24, systemBarsBottomPx = 0))
    }

    @Test
    fun negativeInsetIsIgnored() {
        assertEquals(24, DialogLayout.bottomPaddingPx(baseBottomPaddingPx = 24, systemBarsBottomPx = -30))
    }
}
