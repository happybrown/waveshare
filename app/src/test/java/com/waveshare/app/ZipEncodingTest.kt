package com.waveshare.app

import com.waveshare.app.util.ZipEncoding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.text.Normalizer
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipEncodingTest {

    private fun buildZipBytes(entryNames: List<String>, charsetName: String): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos, Charset.forName(charsetName)).use { zos ->
            for (name in entryNames) {
                zos.putNextEntry(ZipEntry(name))
                zos.write("hello".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun detectsUtf8ZipCleanly() {
        val bytes = buildZipBytes(listOf("2025_보고서.hwp", "폴더/문서.pdf"), "UTF-8")
        val charset = ZipEncoding.detectCharset({ ByteArrayInputStream(bytes) })
        assertEquals("UTF-8", charset)
    }

    @Test
    fun detectsCp949KoreanZipInsteadOfGarbling() {
        val bytes = buildZipBytes(listOf("2025년 퇴직서류.hwp", "하위폴더/급여명세서.pdf"), "CP949")
        val charset = ZipEncoding.detectCharset({ ByteArrayInputStream(bytes) })
        assertEquals("CP949", charset)

        ZipEncoding.openZipStream(ByteArrayInputStream(bytes), charset).use { zip ->
            assertEquals("2025년 퇴직서류.hwp", ZipEncoding.normalizeEntryName(zip.nextEntry!!.name))
            assertEquals("하위폴더/급여명세서.pdf", ZipEncoding.normalizeEntryName(zip.nextEntry!!.name))
        }
    }

    @Test
    fun normalizesMacOsNfdHangulToNfc() {
        val nfd = Normalizer.normalize("한글파일명.hwp", Normalizer.Form.NFD)
        assertTrue(nfd != "한글파일명.hwp")
        assertEquals("한글파일명.hwp", ZipEncoding.normalizeEntryName(nfd))
    }

    @Test
    fun detectsReplacementCharacterAsGarbled() {
        assertTrue(ZipEncoding.looksGarbled("2025\uFFFD\uFFFD.hwp"))
        assertFalse(ZipEncoding.looksGarbled("2025년_정상파일.hwp"))
    }
}
