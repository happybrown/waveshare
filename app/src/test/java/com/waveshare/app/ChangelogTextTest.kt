package com.waveshare.app

import com.waveshare.app.update.ChangelogText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChangelogTextTest {

    @Test
    fun dropsPreambleAndStripsMarkdown() {
        val md = """
            # Changelog

            All notable changes are documented here.

            ## [0.25.1] - 2027-01-01
            ### Fixed
            - **뷰어 개선**: `ViewerCache` 수정, [링크](https://example.com) 참고

            ## [0.25.0] - 2027-01-01
            ### Added
            - 파일 뷰어 추가
        """.trimIndent()
        val out = ChangelogText.format(md)
        assertFalse(out.contains("All notable"))
        assertTrue(out.startsWith("[0.25.1] - 2027-01-01"))
        assertTrue(out.contains("Fixed"))
        assertTrue(out.contains("- 뷰어 개선: ViewerCache 수정, 링크 참고"))
        assertTrue(out.contains("[0.25.0]"))
        assertFalse(out.contains("**"))
        assertFalse(out.contains("https://"))
    }

    @Test
    fun emptyInputStaysEmpty() {
        assertEquals("", ChangelogText.format(""))
        assertEquals("", ChangelogText.format("# Changelog\n\nno versions yet"))
    }
}
