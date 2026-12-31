package com.waveshare.app.util

/**
 * Pure formatting helpers for the live transfer line (speed, percent, remaining time).
 * Kept free of Android dependencies so the wording and rounding are unit-tested on the JVM.
 */
object TransferStatusFormat {

    const val ETA_UNKNOWN = "남은 시간 계산 중"

    /** Whole-percent progress, clamped to 0..100; 0 when the total is unknown. */
    fun percent(transferredBytes: Long, totalBytes: Long): Int {
        if (totalBytes <= 0L) return 0
        return ((transferredBytes.coerceAtLeast(0L) * 100L) / totalBytes).toInt().coerceIn(0, 100)
    }

    /** `2.4 MB/s`, `512 B/s` — uses the same units as file sizes. */
    fun formatSpeed(bytesPerSec: Long): String =
        "${FileMetadataFormat.formatSize(bytesPerSec.coerceAtLeast(0L))}/s"

    /** `남은 시간 12초`, `남은 시간 1분 5초`, `남은 시간 계산 중` when the speed is unknown. */
    fun formatEta(remainingBytes: Long, speedBytesPerSec: Long): String {
        if (speedBytesPerSec <= 0L || remainingBytes < 0L) return ETA_UNKNOWN
        // Round up so the last second does not read "0초" while bytes are still moving.
        val seconds = (remainingBytes + speedBytesPerSec - 1L) / speedBytesPerSec
        return "남은 시간 ${formatDuration(seconds)}"
    }

    /** `45초`, `2분`, `2분 5초`, `1시간`, `1시간 3분`. */
    fun formatDuration(totalSeconds: Long): String {
        val s = totalSeconds.coerceAtLeast(0L)
        return when {
            s < 60L -> "${s}초"
            s < 3600L -> {
                val m = s / 60L
                val sec = s % 60L
                if (sec == 0L) "${m}분" else "${m}분 ${sec}초"
            }
            else -> {
                val h = s / 3600L
                val m = (s % 3600L) / 60L
                if (m == 0L) "${h}시간" else "${h}시간 ${m}분"
            }
        }
    }

    /**
     * The one-line live status: `수신 중: a.mp3 · 42% · 3.2 MB/s · 남은 시간 1분 5초`.
     * Before the first speed sample the speed reads `0 B/s` and the ETA says it is being
     * calculated instead of showing a fake number.
     */
    fun progressLine(
        statusText: String,
        transferredBytes: Long,
        totalBytes: Long,
        speedBytesPerSec: Long
    ): String {
        val remaining = (totalBytes - transferredBytes).coerceAtLeast(0L)
        val eta = if (speedBytesPerSec > 0L) formatEta(remaining, speedBytesPerSec) else ETA_UNKNOWN
        return "$statusText · ${percent(transferredBytes, totalBytes)}% · " +
            "${formatSpeed(speedBytesPerSec)} · $eta"
    }
}
