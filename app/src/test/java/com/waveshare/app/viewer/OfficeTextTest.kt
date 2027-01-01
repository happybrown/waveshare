package com.waveshare.app.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficeTextTest {

    @Test
    fun docxJoinsRunsPerParagraph() {
        val xml = """<w:document><w:body>
            <w:p><w:r><w:t>첫 </w:t></w:r><w:r><w:t>문단</w:t></w:r></w:p>
            <w:p><w:r><w:t xml:space="preserve">A &amp; B</w:t></w:r></w:p>
        </w:body></w:document>"""
        val out = OfficeText.docx(xml)
        assertEquals("첫 문단\nA & B", out)
    }

    @Test
    fun pptxListsSlidesWithText() {
        val slides = listOf(
            "slide1.xml" to """<p:sld><a:t>표지</a:t><a:t>부제목</a:t></p:sld>""",
            "slide2.xml" to """<p:sld><a:t>내용 슬라이드</a:t></p:sld>"""
        )
        val out = OfficeText.pptx(slides)
        assertTrue(out.contains("슬라이드 1"))
        assertTrue(out.contains("표지"))
        assertTrue(out.contains("부제목"))
        assertTrue(out.contains("슬라이드 2"))
        assertTrue(out.contains("내용 슬라이드"))
    }

    @Test
    fun xlsxResolvesSharedStringsAndNumbers() {
        val shared = OfficeText.sharedStrings(
            """<sst><si><t>이름</t></si><si><t>값</t></si><si><t>사과</t></si></sst>"""
        )
        assertEquals(listOf("이름", "값", "사과"), shared)
        val sheet = """<worksheet><sheetData>
            <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c></row>
            <row r="2"><c r="A2" t="s"><v>2</v></c><c r="B2"><v>1500</v></c></row>
        </sheetData></worksheet>"""
        val out = OfficeText.xlsxSheet(sheet, shared)
        assertEquals("이름\t값\n사과\t1500", out)
    }

    @Test
    fun xlsxInlineStringsAreRead() {
        val sheet = """<worksheet><sheetData><row r="1">
            <c r="A1" t="inlineStr"><is><t>메모</t></is></c>
        </row></sheetData></worksheet>"""
        assertEquals("메모", OfficeText.xlsxSheet(sheet, emptyList()))
    }
}
