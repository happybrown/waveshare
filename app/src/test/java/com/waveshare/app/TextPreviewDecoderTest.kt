package com.waveshare.app

import com.waveshare.app.util.TextPreviewDecoder
import java.io.ByteArrayInputStream
import java.nio.charset.Charset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextPreviewDecoderTest {

    @Test
    fun utf8KoreanTextDecodesAsUtf8() {
        val text = "연아 선생님, 오늘 환자는 몇 명이에요?"
        val decoded = TextPreviewDecoder.decode(text.toByteArray(Charsets.UTF_8))
        assertEquals(text, decoded.text)
        assertEquals("UTF-8", decoded.encoding)
        assertFalse(decoded.truncated)
    }

    @Test
    fun asciiIsUtf8() {
        val decoded = TextPreviewDecoder.decode("hello, world\n".toByteArray(Charsets.US_ASCII))
        assertEquals("hello, world\n", decoded.text)
        assertEquals("UTF-8", decoded.encoding)
    }

    @Test
    fun cp949KoreanTextFallsBackToLegacyKoreanCharset() {
        val text = "안녕하세요, 한글 문서 미리보기 테스트입니다."
        val bytes = text.toByteArray(Charset.forName("CP949"))
        // The CP949 bytes are not valid UTF-8, so the decoder must not emit U+FFFD noise.
        val decoded = TextPreviewDecoder.decode(bytes)
        assertEquals(text, decoded.text)
        assertTrue(decoded.encoding == "CP949" || decoded.encoding == "EUC-KR")
    }

    @Test
    fun utf8CutInsideMultibyteCharStillDecodesAsUtf8() {
        // 3-byte Hangul characters: cutting at 7 bytes leaves the last syllable incomplete.
        val text = "가나다라"
        val full = text.toByteArray(Charsets.UTF_8)
        val head = full.copyOf(7)
        val decoded = TextPreviewDecoder.decode(head, truncated = true)
        assertEquals("UTF-8", decoded.encoding)
        assertEquals("가나", decoded.text)
        assertTrue(decoded.truncated)
    }

    @Test
    fun readHeadReportsTruncationOnlyPastLimit() {
        val exact = ByteArray(10) { 'a'.code.toByte() }
        val exactHead = TextPreviewDecoder.readHead(ByteArrayInputStream(exact), limit = 10)
        assertFalse(exactHead.truncated)
        assertEquals(10, exactHead.bytes.size)

        val more = ByteArray(11) { 'a'.code.toByte() }
        val cutHead = TextPreviewDecoder.readHead(ByteArrayInputStream(more), limit = 10)
        assertTrue(cutHead.truncated)
        assertEquals(10, cutHead.bytes.size)
    }

    @Test
    fun readHeadReadsTheWholePreviewWindowFromAShortReadStream() {
        // An InputStream may return fewer bytes per read() than asked; the head must still
        // fill up to the limit instead of stopping at the first chunk.
        val data = ByteArray(5000) { (it % 26 + 'a'.code).toByte() }
        val trickle = object : java.io.InputStream() {
            var pos = 0
            override fun read(): Int = if (pos < data.size) data[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= data.size) return -1
                val n = minOf(len, 128, data.size - pos)
                System.arraycopy(data, pos, b, off, n)
                pos += n
                return n
            }
        }
        val head = TextPreviewDecoder.readHead(trickle, limit = 4096)
        assertTrue(head.truncated)
        assertEquals(4096, head.bytes.size)
    }

    @Test
    fun emptyInputDecodesToEmptyText() {
        val decoded = TextPreviewDecoder.decode(ByteArray(0))
        assertEquals("", decoded.text)
        assertFalse(decoded.truncated)
    }

    @Test
    fun utf8BomIsStripped() {
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "메모".toByteArray(Charsets.UTF_8)
        val decoded = TextPreviewDecoder.decode(bytes)
        assertEquals("메모", decoded.text)
        assertEquals("UTF-8", decoded.encoding)
    }
}
