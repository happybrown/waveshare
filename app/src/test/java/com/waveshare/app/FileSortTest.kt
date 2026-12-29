package com.waveshare.app

import com.waveshare.app.util.FileEntryInfo
import com.waveshare.app.util.FileSort
import com.waveshare.app.util.SortDirection
import com.waveshare.app.util.SortKey
import com.waveshare.app.util.SortPreference
import com.waveshare.app.util.SortSelection
import com.waveshare.app.util.sortFileEntries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FileSortTest {

    // 폴더 2 + 파일 5 (확장자 pdf/txt/zip/없음, 날짜 없음 2건 포함)
    private val entries = listOf(
        FileEntryInfo("폴더B", true, 0, 400),
        FileEntryInfo("폴더A", true, 0, 100),
        FileEntryInfo("b.txt", false, 300, 300),
        FileEntryInfo("a.pdf", false, 100, 200),
        FileEntryInfo("c.PDF", false, 200, 100),
        FileEntryInfo("noext", false, 50, 0),
        FileEntryInfo("d.zip", false, 100, 0)
    )

    private fun names(key: SortKey, direction: SortDirection, list: List<FileEntryInfo> = entries) =
        sortFileEntries(list, key, direction).map { it.name }

    // ---- 매트릭스: 4개 기준 × 양방향 ----

    @Test
    fun dateAscending() {
        assertEquals(
            listOf("폴더A", "폴더B", "c.PDF", "a.pdf", "b.txt", "d.zip", "noext"),
            names(SortKey.DATE, SortDirection.ASC)
        )
    }

    @Test
    fun dateDescending() {
        assertEquals(
            listOf("폴더B", "폴더A", "b.txt", "a.pdf", "c.PDF", "d.zip", "noext"),
            names(SortKey.DATE, SortDirection.DESC)
        )
    }

    @Test
    fun sizeAscending() {
        assertEquals(
            listOf("폴더A", "폴더B", "noext", "a.pdf", "d.zip", "c.PDF", "b.txt"),
            names(SortKey.SIZE, SortDirection.ASC)
        )
    }

    @Test
    fun sizeDescending() {
        assertEquals(
            listOf("폴더A", "폴더B", "b.txt", "c.PDF", "a.pdf", "d.zip", "noext"),
            names(SortKey.SIZE, SortDirection.DESC)
        )
    }

    @Test
    fun nameAscending() {
        assertEquals(
            listOf("폴더A", "폴더B", "a.pdf", "b.txt", "c.PDF", "d.zip", "noext"),
            names(SortKey.NAME, SortDirection.ASC)
        )
    }

    @Test
    fun nameDescending() {
        assertEquals(
            listOf("폴더B", "폴더A", "noext", "d.zip", "c.PDF", "b.txt", "a.pdf"),
            names(SortKey.NAME, SortDirection.DESC)
        )
    }

    @Test
    fun typeAscending() {
        assertEquals(
            listOf("폴더A", "폴더B", "a.pdf", "c.PDF", "b.txt", "d.zip", "noext"),
            names(SortKey.TYPE, SortDirection.ASC)
        )
    }

    @Test
    fun typeDescending() {
        assertEquals(
            listOf("폴더A", "폴더B", "d.zip", "b.txt", "a.pdf", "c.PDF", "noext"),
            names(SortKey.TYPE, SortDirection.DESC)
        )
    }

    // ---- 공통 규칙 ----

    @Test
    fun foldersAlwaysComeFirstForEveryKeyAndDirection() {
        val mixed = listOf(
            FileEntryInfo("z.txt", false, 999, 999),
            FileEntryInfo("file.pdf", false, 5, 500),
            FileEntryInfo("a_dir", true, 0, 1),
            FileEntryInfo("m_dir", true, 0, 900)
        )
        for (key in SortKey.values()) {
            for (direction in SortDirection.values()) {
                val sorted = names(key, direction, mixed)
                assertEquals("$key/$direction", listOf("a_dir", "m_dir"), sorted.take(2).sorted())
                assertEquals("$key/$direction", setOf("z.txt", "file.pdf"), sorted.drop(2).toSet())
            }
        }
    }

    @Test
    fun missingDatesSinkToTheEndInBothDirections() {
        val list = listOf(
            FileEntryInfo("old.txt", false, 1, 10),
            FileEntryInfo("nodate.txt", false, 1, 0),
            FileEntryInfo("bad-date.txt", false, 1, -1),
            FileEntryInfo("new.txt", false, 1, 500)
        )
        val asc = names(SortKey.DATE, SortDirection.ASC, list)
        val desc = names(SortKey.DATE, SortDirection.DESC, list)
        assertEquals(listOf("old.txt", "new.txt", "bad-date.txt", "nodate.txt"), asc)
        assertEquals(listOf("new.txt", "old.txt", "bad-date.txt", "nodate.txt"), desc)
    }

    @Test
    fun filesWithoutExtensionSinkToTheEndInBothDirections() {
        val list = listOf(
            FileEntryInfo("plain", false, 1, 1),
            FileEntryInfo(".hidden", false, 1, 1),
            FileEntryInfo("b.zip", false, 1, 1),
            FileEntryInfo("a.txt", false, 1, 1)
        )
        assertEquals(
            listOf("a.txt", "b.zip", ".hidden", "plain"),
            names(SortKey.TYPE, SortDirection.ASC, list)
        )
        assertEquals(
            listOf("b.zip", "a.txt", ".hidden", "plain"),
            names(SortKey.TYPE, SortDirection.DESC, list)
        )
    }

    @Test
    fun typeSortIsCaseInsensitiveAndTiesOnNameAscending() {
        val list = listOf(
            FileEntryInfo("Zeta.PDF", false, 1, 1),
            FileEntryInfo("alpha.pdf", false, 1, 1),
            FileEntryInfo("mid.Doc", false, 1, 1),
            FileEntryInfo("aaa.txt", false, 1, 1)
        )
        assertEquals(
            listOf("mid.Doc", "alpha.pdf", "Zeta.PDF", "aaa.txt"),
            names(SortKey.TYPE, SortDirection.ASC, list)
        )
        assertEquals(
            listOf("aaa.txt", "alpha.pdf", "Zeta.PDF", "mid.Doc"),
            names(SortKey.TYPE, SortDirection.DESC, list)
        )
    }

    @Test
    fun equalSizesAndDatesFallBackToNameAscendingInBothDirections() {
        val list = listOf(
            FileEntryInfo("b.txt", false, 100, 50),
            FileEntryInfo("a.txt", false, 100, 50),
            FileEntryInfo("c.txt", false, 100, 50)
        )
        for (key in listOf(SortKey.SIZE, SortKey.DATE)) {
            for (direction in SortDirection.values()) {
                assertEquals(listOf("a.txt", "b.txt", "c.txt"), names(key, direction, list))
            }
        }
    }

    @Test
    fun nameSortIsNaturalForKoreanNames() {
        val list = listOf(
            FileEntryInfo("파일10.txt", false, 1, 1),
            FileEntryInfo("파일2.txt", false, 1, 1),
            FileEntryInfo("파일1.txt", false, 1, 1),
            FileEntryInfo("가나.txt", false, 1, 1),
            FileEntryInfo("하마.txt", false, 1, 1)
        )
        assertEquals(
            listOf("가나.txt", "파일1.txt", "파일2.txt", "파일10.txt", "하마.txt"),
            names(SortKey.NAME, SortDirection.ASC, list)
        )
        assertEquals(
            listOf("하마.txt", "파일10.txt", "파일2.txt", "파일1.txt", "가나.txt"),
            names(SortKey.NAME, SortDirection.DESC, list)
        )
    }

    @Test
    fun nameSortIsCaseInsensitiveAndTiesOnRawName() {
        val list = listOf(
            FileEntryInfo("banana.txt", false, 1, 1),
            FileEntryInfo("Apple.txt", false, 1, 1),
            FileEntryInfo("cherry.txt", false, 1, 1),
            FileEntryInfo("apple.txt", false, 1, 1)
        )
        // 같은 이름(대소문자만 다름)은 원래 문자열 순(A < a)으로 결정적으로 정렬된다.
        assertEquals(
            listOf("Apple.txt", "apple.txt", "banana.txt", "cherry.txt"),
            names(SortKey.NAME, SortDirection.ASC, list)
        )
        assertEquals(
            listOf("cherry.txt", "banana.txt", "Apple.txt", "apple.txt"),
            names(SortKey.NAME, SortDirection.DESC, list)
        )
    }

    @Test
    fun digitsCompareNumericallyAndBeforeLetters() {
        val list = listOf(
            FileEntryInfo("file9", false, 1, 1),
            FileEntryInfo("file010", false, 1, 1),
            FileEntryInfo("file2", false, 1, 1),
            FileEntryInfo("afile", false, 1, 1)
        )
        assertEquals(
            listOf("afile", "file2", "file9", "file010"),
            names(SortKey.NAME, SortDirection.ASC, list)
        )
    }

    // ---- SortSelection & 레거시 호환 ----

    @Test
    fun flippingDirectionKeepsCriterion() {
        val selection = SortSelection(SortKey.SIZE, SortDirection.DESC)
        val flipped = selection.flipped()
        assertEquals(SortKey.SIZE, flipped.key)
        assertEquals(SortDirection.ASC, flipped.direction)
        assertEquals(selection, flipped.flipped())
        assertNotEquals(selection, flipped)

        val changedKey = selection.withKey(SortKey.TYPE)
        assertEquals(SortKey.TYPE, changedKey.key)
        assertEquals(SortDirection.DESC, changedKey.direction)
    }

    @Test
    fun freshInstallDefaultsToDateDescending() {
        val resolved = SortPreference.resolve(null, null, null, null)
        assertEquals(SortKey.DATE, resolved.key)
        assertEquals(SortDirection.DESC, resolved.direction)
    }

    @Test
    fun storedSplitPreferencesWin() {
        val resolved = SortPreference.resolve("TYPE", "ASC", "NAME", true)
        assertEquals(SortKey.TYPE, resolved.key)
        assertEquals(SortDirection.ASC, resolved.direction)
    }

    @Test
    fun migratesLegacyCombinedSortEnumAndAscFlag() {
        val legacyName = SortPreference.resolve(null, null, "NAME", true)
        assertEquals(SortSelection(SortKey.NAME, SortDirection.ASC), legacyName)

        val legacySize = SortPreference.resolve(null, null, "SIZE", false)
        assertEquals(SortSelection(SortKey.SIZE, SortDirection.DESC), legacySize)

        val legacyDateAsc = SortPreference.resolve(null, null, "DATE", true)
        assertEquals(SortSelection(SortKey.DATE, SortDirection.ASC), legacyDateAsc)
    }

    @Test
    fun migratesLegacySortEnumWithoutAscFlagUsingOldImplicitDirection() {
        assertEquals(
            SortSelection(SortKey.NAME, SortDirection.ASC),
            SortPreference.resolve(null, null, "NAME", null)
        )
        assertEquals(
            SortSelection(SortKey.SIZE, SortDirection.DESC),
            SortPreference.resolve(null, null, "SIZE", null)
        )
        assertEquals(
            SortSelection(SortKey.DATE, SortDirection.DESC),
            SortPreference.resolve(null, null, "DATE", null)
        )
    }

    @Test
    fun invalidStoredValuesFallBackToLegacyOrDefault() {
        val fallbackLegacy = SortPreference.resolve("NOPE", "SIDEWAYS", "SIZE", true)
        assertEquals(SortSelection(SortKey.SIZE, SortDirection.ASC), fallbackLegacy)

        val fallbackDefault = SortPreference.resolve("NOPE", "SIDEWAYS", "GARBAGE", null)
        assertEquals(SortSelection(SortKey.DATE, SortDirection.DESC), fallbackDefault)
    }

    @Test
    fun splitKeyWithOnlyLegacyDirectionStillResolves() {
        val resolved = SortPreference.resolve("TYPE", null, "NAME", false)
        assertEquals(SortKey.TYPE, resolved.key)
        assertEquals(SortDirection.DESC, resolved.direction)
    }

    @Test
    fun legacyCombinedOverloadStillWorks() {
        assertEquals(
            listOf("폴더A", "폴더B", "a.pdf", "b.txt", "c.PDF", "d.zip", "noext"),
            sortFileEntries(entries, FileSort.NAME).map { it.name }
        )
        assertEquals(
            listOf("폴더A", "폴더B", "noext", "a.pdf", "d.zip", "c.PDF", "b.txt"),
            sortFileEntries(entries, FileSort.SIZE, ascending = true).map { it.name }
        )
        assertEquals(
            listOf("폴더B", "폴더A", "b.txt", "a.pdf", "c.PDF", "d.zip", "noext"),
            sortFileEntries(entries, FileSort.DATE).map { it.name }
        )
    }

    @Test
    fun sortingDoesNotMutateInputOrder() {
        val original = entries.map { it.name }
        sortFileEntries(entries, SortKey.NAME, SortDirection.DESC)
        assertEquals(original, entries.map { it.name })
        assertTrue(original.isNotEmpty())
    }
}
