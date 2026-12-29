package com.waveshare.app.util

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Pure formatting helpers for file-manager row metadata: exact Korean
 * timestamps, file sizes and folder child counts. Kept free of Android
 * dependencies so every rule can be unit-tested on the JVM.
 */
object FileMetadataFormat {

    /** Placeholder shown when a value is genuinely unknown (never a fake 0 B / 1970 date). */
    const val UNKNOWN = "—"

    /**
     * Epoch values at or above this are already milliseconds. The same instant in
     * seconds (≈ year 2286) is `10000000000`, while in milliseconds it is 1970-04-26.
     * MediaStore's `DATE_MODIFIED` is seconds; `File.lastModified()`,
     * `DocumentFile.lastModified()` and `ZipEntry.time` are milliseconds.
     */
    const val MILLIS_THRESHOLD = 10_000_000_000L

    /**
     * Normalises any raw epoch timestamp to milliseconds.
     *
     * - `<= 0` (missing / unknown, e.g. `ZipEntry.time == -1`) becomes `0`
     * - values already in milliseconds (>= [MILLIS_THRESHOLD]) are kept as-is
     * - smaller positive values are treated as seconds and multiplied by 1000
     */
    fun normalizeEpoch(raw: Long): Long = when {
        raw <= 0L -> 0L
        raw >= MILLIS_THRESHOLD -> raw
        else -> raw * 1000L
    }

    /**
     * Exact Korean timestamp in the My Files style:
     * - same calendar year as [nowMillis] → `12월 14일 오후 5:12`
     * - another year → `2025년 4월 23일 오후 10:58`
     *
     * Returns [noneLabel] for missing/zero timestamps so epochs never render as
     * `1970년 1월 1일`. Callers should pass an already-normalised (ms) value.
     */
    fun formatModified(
        millis: Long,
        nowMillis: Long,
        noneLabel: String,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        if (millis <= 0L) return noneLabel
        return format(millis, nowMillis, timeZone, alwaysYear = false)
    }

    /** Full absolute Korean timestamp (always includes the year) for info dialogs. */
    fun formatFull(
        millis: Long,
        noneLabel: String,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        if (millis <= 0L) return noneLabel
        return format(millis, millis, timeZone, alwaysYear = true)
    }

    private fun format(
        millis: Long,
        nowMillis: Long,
        timeZone: TimeZone,
        alwaysYear: Boolean
    ): String {
        val then = Calendar.getInstance(timeZone, Locale.KOREAN).apply { timeInMillis = millis }
        val now = Calendar.getInstance(timeZone, Locale.KOREAN).apply {
            timeInMillis = if (nowMillis > 0L) nowMillis else millis
        }
        val sameYear = then.get(Calendar.YEAR) == now.get(Calendar.YEAR)
        val hour24 = then.get(Calendar.HOUR_OF_DAY)
        val ampm = if (hour24 < 12) "오전" else "오후"
        val hour12 = when (val h = hour24 % 12) {
            0 -> 12
            else -> h
        }
        val minute = then.get(Calendar.MINUTE).toString().padStart(2, '0')
        val monthDay = "${then.get(Calendar.MONTH) + 1}월 ${then.get(Calendar.DAY_OF_MONTH)}일"
        val yearPrefix = if (alwaysYear || !sameYear) "${then.get(Calendar.YEAR)}년 " else ""
        return "$yearPrefix$monthDay $ampm $hour12:$minute"
    }

    /**
     * Row size label: `120 B`, `842 KB`, `2.4 MB`, `1.2 GB`.
     * Values under 100 of a unit keep one decimal; 100 and above drop it.
     * Negative values mean "unknown" and render as [UNKNOWN] — never `0 B`.
     */
    fun formatSize(bytes: Long): String {
        if (bytes < 0L) return UNKNOWN
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = -1
        while (value >= 1024.0 && unit < units.size - 1) {
            value /= 1024.0
            unit++
        }
        // 1023.7 KB would round to "1024 KB"; roll it over to the next unit instead.
        if (value >= 1023.5 && unit < units.size - 1) {
            value /= 1024.0
            unit++
        }
        val text = if (value >= 100.0) String.format(Locale.US, "%.0f", value)
        else String.format(Locale.US, "%.1f", value)
        return "$text ${units[unit]}"
    }

    /** Folder direct-child count label: `5개`, `1개`, `0개`, or [UNKNOWN] when not resolved yet. */
    fun formatChildCount(count: Int?): String =
        if (count == null || count < 0) UNKNOWN else "${count}개"
}
