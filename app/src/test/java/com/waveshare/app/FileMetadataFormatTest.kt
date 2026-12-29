package com.waveshare.app

import com.waveshare.app.util.FileMetadataFormat
import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Test

class FileMetadataFormatTest {

    private val kst = TimeZone.getTimeZone("Asia/Seoul")

    private fun millisOf(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int = 0
    ): Long = Calendar.getInstance(kst).apply {
        clear()
        set(year, month - 1, day, hour, minute, second)
    }.timeInMillis

    @Test
    fun sameYearUsesMonthDayWithoutYear() {
        val now = millisOf(2026, 12, 29, 16, 0)
        val modified = millisOf(2026, 12, 14, 17, 12)
        assertEquals(
            "12월 14일 오후 5:12",
            FileMetadataFormat.formatModified(modified, now, "날짜 정보 없음", kst)
        )
    }

    @Test
    fun morningHourUsesZeroPaddedMinuteAndSingleDigitHour() {
        val now = millisOf(2026, 12, 29, 16, 0)
        assertEquals(
            "12월 15일 오전 7:39",
            FileMetadataFormat.formatModified(millisOf(2026, 12, 15, 7, 39), now, "-", kst)
        )
    }

    @Test
    fun previousYearIncludesYear() {
        val now = millisOf(2026, 12, 29, 16, 0)
        assertEquals(
            "2025년 4월 23일 오후 10:58",
            FileMetadataFormat.formatModified(millisOf(2025, 4, 23, 22, 58), now, "-", kst)
        )
    }

    @Test
    fun midnightAndNoonUseTwelveHourClock() {
        val now = millisOf(2026, 12, 29, 16, 0)
        assertEquals(
            "1월 1일 오전 12:05",
            FileMetadataFormat.formatModified(millisOf(2026, 1, 1, 0, 5), now, "-", kst)
        )
        assertEquals(
            "6월 3일 오후 12:00",
            FileMetadataFormat.formatModified(millisOf(2026, 6, 3, 12, 0), now, "-", kst)
        )
    }

    @Test
    fun missingOrNegativeEpochShowsNoneLabelNever1970() {
        val now = millisOf(2026, 12, 29, 16, 0)
        val none = "날짜 정보 없음"
        assertEquals(none, FileMetadataFormat.formatModified(0L, now, none, kst))
        assertEquals(none, FileMetadataFormat.formatModified(-1L, now, none, kst))
        assertEquals(none, FileMetadataFormat.formatFull(0L, none, kst))
        assertEquals(none, FileMetadataFormat.formatFull(-86_400_000L, none, kst))
    }

    @Test
    fun normalizeEpochConvertsSecondsButKeepsMillis() {
        // 1734567890 s == 1734567890000 ms (2024-12-19 UTC)
        assertEquals(1_734_567_890_000L, FileMetadataFormat.normalizeEpoch(1_734_567_890L))
        assertEquals(1_734_567_890_000L, FileMetadataFormat.normalizeEpoch(1_734_567_890_000L))
        assertEquals(0L, FileMetadataFormat.normalizeEpoch(0L))
        assertEquals(0L, FileMetadataFormat.normalizeEpoch(-1L))
        assertEquals(
            FileMetadataFormat.MILLIS_THRESHOLD,
            FileMetadataFormat.normalizeEpoch(FileMetadataFormat.MILLIS_THRESHOLD)
        )
        assertEquals(
            (FileMetadataFormat.MILLIS_THRESHOLD - 1) * 1000L,
            FileMetadataFormat.normalizeEpoch(FileMetadataFormat.MILLIS_THRESHOLD - 1)
        )
    }

    @Test
    fun mediaStoreSecondsNormalizeToSameTimestampAsMillis() {
        val expectedMs = millisOf(2026, 12, 14, 17, 12)
        val seconds = expectedMs / 1000L
        val now = millisOf(2026, 12, 29, 16, 0)
        assertEquals(
            "12월 14일 오후 5:12",
            FileMetadataFormat.formatModified(
                FileMetadataFormat.normalizeEpoch(seconds), now, "-", kst
            )
        )
    }

    @Test
    fun formatFullAlwaysIncludesYear() {
        assertEquals(
            "2026년 12월 14일 오후 5:12",
            FileMetadataFormat.formatFull(millisOf(2026, 12, 14, 17, 12), "-", kst)
        )
        assertEquals(
            "2025년 4월 23일 오전 12:00",
            FileMetadataFormat.formatFull(millisOf(2025, 4, 23, 0, 0), "-", kst)
        )
    }

    @Test
    fun folderChildCountLabel() {
        assertEquals("5개", FileMetadataFormat.formatChildCount(5))
        assertEquals("1개", FileMetadataFormat.formatChildCount(1))
        assertEquals("0개", FileMetadataFormat.formatChildCount(0))
        assertEquals("—", FileMetadataFormat.formatChildCount(null))
        assertEquals("—", FileMetadataFormat.formatChildCount(-1))
    }

    @Test
    fun fileSizeFormatting() {
        assertEquals("0 B", FileMetadataFormat.formatSize(0))
        assertEquals("120 B", FileMetadataFormat.formatSize(120))
        assertEquals("1023 B", FileMetadataFormat.formatSize(1023))
        assertEquals("1.0 KB", FileMetadataFormat.formatSize(1024))
        assertEquals("1.5 KB", FileMetadataFormat.formatSize(1536))
        assertEquals("842 KB", FileMetadataFormat.formatSize(842L * 1024))
        assertEquals("2.4 MB", FileMetadataFormat.formatSize(2_516_582L))
        assertEquals("10.0 MB", FileMetadataFormat.formatSize(10L * 1024 * 1024))
        assertEquals("100 MB", FileMetadataFormat.formatSize(100L * 1024 * 1024))
        assertEquals("1.5 GB", FileMetadataFormat.formatSize(1536L * 1024 * 1024))
        // 1048575 B is 1023.999 KB — must roll over to 1.0 MB instead of "1024 KB".
        assertEquals("1.0 MB", FileMetadataFormat.formatSize(1_048_575L))
        // Unknown size is never rendered as a fake 0 B.
        assertEquals("—", FileMetadataFormat.formatSize(-1L))
    }
}
