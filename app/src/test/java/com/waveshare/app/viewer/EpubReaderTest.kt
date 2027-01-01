package com.waveshare.app.viewer

import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpubReaderTest {

    private fun writeEpub(): File {
        val f = File.createTempFile("sample", ".epub")
        ZipOutputStream(FileOutputStream(f)).use { zip ->
            fun put(name: String, body: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            put(
                "META-INF/container.xml",
                """<?xml version="1.0"?><container><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
            )
            put(
                "OEBPS/content.opf",
                """<?xml version="1.0"?><package><metadata><dc:title>테스트 책</dc:title></metadata>
                   <manifest><item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                   <item id="c2" href="text/ch2.xhtml" media-type="application/xhtml+xml"/></manifest>
                   <spine><itemref idref="c1"/><itemref idref="c2"/></spine></package>"""
            )
            put(
                "OEBPS/ch1.xhtml",
                """<html><body><h1>첫 챕터</h1><p>안녕하세요.</p><p>두 번째 문단입니다.</p></body></html>"""
            )
            put(
                "OEBPS/text/ch2.xhtml",
                """<html><body><h2>둘째 챕터</h2><p>여기는 두 번째 파일이에요.</p></body></html>"""
            )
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
    }

    @Test
    fun returnsNullForNonEpub() {
        val f = File.createTempFile("broken", ".epub")
        f.writeText("not a zip")
        assertEquals(null, EpubReader.parse(f))
    }
}
