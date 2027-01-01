package com.waveshare.app.ui.viewer

import java.util.Locale
import java.util.Random
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure rules for the v0.28.0 music (audio-only) player screen: clock formatting, transport
 * index math (linear / shuffle / repeat), speed steps, sleep timer countdown, deterministic
 * waveform generation and tag fallbacks. No Android types, so everything runs on the JVM in
 * unit tests.
 */
object AudioPlayerLogic {

    /** Number of rounded bars drawn by [WaveformSeekView]. */
    const val BAR_COUNT = 44

    /** The ±10 second utility buttons move this far. */
    const val SEEK_STEP_MS = 10_000L

    /** Music speed range (the capsule slider) and dialog presets. */
    const val SPEED_MIN = 0.75f
    const val SPEED_MAX = 2.0f
    const val SPEED_STEP = 0.05f
    val SPEED_OPTIONS = floatArrayOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

    /** Sleep timer modes: 0 = off, > 0 = minutes, -1 = stop after the current track ends. */
    const val SLEEP_OFF = 0
    const val SLEEP_TRACK_END = -1
    val SLEEP_OPTIONS_MINUTES = intArrayOf(0, 10, 20, 30, 60, -1)

    /** Shortest bar a waveform bar can have (fraction of the full bar height). */
    const val WAVE_MIN = 0.14f

    /** 33⅓ rpm would be too fast for a UI disc; one smooth revolution every 12 seconds. */
    const val LP_DEGREES_PER_SECOND = 30f

    enum class RepeatMode { OFF, ALL, ONE }

    // ---- transport ----

    /** OFF → ALL → ONE → OFF. */
    fun nextRepeat(mode: RepeatMode): RepeatMode = when (mode) {
        RepeatMode.OFF -> RepeatMode.ALL
        RepeatMode.ALL -> RepeatMode.ONE
        RepeatMode.ONE -> RepeatMode.OFF
    }

    /** Auto-advance when a track reaches its end. ONE repeats the same index; -1 stops. */
    fun nextIndex(
        current: Int,
        count: Int,
        shuffle: Boolean,
        repeat: RepeatMode,
        shuffleOrder: IntArray?
    ): Int {
        if (count <= 0 || current !in 0 until count) return -1
        if (repeat == RepeatMode.ONE) return current
        if (count == 1) return if (repeat == RepeatMode.ALL) 0 else -1
        return skipIndex(current, count, 1, shuffle, repeat, shuffleOrder)
    }

    /**
     * Manual prev/next ([direction] > 0 next, < 0 previous). Repeat ONE behaves like OFF here:
     * the listener asked for another track. With shuffle the position walks [shuffleOrder];
     * with Repeat ALL the ends wrap, otherwise -1 means "no track in that direction".
     */
    fun skipIndex(
        current: Int,
        count: Int,
        direction: Int,
        shuffle: Boolean,
        repeat: RepeatMode,
        shuffleOrder: IntArray?
    ): Int {
        if (count <= 0 || current !in 0 until count) return -1
        val dir = if (direction >= 0) 1 else -1
        if (count == 1) return if (repeat == RepeatMode.ALL || repeat == RepeatMode.ONE) 0 else -1
        if (shuffle && shuffleOrder != null && shuffleOrder.size == count) {
            val at = shuffleOrder.indexOf(current)
            if (at >= 0) {
                val next = at + dir
                return when {
                    next in 0 until count -> shuffleOrder[next]
                    repeat == RepeatMode.ALL -> shuffleOrder[if (next < 0) count - 1 else 0]
                    else -> -1
                }
            }
        }
        val next = current + dir
        return when {
            next in 0 until count -> next
            repeat == RepeatMode.ALL -> if (next < 0) count - 1 else 0
            else -> -1
        }
    }

    /**
     * Deterministic shuffle permutation starting with [start] (the track playing when shuffle
     * is switched on). Same seed → same order, which keeps it testable and stable.
     */
    fun buildShuffleOrder(count: Int, start: Int, seed: Long): IntArray {
        if (count <= 0) return IntArray(0)
        val first = start.coerceIn(0, count - 1)
        val rest = ArrayList<Int>(count - 1)
        for (i in 0 until count) if (i != first) rest.add(i)
        val rnd = Random(seed)
        for (i in rest.size - 1 downTo 1) {
            val j = rnd.nextInt(i + 1)
            val tmp = rest[i]
            rest[i] = rest[j]
            rest[j] = tmp
        }
        return IntArray(count) { if (it == 0) first else rest[it - 1] }
    }

    // ---- clock ----

    /** Elapsed time `m:ss` (or `h:mm:ss` from one hour on), milliseconds floored. */
    fun formatTime(ms: Long): String = clockText(ms.coerceAtLeast(0L) / 1000L)

