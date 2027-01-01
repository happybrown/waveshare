package com.waveshare.app.viewer

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeReadTest {

    @Test
    fun readTextLimitedReadsEverythingUnderTheCap() {
        val res = SafeRead.readTextLimited(ByteArrayInputStream("안녕 hello".toByteArray()), 100)
        assertEquals("안녕 hello", res.text)
        assertEquals("안녕 hello".toByteArray().size, res.bytes)
        assertFalse(res.truncated)
    }

    @Test
    fun exactLimitIsNotTruncated() {
        val bytes = "12345".toByteArray()
        val res = SafeRead.readTextLimited(ByteArrayInputStream(bytes), bytes.size)
        assertEquals("12345", res.text)
        assertFalse(res.truncated)
    }

    @Test
    fun overLimitIsTruncatedToTheCap() {
        val res = SafeRead.readTextLimited(ByteArrayInputStream("0123456789".toByteArray()), 4)
        assertEquals("0123", res.text)
        assertEquals(4, res.bytes)
        assertTrue(res.truncated)
    }

    @Test
    fun emptyStreamReadsEmptyWithoutTruncation() {
        val res = SafeRead.readTextLimited(ByteArrayInputStream(ByteArray(0)), 10)
        assertEquals("", res.text)
        assertEquals(0, res.bytes)
        assertFalse(res.truncated)
    }

    @Test
    fun byteBudgetRejectsOverflowWithoutConsuming() {
        val budget = SafeRead.ByteBudget(100)
        assertTrue(budget.canConsume(60))
        budget.consume(60)
        assertEquals(60L, budget.used)
        assertTrue(budget.canConsume(40))
        assertFalse(budget.canConsume(41))
        assertEquals(60L, budget.used)
    }

    @Test
    fun capTextKeepsShortTextAndMarksCutText() {
        assertEquals("abc", SafeRead.capText("abc", 10))
        val capped = SafeRead.capText("0123456789", 4)
        assertEquals("0123" + SafeRead.TRUNCATION_NOTICE, capped)
        assertEquals(SafeRead.TRUNCATION_NOTICE.trim(), SafeRead.capText("0123456789", 0))
    }
}
