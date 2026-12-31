package com.waveshare.app

import com.waveshare.app.util.TransferStatusFormat
import org.junit.Assert.assertEquals
import org.junit.Test

class TransferStatusFormatTest {

    @Test
    fun percentClampsAndHandlesUnknownTotal() {
        assertEquals(0, TransferStatusFormat.percent(0, 0))
        assertEquals(0, TransferStatusFormat.percent(10, -1))
        assertEquals(50, TransferStatusFormat.percent(5, 10))
        assertEquals(100, TransferStatusFormat.percent(20, 10))
        assertEquals(0, TransferStatusFormat.percent(-5, 10))
        assertEquals(33, TransferStatusFormat.percent(1, 3))
    }

    @Test
    fun speedUsesSizeUnitsPerSecond() {
        assertEquals("0 B/s", TransferStatusFormat.formatSpeed(0))
        assertEquals("512 B/s", TransferStatusFormat.formatSpeed(512))
        assertEquals("2.4 MB/s", TransferStatusFormat.formatSpeed((2.4 * 1024 * 1024).toLong()))
        assertEquals("1.0 GB/s", TransferStatusFormat.formatSpeed(1024L * 1024 * 1024))
        // Negative speed is treated as zero, never as an unknown "—".
        assertEquals("0 B/s", TransferStatusFormat.formatSpeed(-10))
    }

    @Test
    fun optionEtasRoundUpThroughSecondsMinutesAndHours() {
        assertEquals("남은 시간 10초", TransferStatusFormat.formatEta(10_000, 1000))
        // 10.1 s remaining rounds up to 11 s so the last second never reads 0초 while moving.
        assertEquals("남은 시간 11초", TransferStatusFormat.formatEta(10_100, 1000))
        assertEquals("남은 시간 1초", TransferStatusFormat.formatEta(1, 1000))
        assertEquals("남은 시간 1분", TransferStatusFormat.formatEta(60, 1))
        assertEquals("남은 시간 1분 5초", TransferStatusFormat.formatEta(65, 1))
        assertEquals("남은 시간 1시간", TransferStatusFormat.formatEta(3600, 1))
        assertEquals("남은 시간 1시간 3분", TransferStatusFormat.formatEta(3780, 1))
        assertEquals("남은 시간 0초", TransferStatusFormat.formatEta(0, 1000))
    }

    @Test
    fun etaIsUnknownWhenSpeedHasNotBeenMeasured() {
        assertEquals(TransferStatusFormat.ETA_UNKNOWN, TransferStatusFormat.formatEta(5000, 0))
        assertEquals(TransferStatusFormat.ETA_UNKNOWN, TransferStatusFormat.formatEta(5000, -1))
        assertEquals(TransferStatusFormat.ETA_UNKNOWN, TransferStatusFormat.formatEta(-1, 1000))
    }

    @Test
    fun progressLineShowsStatusPercentSpeedAndEta() {
        val line = TransferStatusFormat.progressLine(
            statusText = "수신 중: a.mp3",
            transferredBytes = 2202009, // 41% of 5 MB
            totalBytes = 5 * 1024 * 1024,
            speedBytesPerSec = 1024 * 1024
        )
        assertEquals("수신 중: a.mp3 · 41% · 1.0 MB/s · 남은 시간 3초", line)
    }

    @Test
    fun progressLineBeforeFirstSpeedSampleSaysCalculating() {
        val line = TransferStatusFormat.progressLine("전송 중: a.mp3", 0, 1024 * 1024, 0)
        assertEquals("전송 중: a.mp3 · 0% · 0 B/s · 남은 시간 계산 중", line)
    }
}
