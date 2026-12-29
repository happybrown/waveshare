package com.waveshare.app

import com.waveshare.app.util.FileEntryInfo
import com.waveshare.app.util.FileNames
import com.waveshare.app.util.FileSort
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
}
