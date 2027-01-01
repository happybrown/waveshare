package com.waveshare.app.update

/**
 * Pure arithmetic behind the update sheet's progress bar (UpdateSheet), kept out of the view
 * so every edge can be unit-tested.
 *
 * The sheet draws [percentOf]'s answer directly: a number fills the bar and shows `42%` beside
 * it; null (the whole size is not known) means there is nothing to fill yet, so the bar spins
 * as an indeterminate indicator with no number.
 */
internal object UpdateProgress {

    /**
     * How far [read] of [total] bytes is, 0..100, or null when [total] is unknown (<= 0) and
     * the bar should stay indeterminate instead of showing a made-up 0 %.
     *
     * Whole-number division truncates, so the bar only reaches 100 % when every byte is in:
     * a byte past [total] (a strange report) clamps to 100 and a negative [read] clamps to 0,
     * so the bar can never draw outside its track.
     */
    fun percentOf(read: Long, total: Long): Int? {
        if (total <= 0L) return null
        if (read <= 0L) return 0
        if (read >= total) return 100
        // real file sizes are far below Long.MAX / 100; the split only stops an absurd
        // [total] from overflowing read * 100.
        return if (total <= Long.MAX_VALUE / 100L) {
            ((read * 100L) / total).toInt().coerceIn(0, 100)
        } else {
            ((read.toDouble() * 100.0) / total.toDouble()).toInt().coerceIn(0, 100)
        }
    }

    /** "42%" for a known [percent]; empty when unknown (indeterminate: no number shown). */
    fun label(percent: Int?): String =
        if (percent == null) "" else "${percent.coerceIn(0, 100)}%"
}
