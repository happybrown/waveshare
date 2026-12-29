package com.waveshare.app

import com.waveshare.app.storage.TransferHistoryCodec
import com.waveshare.app.storage.TransferRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferHistoryCodecTest {

    @Test
    fun roundTripsAndCapsAtMaxRecords() {
        var list = emptyList<TransferRecord>()
        for (i in 1..60) {
            list = TransferHistoryCodec.prepend(
                list,
                TransferRecord(
                    direction = if (i % 2 == 0) "SEND" else "RECV",
                    fileName = "file_$i.mp3",
                    bytes = i * 1024L,
                    peerName = "Tab A6",
                    timestampMs = i.toLong(),
                    success = true
                )
            )
        }
        assertEquals(TransferHistoryCodec.MAX_RECORDS, list.size)
        assertEquals("file_60.mp3", list.first().fileName)

        val encoded = TransferHistoryCodec.encode(list)
        val decoded = TransferHistoryCodec.decode(encoded)
        assertEquals(TransferHistoryCodec.MAX_RECORDS, decoded.size)
        assertEquals("file_60.mp3", decoded.first().fileName)
        assertEquals(60 * 1024L, decoded.first().bytes)
    }

    @Test
    fun invalidJsonReturnsEmptyList() {
        assertTrue(TransferHistoryCodec.decode("{not-json").isEmpty())
        assertTrue(TransferHistoryCodec.decode(null).isEmpty())
    }
}