    /** Remaining-time label like `-5:18`. Unknown duration (<= 0) shows `-0:00`. */
    fun formatRemaining(positionMs: Long, durationMs: Long): String {
        if (durationMs <= 0L) return "-0:00"
        val remaining = (durationMs - positionMs.coerceAtLeast(0L)).coerceAtLeast(0L)
        return "-" + formatTime(remaining)
    }

    /** Sleep timer countdown: seconds round up so `0:00` only appears at expiry. */
    fun formatCountdown(ms: Long): String {
        val totalSec = if (ms <= 0L) 0L else (ms + 999L) / 1000L
        return clockText(totalSec)
    }

    private fun clockText(totalSeconds: Long): String {
        val h = totalSeconds / 3600
        val m = (totalSeconds % 3600) / 60
        val s = totalSeconds % 60
        return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.ROOT, "%d:%02d", m, s)
    }

    // ---- seek ----

    fun progressFraction(positionMs: Long, durationMs: Long): Float {
        if (durationMs <= 0L) return 0f
        return (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    }

    fun positionForFraction(fraction: Float, durationMs: Long): Long {
        if (durationMs <= 0L) return 0L
        if (fraction.isNaN()) return 0L
        return (fraction.coerceIn(0f, 1f) * durationMs.toFloat()).toLong().coerceIn(0L, durationMs)
    }

    /** Target of ±10s buttons: clamped to `0..duration` when the duration is known. */
    fun seekTarget(positionMs: Long, deltaMs: Long, durationMs: Long): Long {
        val raw = positionMs + deltaMs
        return if (durationMs > 0L) raw.coerceIn(0L, durationMs) else raw.coerceAtLeast(0L)
    }

    /** Touch x inside the bar span → 0..1 (clamped). */
    fun fractionForX(x: Float, startX: Float, width: Float): Float {
        if (width <= 0f || x.isNaN()) return 0f
        return ((x - startX) / width).coerceIn(0f, 1f)
    }

    // ---- speed ----

    fun clampSpeed(speed: Float): Float {
        if (speed.isNaN()) return 1.0f
        return speed.coerceIn(SPEED_MIN, SPEED_MAX)
    }

    /** Snaps to 0.05× steps so the slider gives clean labels like `1.25×`. */
    fun snapSpeed(speed: Float): Float {
        val clamped = clampSpeed(speed)
        val steps = (clamped / SPEED_STEP).roundToInt()
        return clampSpeed(steps * SPEED_STEP)
    }

    /** `1×`, `1.25×`, `1.5×`, `2×` — trailing zeros trimmed. */
    fun formatSpeed(speed: Float): String {
        val v = clampSpeed(speed)
        val text = if (abs(v - Math.round(v)) < 0.001f) {
            Math.round(v).toString()
        } else {
            String.format(Locale.ROOT, "%.2f", v).trimEnd('0').trimEnd('.')
        }
        return text + "×"
    }

    fun speedFromSlider(fraction: Float): Float {
        if (fraction.isNaN()) return 1.0f
        val f = fraction.coerceIn(0f, 1f)
        return snapSpeed(SPEED_MIN + (SPEED_MAX - SPEED_MIN) * f)
    }

    fun sliderForSpeed(speed: Float): Float {
        val v = clampSpeed(speed)
        return ((v - SPEED_MIN) / (SPEED_MAX - SPEED_MIN)).coerceIn(0f, 1f)
    }

    // ---- sleep timer ----

    fun sleepDeadline(nowElapsedMs: Long, minutes: Int): Long =
        if (minutes > 0) nowElapsedMs + minutes * 60_000L else 0L

    fun sleepRemaining(deadlineElapsedMs: Long, nowElapsedMs: Long): Long =
        (deadlineElapsedMs - nowElapsedMs).coerceAtLeast(0L)

    fun sleepTimerActive(minutes: Int): Boolean = minutes != SLEEP_OFF

    // ---- waveform ----

    /** Stable 64-bit FNV-1a hash of the track key, used to seed its waveform. */
    fun waveformSeed(key: String): Long {
        var h = -3750763034362895579L // 0xCBF29CE484222325
        for (ch in key) {
            h = h xor ch.code.toLong()
            h *= 1099511628211L // 0x100000001B3
        }
        return h
    }

    /**
     * Deterministic pseudo-waveform (no file I/O, no OOM risk even for a 2 GB ZIP entry):
     * a slow envelope, a medium pulse and a little jitter, all derived from [seed].
     */
    fun buildWaveform(seed: Long, barCount: Int = BAR_COUNT): FloatArray {
        val n = barCount.coerceAtLeast(1)
        val rnd = Random(seed)
        val phase1 = rnd.nextFloat() * TWO_PI
        val phase2 = rnd.nextFloat() * TWO_PI
        val freq1 = 1.1f + rnd.nextFloat() * 1.5f
        val freq2 = 5.0f + rnd.nextFloat() * 4.0f
        val out = FloatArray(n)
        for (i in 0 until n) {
            val t = if (n == 1) 0.5f else i.toFloat() / (n - 1).toFloat()
            val slow = 0.5f + 0.5f * sin(phase1 + t * freq1 * PI_F)
            val pulse = 0.5f + 0.5f * sin(phase2 + t * freq2 * PI_F)
            val jitter = rnd.nextFloat() * 0.14f
            val value = 0.26f + 0.40f * slow + 0.24f * pulse + jitter
            out[i] = value.coerceIn(WAVE_MIN, 1f)
        }
        return out
    }

    /**
     * Turns raw amplitude samples (0..1) into [barCount] normalized bars: each bar takes the
     * peak of its chunk, the tallest bar reaches 1 and the square root lifts quiet parts.
     */
    fun normalizeWaveform(samples: FloatArray, barCount: Int = BAR_COUNT): FloatArray {
        if (barCount <= 0) return FloatArray(0)
        if (samples.isEmpty()) return FloatArray(barCount) { WAVE_MIN }
        val peaks = FloatArray(barCount)
        for (b in 0 until barCount) {
            val from = ((b.toLong() * samples.size) / barCount).toInt().coerceIn(0, samples.size - 1)
            val to = ((((b + 1).toLong() * samples.size) / barCount).toInt()).coerceAtLeast(from + 1).coerceAtMost(samples.size)
            var peak = 0f
            for (i in from until to) peak = max(peak, abs(samples[i]))
            peaks[b] = peak
        }
        val maxVal = peaks.maxOrNull() ?: 0f
        if (maxVal <= 0f) return FloatArray(barCount) { WAVE_MIN }
        return FloatArray(barCount) { b ->
            val scaled = sqrt((peaks[b] / maxVal).coerceIn(0f, 1f))
            (WAVE_MIN + (1f - WAVE_MIN) * scaled).coerceIn(WAVE_MIN, 1f)
        }
    }

    // ---- track metadata fallbacks ----

    data class TrackInfo(val title: String, val artist: String, val album: String?)

    /** `01. Queen - Bohemian Rhapsody.mp3` → `01. Queen - Bohemian Rhapsody`. */
    fun titleFromFileName(fileName: String): String {
        val trimmed = fileName.trim()
        if (trimmed.isEmpty()) return ""
        val dot = trimmed.lastIndexOf('.')
        return if (dot > 0) trimmed.substring(0, dot) else trimmed
    }

    /**
     * Prefers the embedded tags and falls back to the file/folder:
     * title → file name without extension, artist → [fallbackArtist], album → null (hidden).
     */
    fun resolveTrackInfo(
        fileName: String,
        fallbackArtist: String,
        metaTitle: String?,
        metaArtist: String?,
        metaAlbum: String?
    ): TrackInfo {
        val title = metaTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: titleFromFileName(fileName).ifBlank { fileName }
        val artist = metaArtist?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackArtist.trim()
        val album = metaAlbum?.trim()?.takeIf { it.isNotEmpty() }
        return TrackInfo(title, artist, album)
    }

    /** Immediate parent folder name of a filesystem path (`/Music/Queen/song.mp3` → `Queen`). */
    fun folderNameOfPath(path: String?): String? {
        if (path.isNullOrBlank()) return null
        val normalized = path.trim().trimEnd('/', '\\')
        val idx = max(normalized.lastIndexOf('/'), normalized.lastIndexOf('\\'))
        if (idx <= 0) return null
        val parent = normalized.substring(0, idx)
        val parentIdx = max(parent.lastIndexOf('/'), parent.lastIndexOf('\\'))
        return parent.substring(parentIdx + 1).takeIf { it.isNotBlank() }
    }

    /**
     * Archive name from a SAF/document `lastPathSegment` such as `primary:Download/Album.zip`
     * → `Album`. Returns null when there is nothing usable.
     */
    fun archiveDisplayName(lastPathSegment: String?): String? {
        val raw = lastPathSegment?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val decoded = raw.substringAfterLast('/').substringAfterLast(':').trim()
        if (decoded.isEmpty()) return null
        return titleFromFileName(decoded).ifBlank { decoded }
    }

    /**
     * The bold source label under "재생 중" on the top bar: archive name for ZIP entries
     * ([zipFallback] when the archive name is unknown), folder name for local files, and
     * [fallback] for content URIs with no visible folder.
     */
    fun sourceLabel(
        zipEntry: String?,
        archiveName: String?,
        filePath: String?,
        zipFallback: String,
        fallback: String
    ): String {
        if (!zipEntry.isNullOrBlank()) {
            return archiveName?.trim()?.takeIf { it.isNotEmpty() } ?: zipFallback
        }
        val folder = folderNameOfPath(filePath)
        return folder?.takeIf { it.isNotBlank() } ?: fallback
    }

    private const val TWO_PI = 6.2831855f
    private const val PI_F = 3.1415927f
}
