package com.waveshare.app.viewer

import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpubReaderTest {

    private val containerXml =
        """<?xml version="1.0"?><container><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""

    private fun opf(title: String, chapterHrefs: List<String>): String {
        val items = chapterHrefs.mapIndexed { i, href ->
            """<item id="c${i + 1}" href="$href" media-type="application/xhtml+xml"/>"""
        }.joinToString("")
        val spine = chapterHrefs.indices.joinToString("") { """<itemref idref="c${it + 1}"/>""" }
        return """<?xml version="1.0"?><package><metadata><dc:title>$title</dc:title></metadata>
            <manifest>$items</manifest><spine>$spine</spine></package>"""
    }

    private fun writeEpub(
        container: String = containerXml,
        opf: String? = null,
        chapters: List<Pair<String, String>> = listOf(
            "OEBPS/ch1.xhtml" to """<html><body><h1>첫 챕터</h1><p>안녕하세요.</p><p>두 번째 문단입니다.</p></body></html>""",
            "OEBPS/text/ch2.xhtml" to """<html><body><h2>둘째 챕터</h2><p>여기는 두 번째 파일이에요.</p></body></html>"""
        )
    ): File {
        val f = File.createTempFile("sample", ".epub")
        ZipOutputStream(FileOutputStream(f)).use { zip ->
            fun put(name: String, body: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            put("META-INF/container.xml", container)
            put(
                "OEBPS/content.opf",
                opf ?: opf("테스트 책", listOf("ch1.xhtml", "text/ch2.xhtml"))
            )
            chapters.forEach { (name, body) -> put(name, body) }
        }
        return f
    }

    @Test
    fun parsesSpineChaptersInOrder() {
        val book = EpubReader.parse(writeEpub())
        assertNotNull(book)
        assertEquals("테스트 책", book!!.title)
        assertEquals(2, book.sections.size)
        assertEquals("첫 챕터", book.sections[0].title)
        assertTrue(book.sections[0].text.contains("안녕하세요."))
        assertTrue(book.sections[0].text.contains("두 번째 문단입니다."))
        assertEquals("둘째 챕터", book.sections[1].title)
        assertTrue(book.sections[1].text.contains("여기는 두 번째 파일이에요."))
        assertEquals(false, book.truncated)
    }

    @Test
    fun returnsNullForNonEpub() {
        val f = File.createTempFile("broken", ".epub")
        f.writeText("not a zip")
        assertEquals(null, EpubReader.parse(f))
    }

    @Test
    fun overEntryLimitChapterShowsPrefixAndBookIsMarkedTruncated() {
        val small = """<html><body><h1>작은 챕터</h1><p>들어 있어요.</p></body></html>"""
        val huge = "<html><body><p>" + "가".repeat(2000) + "</p></body></html>"
        val f = writeEpub(
            chapters = listOf(
                "OEBPS/ch1.xhtml" to small,
                "OEBPS/text/ch2.xhtml" to huge
            )
        )
        val book = EpubReader.parse(
            f,
            maxEntryBytes = 1500,
            maxTotalBytes = 10_000_000,
            maxTextChars = 100_000
        )
        assertNotNull(book)
        // The oversized chapter contributes its readable prefix instead of vanishing.
        assertEquals(2, book!!.sections.size)
        assertTrue(book.sections[0].text.contains("들어 있어요."))
        assertTrue(book.sections[1].text.contains("가가가"))
        assertTrue(book.truncated)
        assertTrue(book.sections.last().text.endsWith(SafeRead.TRUNCATION_NOTICE))
    }

    @Test
    fun oversizedMetadataEntryFailsSafely() {
        val f = writeEpub()
        assertNull(EpubReader.parse(f, maxEntryBytes = 32))
    }

    @Test
    fun cumulativeBudgetStopsReadingFurtherChapters() {
        val container = """<container><rootfile full-path="OEBPS/content.opf"/></container>"""
        val opf = """<package><metadata><dc:title>T</dc:title></metadata><manifest><item id="c1" href="ch1.xhtml"/><item id="c2" href="ch2.xhtml"/></manifest><spine><itemref idref="c1"/><itemref idref="c2"/></spine></package>"""
        val ch1 = "<html><body><p>AAAA</p></body></html>"
        val ch2 = "<html><body><p>BBBB</p></body></html>"
        val f = writeEpub(
            container = container,
            opf = opf,
            chapters = listOf("OEBPS/ch1.xhtml" to ch1, "OEBPS/ch2.xhtml" to ch2)
        )
        val usedThroughFirst = container.toByteArray().size + opf.toByteArray().size + ch1.toByteArray().size
        val book = EpubReader.parse(
            f,
            maxEntryBytes = 1000,
            maxTotalBytes = (usedThroughFirst + 4).toLong(),
            maxTextChars = 1000
        )
        assertNotNull(book)
        assertEquals(1, book!!.sections.size)
        assertTrue(book.sections[0].text.contains("AAAA"))
        assertTrue(book.truncated)
        assertTrue(book.sections.last().text.endsWith(SafeRead.TRUNCATION_NOTICE))
    }

    @Test
    fun totalTextCharsIsCappedWithNotice() {
        val chapter = "<html><body><p>" + "나".repeat(300) + "</p></body></html>"
        val f = writeEpub(
            chapters = listOf("OEBPS/ch1.xhtml" to chapter)
        )
        val book = EpubReader.parse(
            f,
            maxEntryBytes = 10_000,
            maxTotalBytes = 1_000_000,
            maxTextChars = 10
        )
        assertNotNull(book)
        assertEquals(1, book!!.sections.size)
        assertTrue(book.truncated)
        val text = book.sections[0].text
        assertTrue(text.startsWith("나".repeat(10)))
        assertTrue(text.endsWith(SafeRead.TRUNCATION_NOTICE))
        assertTrue(text.length < 300)
    }

    @Test
    fun extractTextSkipsScriptAndStyleAndSeparatesTableCells() {
        val chapter = """<html><head><style>.x { color: red; }</style></head><body>
            <script>var secret = 1;</script><p>본문</p>
            <table><tr><td>이름</td><td>값</td></tr></table></body></html>"""
        val f = writeEpub(chapters = listOf("OEBPS/ch1.xhtml" to chapter))
        val book = EpubReader.parse(f)
        assertNotNull(book)
        val text = book!!.sections[0].text
        assertTrue(text.contains("본문"))
        assertTrue(!text.contains("color"))
        assertTrue(!text.contains("secret"))
        assertTrue(text.contains("이름\t값"))
    }
}
