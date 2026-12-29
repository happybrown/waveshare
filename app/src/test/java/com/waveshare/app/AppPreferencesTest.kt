package com.waveshare.app

import androidx.appcompat.app.AppCompatDelegate
import com.waveshare.app.util.AppPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppPreferencesTest {

    // ---- effectiveDisplayName: blank falls back to the device model ----

    @Test
    fun nullCustomNameFallsBackToModelName() {
        assertEquals("SM-S928N", AppPreferences.effectiveDisplayName(null, "SM-S928N"))
    }

    @Test
    fun emptyCustomNameFallsBackToModelName() {
        assertEquals("SM-S928N", AppPreferences.effectiveDisplayName("", "SM-S928N"))
    }

    @Test
    fun whitespaceOnlyCustomNameFallsBackToModelName() {
        assertEquals("SM-S928N", AppPreferences.effectiveDisplayName("   \t\n\r ", "SM-S928N"))
        assertEquals("SM-S928N", AppPreferences.effectiveDisplayName("\u3000\u00A0\u2003", "SM-S928N"))
    }

    @Test
    fun blankModelNameFallsBackToAndroid() {
        assertEquals(AppPreferences.FALLBACK_MODEL_NAME, AppPreferences.effectiveDisplayName(null, "   "))
        assertEquals(AppPreferences.FALLBACK_MODEL_NAME, AppPreferences.effectiveDisplayName("\u202E", ""))
        assertEquals("Android", AppPreferences.FALLBACK_MODEL_NAME)
    }

    // ---- effectiveDisplayName: valid custom name is trimmed and returned ----

    @Test
    fun validCustomNameIsTrimmedAndReturned() {
        assertEquals("거실 태블릿", AppPreferences.effectiveDisplayName("  거실 태블릿  ", "SM-S928N"))
        assertEquals("조명진의 폰", AppPreferences.effectiveDisplayName("조명진의 폰", "SM-S928N"))
    }

    @Test
    fun innerWhitespaceIsCollapsed() {
        assertEquals("거실 태블릿", AppPreferences.effectiveDisplayName("거실    태블릿", "SM-S928N"))
        assertEquals("거실 태블릿", AppPreferences.effectiveDisplayName("\t거실\u3000\u00A0태블릿\n", "SM-S928N"))
    }

    @Test
    fun customNameWinsOverModelName() {
        assertEquals("My Tablet", AppPreferences.effectiveDisplayName("My Tablet", "SM-S928N"))
    }

    // ---- sanitization: control characters & bidi overrides ----

    @Test
    fun bidiOverridesAndControlCharsAreStripped() {
        assertEquals("evil name", AppPreferences.effectiveDisplayName("\u202Eevil\u0007 name", "SM-S928N"))
        assertEquals("abc", AppPreferences.effectiveDisplayName("\u0000a\u200Bb\u2066c\u2069", "SM-S928N"))
        assertEquals("Tab", AppPreferences.sanitizeDisplayName("\u202ATab\u202C"))
    }

    @Test
    fun invisibleOnlyNameFallsBackToModelName() {
        assertEquals("SM-S928N", AppPreferences.effectiveDisplayName("\u202E\u200B\u0007 \n", "SM-S928N"))
        assertNull(AppPreferences.sanitizeDisplayName("\u202E\u200B\u0007 \n"))
    }

    @Test
    fun sanitizeReturnsNullForBlank() {
        assertNull(AppPreferences.sanitizeDisplayName(null))
        assertNull(AppPreferences.sanitizeDisplayName(""))
        assertNull(AppPreferences.sanitizeDisplayName("   "))
    }

    // ---- sanitization: 40-character cap ----

    @Test
    fun longNameIsTruncatedTo40Chars() {
        val name = AppPreferences.effectiveDisplayName("A".repeat(45), "SM-S928N")
        assertEquals(40, name.length)
        assertEquals("A".repeat(40), name)
    }

    @Test
    fun truncationDropsTrailingSpaceAfterTheCut() {
        // 39 A's, then a space at position 40: the cut must not leave it dangling.
        val name = AppPreferences.effectiveDisplayName("A".repeat(39) + " tail", "SM-S928N")
        assertEquals("A".repeat(39), name)
        assertEquals(39, name.length)
    }

    @Test
    fun exactly40CharsIsKeptIntact() {
        val exact = "가".repeat(40)
        assertEquals(exact, AppPreferences.effectiveDisplayName(exact, "SM-S928N"))
    }

    @Test
    fun truncationCountsCodePointsNotUtf16Units() {
        // Each emoji is 2 UTF-16 units; 45 emoji must cap at 40 whole emoji (len 80 units).
        val name = AppPreferences.effectiveDisplayName("😀".repeat(45), "SM-S928N")!!
        assertEquals(40, name.codePointCount(0, name.length))
        assertEquals(80, name.length)
        assertEquals("😀".repeat(40), name)
    }

    @Test
    fun sanitizeAlsoCapsAt40() {
        assertEquals(40, AppPreferences.sanitizeDisplayName("B".repeat(100))!!.length)
        assertEquals(AppPreferences.MAX_DISPLAY_NAME_LENGTH, 40)
    }

    // ---- theme mode → AppCompatDelegate night mode ----

    @Test
    fun themeModesMapToAppCompatNightModes() {
        assertEquals(
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
            AppPreferences.nightModeFor(AppPreferences.THEME_SYSTEM)
        )
        assertEquals(AppCompatDelegate.MODE_NIGHT_NO, AppPreferences.nightModeFor(AppPreferences.THEME_LIGHT))
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, AppPreferences.nightModeFor(AppPreferences.THEME_DARK))
    }

    @Test
    fun unknownOrBlankThemeModeFallsBackToFollowSystem() {
        assertEquals(
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
            AppPreferences.nightModeFor("sepia")
        )
        assertEquals(
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
            AppPreferences.nightModeFor("")
        )
        assertEquals(
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
            AppPreferences.nightModeFor(null)
        )
    }

    @Test
    fun themeModeIsNormalized() {
        assertEquals(AppPreferences.THEME_DARK, AppPreferences.normalizeThemeMode(" DARK "))
        assertEquals(AppPreferences.THEME_LIGHT, AppPreferences.normalizeThemeMode("Light"))
        assertEquals(AppPreferences.THEME_SYSTEM, AppPreferences.normalizeThemeMode("nope"))
        assertEquals(AppPreferences.THEME_SYSTEM, AppPreferences.normalizeThemeMode(null))
        assertEquals(
            AppCompatDelegate.MODE_NIGHT_YES,
            AppPreferences.nightModeFor(" Dark ")
        )
    }

    @Test
    fun themeModeConstantsMatchPersistedValues() {
        assertEquals("system", AppPreferences.THEME_SYSTEM)
        assertEquals("light", AppPreferences.THEME_LIGHT)
        assertEquals("dark", AppPreferences.THEME_DARK)
    }

    // ---- 숨김 파일 표시: off by default ----

    @Test
    fun showHiddenDefaultsToOff() {
        assertFalse(AppPreferences.DEFAULT_SHOW_HIDDEN)
        assertFalse(AppPreferences.showHiddenFromStored(null))
        assertTrue(AppPreferences.showHiddenFromStored(true))
        assertFalse(AppPreferences.showHiddenFromStored(false))
    }

    @Test
    fun showHiddenKeyIsItsOwnPreference() {
        assertEquals("show_hidden_files", AppPreferences.KEY_SHOW_HIDDEN)
    }
}
