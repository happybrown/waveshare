package com.waveshare.app

import com.waveshare.app.util.ArchiveFormats
import com.waveshare.app.util.ArchiveItemInfo
import com.waveshare.app.util.ArchiveKind
import com.waveshare.app.util.ArchiveTree
import com.waveshare.app.util.TarReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveFormatsTest {

    @Test
    fun kindDetection() {
        assertEquals(ArchiveKind.ZIP, ArchiveFormats.kindOf("a.zip"))
        assertEquals(ArchiveKind.TAR, ArchiveFormats.kindOf("a.tar"))
        assertEquals(ArchiveKind.TAR_GZ, ArchiveFormats.kindOf("a.tar.gz"))
        assertEquals(ArchiveKind.TAR_GZ, ArchiveFormats.kindOf("a.tgz"))
        assertEquals(ArchiveKind.GZ, ArchiveFormats.kindOf("photo.jpg.gz"))
        assertEquals(ArchiveKind.NONE, ArchiveFormats.kindOf("a.txt"))
        assertEquals("photo.jpg", ArchiveFormats.gzipInnerName("photo.jpg.gz"))
    }

    @Test
    fun savedPercent() {
        assertEquals(75, ArchiveFormats.savedPercent(1000, 250))
        assertEquals(0, ArchiveFormats.savedPercent(1000, 1000))
        assertNull(ArchiveFormats.savedPercent(0, 0))
        assertNull(ArchiveFormats.savedPercent(1000, -1))
    }

    @Test
    fun selectionMatchingAndRelativePath() {
        val selected = setOf("docs", "a/b.txt")
        assertTrue(ArchiveFormats.matchesSelection("docs/x/y.txt", selected))
        assertTrue(ArchiveFormats.matchesSelection("a/b.txt", selected))
        assertFalse(ArchiveFormats.matchesSelection("docs2/x.txt", selected))
        assertEquals("b.txt", ArchiveFormats.extractRelativePath("a/b.txt", setOf("a/b.txt")))
        assertEquals("docs/x.txt", ArchiveFormats.extractRelativePath("docs/x.txt", selected))
        assertEquals("docs/x.txt", ArchiveFormats.extractRelativePath("docs/x.txt", null))
    }

    @Test
    fun treeSynthesizesFoldersAndAggregates() {
        val items = listOf(
            ArchiveItemInfo("docs/a.txt", false, 100, 40, 10),
            ArchiveItemInfo("docs/sub/b.txt", false, 200, 60, 20),
            ArchiveItemInfo("root.txt", false, 50, 50, 30),
            ArchiveItemInfo("../evil.txt", false, 1, 1, 0)
        )
        val root = ArchiveTree.children(items, "")
        assertEquals(listOf("docs", "root.txt"), root.map { it.name })
        val docs = root.first { it.isDirectory }
        assertEquals(300L, docs.size)
        assertEquals(100L, docs.compressedSize)
        assertEquals(2, docs.childCount)

        val inside = ArchiveTree.children(items, "docs/")
        assertEquals(listOf("sub", "a.txt"), inside.map { it.name })

        val found = ArchiveTree.children(items, "", query = "b.txt")
        assertEquals(listOf("docs/sub/b.txt"), found.map { it.path })
    }

    private fun tarEntry(name: String, data: ByteArray, type: Char = '0'): ByteArray {
        val header = ByteArray(512)
        fun put(offset: Int, text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            System.arraycopy(bytes, 0, header, offset, minOf(bytes.size, 100))
        }
        put(0, name)
        put(124, data.size.toString(8).padStart(11, '0'))
        put(136, (1700000000L).toString(8).padStart(11, '0'))
        header[156] = type.code.toByte()
        put(257, "ustar")
        val out = ByteArrayOutputStream()
        out.write(header)
        out.write(data)
        val pad = (512 - data.size % 512) % 512
        out.write(ByteArray(pad))
        return out.toByteArray()
    }

    @Test
    fun tarReaderReadsEntriesAndData() {
        val bytes = tarEntry("docs/", ByteArray(0), '5') +
            tarEntry("docs/hello.txt", "hello".toByteArray()) +
            tarEntry("big.bin", ByteArray(1500) { 7 }) +
            ByteArray(1024)
        val reader = TarReader(ByteArrayInputStream(bytes))

        val dir = reader.next()!!
        assertTrue(dir.isDirectory)
        assertEquals("docs/", dir.path)

        val hello = reader.next()!!
        assertEquals("docs/hello.txt", hello.path)
        assertEquals(5L, hello.size)
        assertEquals(1700000000000L, hello.modified)
        val buffer = ByteArray(64)
        val read = reader.read(buffer)
        assertEquals("hello", String(buffer, 0, read))

        val big = reader.next()!!
        assertEquals(1500L, big.size)
        var total = 0
        while (true) {
            val n = reader.read(buffer)
            if (n < 0) break
            total += n
        }
        assertEquals(1500, total)
        assertNull(reader.next())
    }

    @Test
    fun tarReaderSkipsUnreadEntry() {
        val bytes = tarEntry("a.txt", ByteArray(600) { 1 }) +
            tarEntry("b.txt", "b".toByteArray()) +
            ByteArray(1024)
        val reader = TarReader(ByteArrayInputStream(bytes))
        assertEquals("a.txt", reader.next()!!.path)
        // Do not read a.txt; next() must skip data + padding.
        assertEquals("b.txt", reader.next()!!.path)
    }
}
