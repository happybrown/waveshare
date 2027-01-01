package com.waveshare.app.viewer

import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficeTextTest {

    private fun writeZip(entries: Map<String, String>): File {
        val f = File.createTempFile("sample", ".bin")
        ZipOutputStream(FileOutputStream(f)).use { zip ->
            entries.forEach { (name, body) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return f
    }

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
    fun docxExtractReadsDocumentXml() {
        val xml = """<w:document><w:body><w:p><w:r><w:t>안녕 문서</w:t></w:r></w:p></w:body></w:document>"""
        val f = writeZip(mapOf("word/document.xml" to xml))
        assertEquals("안녕 문서", OfficeText.extract("a.docx", f))
    }

    @Test
    fun oversizedDocxEntryShowsReadablePrefix() {
        // A large legitimate document must still open: complete paragraphs before the
        // cap are shown with a truncation notice instead of failing outright.
        val xml = """<w:document><w:body><w:p><w:r><w:t>첫 문단</w:t></w:r></w:p><w:p><w:r><w:t>${"가".repeat(200)}</w:t></w:r></w:p></w:body></w:document>"""
        val f = writeZip(mapOf("word/document.xml" to xml))
        val out = OfficeText.extract("a.docx", f, maxEntryBytes = 128)
        assertNotNull(out)
        assertTrue(out!!.contains("첫 문단"))
        assertTrue(out.endsWith(SafeRead.TRUNCATION_NOTICE))
        assertNotNull(OfficeText.extract("a.docx", f, maxEntryBytes = 4096))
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
    fun pptxTruncatesOversizedSlideAndAddsNotice() {
        val small = """<p:sld><a:t>표지</a:t></p:sld>"""
        val huge = "<p:sld><a:t>" + "가".repeat(500) + "</a:t></p:sld>"
        val f = writeZip(
            mapOf(
                "ppt/slides/slide1.xml" to small,
                "ppt/slides/slide2.xml" to huge
            )
        )
        val out = OfficeText.extract(
            "a.pptx",
            f,
            maxEntryBytes = 200,
            maxTotalBytes = 1_000_000,
            maxTextChars = 100_000
        )
        assertNotNull(out)
        assertTrue(out!!.contains("표지"))
        assertTrue(out.endsWith(SafeRead.TRUNCATION_NOTICE))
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

    @Test
    fun xlsxExtractStopsAtTextCharCap() {
        val rows = (1..20).joinToString("") { i ->
            """<row r="$i"><c r="A$i" t="inlineStr"><is><t>행 $i 내용</t></is></c></row>"""
        }
        val sheet = "<worksheet><sheetData>$rows</sheetData></worksheet>"
        val f = writeZip(
            mapOf("xl/worksheets/sheet1.xml" to sheet)
        )
        val out = OfficeText.extract(
            "a.xlsx",
            f,
            maxEntryBytes = 100_000,
            maxTotalBytes = 1_000_000,
            maxTextChars = 20
        )
        assertNotNull(out)
        assertTrue(out!!.startsWith("행 1 내용"))
        assertTrue(out.endsWith(SafeRead.TRUNCATION_NOTICE))
        assertTrue(out.length <= 20 + SafeRead.TRUNCATION_NOTICE.length)
        assertTrue(!out.contains("행 20"))
    }
}
