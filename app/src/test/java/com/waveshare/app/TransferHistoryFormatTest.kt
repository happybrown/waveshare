package com.waveshare.app

import com.waveshare.app.storage.TransferHistoryCodec
import com.waveshare.app.storage.TransferHistoryFormat
import com.waveshare.app.storage.TransferRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferHistoryFormatTest {

    @Test
    fun sentRecordShowsArrowHumanSizePeerAndTime() {
        val record = TransferRecord(
            direction = "SEND",
            fileName = "film.mp4",
            bytes = 2L * 1024 * 1024 * 1024, // 2 GB
            peerName = "Galaxy Tab A6",
            timestampMs = 1L,
            success = true
        )
        assertEquals(
            "↑ film.mp4 · 2.0 GB · Galaxy Tab A6 · 01/01 01:20",
            TransferHistoryFormat.line(record, "01/01 01:20")
        )
    }

    @Test
    fun receivedRecordUsesDownArrowAndMegabyteUnits() {
        val record = TransferRecord(
            direction = "RECV",
            fileName = "note.txt",
            bytes = 1536L * 1024L, // 1.5 MB
            peerName = "연아 태블릿",
            timestampMs = 1L,
            success = true
        )
        assertEquals(
            "↓ note.txt · 1.5 MB · 연아 태블릿 · 12/31 23:59",
            TransferHistoryFormat.line(record, "12/31 23:59")
        )
    }

    @Test
    fun failedRecordShowsTheReason() {
        val record = TransferRecord(
            direction = "SEND",
            fileName = "a.apk",
            bytes = 900L,
            peerName = "Phone",
            timestampMs = 1L,
            success = false,
            detail = "상대방이 거절했습니다."
        )
        assertEquals(
            "↑ a.apk · 900 B · Phone · 실패 (상대방이 거절했습니다.) · 01/01 00:00",
            TransferHistoryFormat.line(record, "01/01 00:00")
        )
    }

    @Test
    fun failedRecordWithoutDetailStillSaysFailed() {
        val record = TransferRecord(
            direction = "SEND",
            fileName = "a.bin",
            bytes = 0L,
            peerName = "Phone",
            timestampMs = 1L,
            success = false
        )
        assertTrue(TransferHistoryFormat.line(record, "t").contains("· 실패 · t"))
    }

    @Test
    fun blankPeerFallsBackToNearbyDeviceLabel() {
        val record = TransferRecord(
            direction = "RECV",
            fileName = "x.jpg",
            bytes = 2048L,
            peerName = "   ",
            timestampMs = 1L,
            success = true
        )
        assertTrue(
            TransferHistoryFormat.line(record, "t").contains("2.0 KB · ${TransferHistoryFormat.FALLBACK_PEER} · t")
        )
    }

    @Test
    fun detailSurvivesCodecRoundTripAndStaysOptional() {
        val withDetail = TransferRecord("SEND", "a", 10L, "Phone", 5L, false, "검증 실패: a")
        val withoutDetail = TransferRecord("RECV", "b", 20L, "Tab", 6L, true)
        val decoded = TransferHistoryCodec.decode(TransferHistoryCodec.encode(listOf(withDetail, withoutDetail)))
        assertEquals(2, decoded.size)
        assertEquals("검증 실패: a", decoded[0].detail)
        assertNull(decoded[1].detail)
    }

    @Test
    fun oldRecordsWithoutDetailDecodeWithNullDetail() {
        val legacy = """[{"dir":"SEND","name":"old.txt","bytes":2048,"peer":"LAN","ts":1,"ok":false}]"""
        val decoded = TransferHistoryCodec.decode(legacy)
        assertEquals(1, decoded.size)
        assertNull(decoded.first().detail)
    }
}
