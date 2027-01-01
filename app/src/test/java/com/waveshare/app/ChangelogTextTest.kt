package com.waveshare.app

import com.waveshare.app.update.ChangelogText
import com.waveshare.app.update.ChangelogText.Category
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChangelogTextTest {

    private val sample = """
        # Changelog

        All notable changes are documented here.

        ## [0.25.1] - 2027-01-01
        ### Fixed
        - **뷰어 개선**: `ViewerCache` 수정, [링크](https://example.com) 참고
          - 하위 항목 하나
            - 더 깊은 항목
          - 하위 항목 둘
        ### Security
        - 서명 검증 강화

        ## [0.25.0] - 2027-01-01
        ### Added
        - 파일 뷰어 추가
        - 둘째 추가 항목
        ### Changed
        - 기본 테마 정리
        ### Removed
        - 옛 화면 제거
        ### Deprecated
        - 구형 API 정리
        ### Miscellaneous
        - 기타 변경

        ## [Unreleased]
        ### Added
        - 아직 나오지 않은 기능
    """.trimIndent()

    @Test
    fun dropsPreambleAndStripsMarkdown() {
        val md = sample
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
        assertTrue(ChangelogText.parse("").isEmpty())
        assertTrue(ChangelogText.parse("# Changelog\n\nno versions yet").isEmpty())
    }

    @Test
    fun parseReturnsVersionsInFileOrderWithDate() {
        val entries = ChangelogText.parse(sample)
        assertEquals(listOf("0.25.1", "0.25.0", "Unreleased"), entries.map { it.version })
        assertEquals("2027-01-01", entries[0].date)
        assertEquals("v0.25.1", entries[0].label)
        assertFalse(entries[0].isUnreleased)
        assertNull(entries[2].date)
        assertTrue(entries[2].isUnreleased)
        assertEquals("출시 예정", entries[2].label)
    }

    @Test
    fun parseMapsHeadingsToKoreanCategoryBadges() {
        assertEquals(Category.ADDED, Category.of("Added"))
        assertEquals(Category.FIXED, Category.of("Fixed"))
        assertEquals(Category.CHANGED, Category.of("Changed"))
        assertEquals(Category.SECURITY, Category.of("Security"))
        assertEquals(Category.REMOVED, Category.of("Removed"))
        assertEquals(Category.DEPRECATED, Category.of("Deprecated"))
        assertEquals(Category.OTHER, Category.of("Miscellaneous"))
        assertEquals("추가", Category.ADDED.label)
        assertEquals("수정", Category.FIXED.label)
        assertEquals("변경", Category.CHANGED.label)
        assertEquals("보안", Category.SECURITY.label)

        val second = ChangelogText.parse(sample)[1]
        assertEquals(
            listOf(
                Category.ADDED to "추가",
                Category.CHANGED to "변경",
                Category.REMOVED to "제거",
                Category.DEPRECATED to "지원 중단",
                Category.OTHER to "기타",
            ),
            second.sections.map { it.category to it.category.label }
        )
        assertEquals("Miscellaneous", second.sections.last().heading)
    }

    @Test
    fun parseKeepsNestedBulletsAndStripsInlineMarkdown() {
        val first = ChangelogText.parse(sample)[0]
        val fixed = first.sections[0]
        assertEquals(Category.FIXED, fixed.category)
        assertEquals(
            listOf(
                ChangelogText.Line("뷰어 개선: ViewerCache 수정, 링크 참고", 0),
                ChangelogText.Line("하위 항목 하나", 1),
                ChangelogText.Line("더 깊은 항목", 1),
                ChangelogText.Line("하위 항목 둘", 1),
            ),
            fixed.lines
        )
        assertFalse(fixed.lines.any { it.text.contains("**") || it.text.contains("https://") })
        assertEquals(Category.SECURITY, first.sections[1].category)
        assertEquals("서명 검증 강화", first.sections[1].lines.single().text)
    }

    @Test
    fun itemCountCountsOnlyTopLevelBullets() {
        val entries = ChangelogText.parse(sample)
        assertEquals(2, entries[0].itemCount) // 개선 bullet + 보안 bullet (nested ones are not counted)
        assertEquals(6, entries[1].itemCount)
        assertEquals(1, entries[2].itemCount)
    }

    @Test
    fun wrappedContinuationLineJoinsPreviousBullet() {
        val md = """
            ## [1.0.0] - 2027-02-01
            ### Fixed
            - 첫 줄 내용이 길어서
              다음 줄로 이어진다
        """.trimIndent()
        val lines = ChangelogText.parse(md).single().sections.single().lines
        assertEquals(listOf(ChangelogText.Line("첫 줄 내용이 길어서 다음 줄로 이어진다", 0)), lines)
    }

    @Test
    fun versionLabelKeepsExistingVPrefix() {
        val md = "## [v2.0.0] - 2027-03-01\n### Added\n- 항목"
        assertEquals("v2.0.0", ChangelogText.parse(md).single().label)
    }
}
