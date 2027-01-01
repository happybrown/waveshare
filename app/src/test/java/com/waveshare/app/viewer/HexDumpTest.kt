package com.waveshare.app.viewer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HexDumpTest {

    @Test
    fun rowShowsOffsetHexAndAscii() {
        val data = byteArrayOf(0x48, 0x69, 0x00, 0x7F)
        val row = HexDump.row(0x10, data, 0, data.size, 1)
        assertEquals(0x10L, row.offset)
        assertEquals("48 69 00 7F", row.hex)
        assertEquals("Hi..", row.ascii)
    }

    @Test
    fun groupAddsExtraSpacesBetweenGroups() {
        val data = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val row = HexDump.row(0, data, 0, 4, 2)
        assertEquals("0102  0304", row.hex)
    }

    @Test
    fun offsetLabelIsEightHexDigits() {
        assertEquals("00001A00", HexDump.offsetLabel(0x1A00))
    }

    @Test
    fun parsePatternHandlesHexAndText() {
        assertArrayEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47), HexDump.parsePattern("89 50 4E 47", true))
        assertArrayEquals(byteArrayOf(0x89.toByte(), 0x50), HexDump.parsePattern("8950", true))
        assertNull(HexDump.parsePattern("8", true))
        assertNull(HexDump.parsePattern("zz", true))
        assertArrayEquals("hi".toByteArray(), HexDump.parsePattern("hi", false))
    }

    @Test
    fun findLocatesNeedleFromOffset() {
        val hay = byteArrayOf(1, 2, 3, 1, 2, 3)
        assertEquals(0, HexDump.find(hay, byteArrayOf(1, 2)))
        assertEquals(3, HexDump.find(hay, byteArrayOf(1, 2), 1))
        assertEquals(-1, HexDump.find(hay, byteArrayOf(9)))
        assertEquals(-1, HexDump.find(hay, byteArrayOf()))
    }
}
