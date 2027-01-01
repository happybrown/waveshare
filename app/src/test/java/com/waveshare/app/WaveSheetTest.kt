package com.waveshare.app

import com.waveshare.app.ui.WaveSheet
import com.waveshare.app.ui.DialogLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveSheetTest {

    // ---- viewer dark palette (darkMode = true) ----

    @Test
    fun viewerDarkPaletteUsesViewerChromeTone() {
        val p = WaveSheet.viewerDarkPalette()
        assertEquals(0xFF1B2028.toInt(), p.surface)
        assertEquals(0xFFF3F6FA.toInt(), p.textPrimary)
        assertEquals(0xFFA9B6C7.toInt(), p.textSecondary)
        assertEquals(0xFF5AA9FF.toInt(), p.accent)
        assertEquals(0xFFFF8A8A.toInt(), p.danger)
        assertEquals(0xFF3D4859.toInt(), p.handle)
        assertEquals(0xFF2A3341.toInt(), p.divider)
    }

    @Test
    fun viewerDangerStandsApartFromNormalInk() {
        val p = WaveSheet.viewerDarkPalette()
        assertNotEquals(p.textPrimary, p.danger)
        assertNotEquals(p.icon, p.danger)
        assertNotEquals(p.accent, p.danger)
        // Every ink reads on the #1B2028 sheet (luminance far from the surface).
        assertNotEquals(p.surface, p.textPrimary)
        assertNotEquals(p.surface, p.icon)
        assertNotEquals(p.surface, p.handle)
        assertNotEquals(p.surface, p.divider)
    }

    // ---- row height estimates ----

    @Test
    fun rowEstimateIsLargerWithSubtitle() {
        assertEquals(112, WaveSheet.estimatedRowHeightPx(hasSubtitle = false, density = 2.0f))
        assertEquals(136, WaveSheet.estimatedRowHeightPx(hasSubtitle = true, density = 2.0f))
    }

    @Test
    fun rowEstimateRoundsHalfUpAtFractionalDensity() {
        // 56 * 2.625 = 147.0 -> 147; 68 * 2.625 = 178.5 -> 179.
        assertEquals(147, WaveSheet.estimatedRowHeightPx(hasSubtitle = false, density = 2.625f))
        assertEquals(179, WaveSheet.estimatedRowHeightPx(hasSubtitle = true, density = 2.625f))
    }

    // ---- listHeightPx: rows capped at the room left on screen ----

    @Test
    fun shortMenuKeepsItsFullHeight() {
        assertEquals(6 * 112, WaveSheet.listHeightPx(itemCount = 6, rowHeightPx = 112, maxHeightPx = 1000))
    }

    @Test
    fun longTextMenuIsCappedSoItScrolls() {
        // 17 actions (text viewer on markdown/html/json) at 2x density: 17 * 112 = 1904 > 1000.
        assertEquals(1000, WaveSheet.listHeightPx(itemCount = 17, rowHeightPx = 112, maxHeightPx = 1000))
    }

    @Test
    fun emptyOrNegativeInputsYieldZero() {
        assertEquals(0, WaveSheet.listHeightPx(itemCount = 0, rowHeightPx = 112, maxHeightPx = 1000))
        assertEquals(0, WaveSheet.listHeightPx(itemCount = -3, rowHeightPx = 112, maxHeightPx = 1000))
        assertEquals(0, WaveSheet.listHeightPx(itemCount = 5, rowHeightPx = -1, maxHeightPx = 1000))
        assertEquals(0, WaveSheet.listHeightPx(itemCount = 5, rowHeightPx = 112, maxHeightPx = -10))
    }

    @Test
    fun hugeMenuDoesNotOverflowInt() {
        assertEquals(1000, WaveSheet.listHeightPx(itemCount = 100_000_000, rowHeightPx = 100_000, maxHeightPx = 1000))
    }

    // ---- maxListHeightPx: room left after system bars and sheet chrome ----

    @Test
    fun maxListHeightSubtractsInsetsAndChrome() {
        assertEquals(
            2000 - 60 - 90 - 400,
            WaveSheet.maxListHeightPx(
                screenHeightPx = 2000,
                topInsetPx = 60,
                bottomInsetPx = 90,
                chromeHeightPx = 400,
                minListHeightPx = 224,
            ),
        )
    }

    @Test
    fun maxListHeightKeepsAtLeastTwoRowsOnTinyLandscape() {
        // 360dp-high landscape phone at 3x = 1080px, status 72 + nav 144 + chrome 600 -> -? clamp.
        assertEquals(
            312,
            WaveSheet.maxListHeightPx(
                screenHeightPx = 1080,
                topInsetPx = 72,
                bottomInsetPx = 144,
                chromeHeightPx = 1200,
                minListHeightPx = 312,
            ),
        )
    }

    @Test
    fun negativeInsetsAndChromeAreIgnored() {
        assertEquals(
            900,
            WaveSheet.maxListHeightPx(
                screenHeightPx = 900,
                topInsetPx = -20,
                bottomInsetPx = -40,
                chromeHeightPx = -100,
                minListHeightPx = 200,
            ),
        )
        assertEquals(
            0,
            WaveSheet.maxListHeightPx(
                screenHeightPx = 100,
                topInsetPx = 0,
                bottomInsetPx = 0,
                chromeHeightPx = 500,
                minListHeightPx = -50,
            ),
        )
    }

    @Test
    fun tallMenuOnSmallPhoneCapsToRemainingRoom() {
        // 640dp-tall phone at 3x: 17 * 56dp = 2856px content vs ~840px room -> capped.
        val maxList = WaveSheet.maxListHeightPx(
            screenHeightPx = 1920,
            topInsetPx = 72,
            bottomInsetPx = 72,
            chromeHeightPx = 900,
            minListHeightPx = 312,
        )
        val row = WaveSheet.estimatedRowHeightPx(hasSubtitle = false, density = 3.0f)
        val height = WaveSheet.listHeightPx(itemCount = 17, rowHeightPx = row, maxHeightPx = maxList)
        assertEquals(maxList, height)
        assertTrue(height < 17 * row)
    }

    @Test
    fun bottomSheetMarginIsTwelveDp() {
        assertEquals(12, DialogLayout.BOTTOM_MARGIN_DP)
    }
}
