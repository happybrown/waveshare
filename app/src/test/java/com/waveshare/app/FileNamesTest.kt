package com.waveshare.app

import com.waveshare.app.util.FileEntryInfo
import com.waveshare.app.util.FileNames
import com.waveshare.app.util.ConflictPolicy
import com.waveshare.app.util.FileSort
import com.waveshare.app.util.resolveConflictName
import com.waveshare.app.util.sortFileEntries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FileNamesTest {

    @Test
    fun uniqueNameKeepsFreeName() {
        assertEquals("a.txt", FileNames.uniqueName(listOf("b.txt"), "a.txt"))
    }

    @Test
    fun uniqueNameAddsCounterBeforeExtension() {
        assertEquals(
            "a (2).txt",
            FileNames.uniqueName(listOf("a.txt", "a (1).txt"), "a.txt")
        )
        assertEquals("README (1)", FileNames.uniqueName(listOf("readme"), "README"))
    }

    @Test
    fun zipSlipEntriesAreRejected() {
        assertNull(FileNames.safeZipEntrySegments("../evil.txt"))
        assertNull(FileNames.safeZipEntrySegments("a/../../evil.txt"))
        assertNull(FileNames.safeZipEntrySegments("/etc/passwd"))
        assertNull(FileNames.safeZipEntrySegments("C:\\evil.txt"))
        assertNull(FileNames.safeZipEntrySegments("..\\evil.txt"))
        assertNull(FileNames.safeZipEntrySegments(""))
    }

    @Test
    fun safeZipEntriesSplitIntoSegments() {
        assertEquals(listOf("a", "b.txt"), FileNames.safeZipEntrySegments("a/b.txt"))
        assertEquals(listOf("a", "b"), FileNames.safeZipEntrySegments("./a//b/"))
    }

    @Test
    fun sanitizeNewNameStripsUnsafeChars() {
        assertEquals("a_b_c", FileNames.sanitizeNewName(" a/b:c "))
    }

    @Test
    fun formatSizeUsesBinaryUnits() {
        assertEquals("512 B", FileNames.formatSize(512))
        assertEquals("1.5 KB", FileNames.formatSize(1536))
        assertEquals("-", FileNames.formatSize(-1))
    }

    @Test
    fun foldersSortFirstThenKey() {
        val entries = listOf(
            FileEntryInfo("b.txt", false, 10, 100),
            FileEntryInfo("zdir", true, 0, 1),
            FileEntryInfo("a.txt", false, 99, 50)
        )
        assertEquals(
            listOf("zdir", "a.txt", "b.txt"),
            sortFileEntries(entries, FileSort.NAME).map { it.name }
        )
        assertEquals(
            listOf("zdir", "a.txt", "b.txt"),
            sortFileEntries(entries, FileSort.SIZE).map { it.name }
        )
        assertEquals(
            listOf("zdir", "b.txt", "a.txt"),
            sortFileEntries(entries, FileSort.DATE).map { it.name }
        )
    }

    @Test
    fun extensionAndHidden() {
        assertEquals("pdf", FileNames.extensionOf("a.PDF"))
        assertEquals("", FileNames.extensionOf(".hidden"))
        assertEquals("", FileNames.extensionOf("noext"))
        assertEquals(true, FileNames.isHiddenName(".secret"))
        assertEquals(false, FileNames.isHiddenName("visible"))
    }

    @Test
    fun batchRenamePatterns() {
        assertEquals("photo_1.jpg", FileNames.batchRenameName("{name}_{n}", "photo.jpg", 1))
        assertEquals("img-003.png", FileNames.batchRenameName("img-{n}", "a.png", 3, pad = 3))
        assertEquals("a_2.txt", FileNames.batchRenameName("{name}_{n}.{ext}", "a.txt", 2))
        assertEquals("x", FileNames.batchRenameName("x", "noext", 1))
    }

    @Test
    fun categoryByMimeThenExtension() {
        assertEquals("image", FileNames.categoryOf("a.bin", "image/png"))
        assertEquals("video", FileNames.categoryOf("a.mp4", null))
        assertEquals("document", FileNames.categoryOf("a.hwp", null))
        assertEquals("archive", FileNames.categoryOf("a.zip", null))
        assertEquals("other", FileNames.categoryOf("a.bin", null))
        assertEquals(true, FileNames.isArchiveName("a.APK"))
    }

    @Test
    fun usedPercentAndDateGroups() {
        assertEquals(25, FileNames.usedPercent(25, 100))
        assertEquals(0, FileNames.usedPercent(10, 0))
        assertEquals(100, FileNames.usedPercent(200, 100))
        val now = 100L * 24 * 60 * 60 * 1000
        assertEquals("today", FileNames.dateGroupKey(now - 1000, now))
        assertEquals("week", FileNames.dateGroupKey(now - 3L * 24 * 60 * 60 * 1000, now))
        assertEquals("month", FileNames.dateGroupKey(now - 20L * 24 * 60 * 60 * 1000, now))
        assertEquals("older", FileNames.dateGroupKey(0, now))
    }

    @Test
    fun conflictPolicies() {
        assertEquals("a.txt", resolveConflictName(listOf("b.txt"), "a.txt", ConflictPolicy.SKIP))
        assertNull(resolveConflictName(listOf("a.txt"), "a.txt", ConflictPolicy.SKIP))
        assertEquals("a.txt", resolveConflictName(listOf("a.txt"), "a.txt", ConflictPolicy.OVERWRITE))
        assertEquals("a (1).txt", resolveConflictName(listOf("a.txt"), "a.txt", ConflictPolicy.RENAME))
    }

    @Test
    fun ascendingSortFlipsKey() {
        val entries = listOf(
            FileEntryInfo("b.txt", false, 10, 100),
            FileEntryInfo("a.txt", false, 99, 50)
        )
        assertEquals(
            listOf("b.txt", "a.txt"),
            sortFileEntries(entries, FileSort.SIZE, ascending = true).map { it.name }
        )
        assertEquals(
            listOf("b.txt", "a.txt"),
            sortFileEntries(entries, FileSort.NAME, ascending = false).map { it.name }
        )
    }
}
