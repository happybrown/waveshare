package com.waveshare.app.viewer

import java.nio.charset.Charset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextChunkerTest {

    @Test
    fun pageCountAndSlicing() {
        assertEquals(1, TextChunker.pageCount(0))
        assertEquals(1, TextChunker.pageCount(100, 100))
        assertEquals(2, TextChunker.pageCount(101, 100))
        val text = "a".repeat(250)
        assertEquals(100, TextChunker.page(text, 0, 100).length)
        assertEquals(50, TextChunker.page(text, 2, 100).length)
        assertEquals(0, TextChunker.pageOf(0, 100))
        assertEquals(2, TextChunker.pageOf(201, 100))
    }

    @Test
    fun decodeAutoDetectsUtf8AndLegacyKorean() {
        val utf = TextChunker.decodeWith("한글 문서".toByteArray(Charsets.UTF_8), null, false)
        assertEquals("한글 문서", utf.text)
        assertEquals("UTF-8", utf.encoding)

        val legacy = TextChunker.decodeWith("안녕하세요".toByteArray(Charset.forName("CP949")), null, false)
        assertEquals("안녕하세요", legacy.text)
        assertTrue(legacy.encoding == "CP949" || legacy.encoding == "EUC-KR")
    }

    @Test
    fun decodeWithExplicitCharsetOverridesDetection() {
        val bytes = "abc".toByteArray(Charsets.UTF_16LE)
        val d = TextChunker.decodeWith(bytes, "UTF-16LE", false)
        assertEquals("abc", d.text)
        assertEquals("UTF-16LE", d.encoding)
    }

    @Test
    fun lineNumbersPrefixEveryLine() {
        val out = TextChunker.lineNumbers("a\nb", 10)
        assertEquals("   10  a\n   11  b", out)
    }

    @Test
    fun statsCountsCharsWordsLines() {
        val st = TextChunker.stats("hello world\nsecond line")
        assertEquals(23, st.chars)
        assertEquals(4, st.words)
        assertEquals(2, st.lines)
        assertEquals(0, TextChunker.stats("").lines)
    }
}
