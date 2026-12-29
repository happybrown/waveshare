package com.waveshare.app

import com.waveshare.app.util.AppPreferences
import com.waveshare.app.util.FileScanRules
import com.waveshare.app.util.StorageBreakdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AllFilesRulesTest {

    @Test
    fun topLevelAndroidDirectoryIsSkipped() {
        assertTrue(FileScanRules.shouldSkipDirectory("Android", 0, showHidden = false))
        assertTrue(FileScanRules.shouldSkipDirectory("android", 0, showHidden = true))
        // Only the top-level Android/ tree is blocked; a nested folder with that name is fine.
        assertFalse(FileScanRules.shouldSkipDirectory("Android", 1, showHidden = false))
        assertFalse(FileScanRules.shouldSkipDirectory("Download", 0, showHidden = false))
    }

    @Test
    fun hiddenDirectoriesFollowShowHiddenToggle() {
        assertTrue(FileScanRules.shouldSkipDirectory(".thumbnails", 2, showHidden = false))
        assertFalse(FileScanRules.shouldSkipDirectory(".thumbnails", 2, showHidden = true))
        assertFalse(FileScanRules.shouldIncludeFile(".secret.pdf", showHidden = false))
        assertTrue(FileScanRules.shouldIncludeFile(".secret.pdf", showHidden = true))
        assertTrue(FileScanRules.shouldIncludeFile("계약서.pdf", showHidden = false))
    }

    @Test
    fun hiddenFilesAreExcludedByDefault() {
        // The default (숨김 파일 표시 off) hides dot-files and dot-folders; switching it on shows them.
        assertFalse(AppPreferences.DEFAULT_SHOW_HIDDEN)
        assertFalse(FileScanRules.shouldIncludeFile(".hidden", showHidden = AppPreferences.DEFAULT_SHOW_HIDDEN))
        assertTrue(FileScanRules.shouldIncludeFile(".hidden", showHidden = true))
        assertTrue(FileScanRules.shouldSkipDirectory(".hidden", depth = 1, showHidden = AppPreferences.DEFAULT_SHOW_HIDDEN))
        assertFalse(FileScanRules.shouldSkipDirectory(".hidden", depth = 1, showHidden = true))
    }

    @Test
    fun documentFilterCatchesEveryNonMediaOfficeAndTextFormat() {
        val names = listOf(
            "계약서.pdf", "보고서.hwp", "기안.hwpx", "이력서.docx", "예산.xlsx",
            "발표.pptx", "메모.txt", "README.md", "내역.csv", "사진.jpg",
            "영상.mp4", "음악.mp3", "압축.zip", "설치.apk", "noext"
        )
        assertEquals(
            listOf(
                "계약서.pdf", "보고서.hwp", "기안.hwpx", "이력서.docx", "예산.xlsx",
                "발표.pptx", "메모.txt", "README.md", "내역.csv"
            ),
            FileScanRules.filterDocumentNames(names)
        )
        assertTrue(FileScanRules.isDocumentName("스캔.PDF"))
        assertFalse(FileScanRules.isDocumentName("archive.zip"))
        assertFalse(FileScanRules.isDocumentName("app.apk"))
    }

    @Test
    fun breakdownReturnsEmptyUntilCountsArrive() {
        assertTrue(StorageBreakdown.segments(null, null, null, null, null).isEmpty())
        assertTrue(StorageBreakdown.segments(0, 0, 0, 0, 0).isEmpty())
    }

    @Test
    fun breakdownDropsEmptyCategoriesAndNormalisesFractions() {
        val segments = StorageBreakdown.segments(30, null, 10, 60, 0)
        assertEquals(listOf("image", "audio", "document"), segments.map { it.key })
        assertEquals(listOf(30, 10, 60), segments.map { it.count })
        assertEquals(1.0f, segments.sumOf { it.fraction.toDouble() }.toFloat(), 0.0001f)
        assertEquals(0.3f, segments[0].fraction, 0.0001f)
        assertEquals(0.6f, segments[2].fraction, 0.0001f)
    }

    @Test
    fun breakdownIncludesOtherWhenPresent() {
        val segments = StorageBreakdown.segments(5, 5, 5, 5, 20)
        assertEquals(listOf("image", "video", "audio", "document", "other"), segments.map { it.key })
        assertEquals(0.5f, segments.last().fraction, 0.0001f)
    }
}
