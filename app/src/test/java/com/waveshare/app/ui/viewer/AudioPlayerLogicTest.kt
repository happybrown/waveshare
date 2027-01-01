package com.waveshare.app.ui.viewer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioPlayerLogicTest {

    // ---- clock ----

    @Test
    fun formatTimeCoversSecondsMinutesAndHours() {
        assertEquals("0:00", AudioPlayerLogic.formatTime(0L))
        assertEquals("0:36", AudioPlayerLogic.formatTime(36_000L))
        assertEquals("5:18", AudioPlayerLogic.formatTime(318_000L))
        assertEquals("1:01:01", AudioPlayerLogic.formatTime(3_661_000L))
    }

    @Test
    fun formatTimeFloorsMillisecondsAndClampsNegative() {
        assertEquals("0:36", AudioPlayerLogic.formatTime(36_999L))
        assertEquals("0:00", AudioPlayerLogic.formatTime(-5_000L))
    }

    @Test
    fun formatRemainingShowsLeadingMinus() {
        // 0:36 played of 5:54 → -5:18, as in the reference screenshot.
        assertEquals("-5:18", AudioPlayerLogic.formatRemaining(36_000L, 354_000L))
        assertEquals("-0:00", AudioPlayerLogic.formatRemaining(354_000L, 354_000L))
    }

    @Test
    fun formatRemainingClampsPastEndAndUnknownDuration() {
        assertEquals("-0:00", AudioPlayerLogic.formatRemaining(400_000L, 354_000L))
        assertEquals("-0:00", AudioPlayerLogic.formatRemaining(10_000L, 0L))
        assertEquals("-0:00", AudioPlayerLogic.formatRemaining(10_000L, -1L))
    }

    @Test
    fun formatRemainingHandlesNegativePosition() {
        assertEquals("-5:18", AudioPlayerLogic.formatRemaining(-4_000L, 318_000L))
    }

    @Test
    fun formatCountdownRoundsUpSoZeroOnlyAtExpiry() {
        assertEquals("0:00", AudioPlayerLogic.formatCountdown(0L))
        assertEquals("0:00", AudioPlayerLogic.formatCountdown(-100L))
        assertEquals("0:01", AudioPlayerLogic.formatCountdown(1L))
        assertEquals("0:01", AudioPlayerLogic.formatCountdown(999L))
        assertEquals("1:30", AudioPlayerLogic.formatCountdown(90_000L))
        assertEquals("1:00:00", AudioPlayerLogic.formatCountdown(3_600_000L))
    }

    // ---- repeat / index navigation ----

    @Test
    fun repeatCyclesOffAllOne() {
        val all = AudioPlayerLogic.nextRepeat(AudioPlayerLogic.RepeatMode.OFF)
        assertEquals(AudioPlayerLogic.RepeatMode.ALL, all)
        val one = AudioPlayerLogic.nextRepeat(all)
        assertEquals(AudioPlayerLogic.RepeatMode.ONE, one)
        assertEquals(AudioPlayerLogic.RepeatMode.OFF, AudioPlayerLogic.nextRepeat(one))
    }

    @Test
    fun nextIndexLinearMovesForwardAndStopsAtEndWithoutRepeat() {
        assertEquals(3, AudioPlayerLogic.nextIndex(2, 5, false, AudioPlayerLogic.RepeatMode.OFF, null))
        assertEquals(-1, AudioPlayerLogic.nextIndex(4, 5, false, AudioPlayerLogic.RepeatMode.OFF, null))
    }

    @Test
    fun nextIndexLinearWrapsWithRepeatAll() {
        assertEquals(0, AudioPlayerLogic.nextIndex(4, 5, false, AudioPlayerLogic.RepeatMode.ALL, null))
    }

    @Test
    fun nextIndexRepeatOneStaysOnTheSameTrack() {
        assertEquals(2, AudioPlayerLogic.nextIndex(2, 5, false, AudioPlayerLogic.RepeatMode.ONE, null))
        // Shuffle does not change repeat-one.
        assertEquals(2, AudioPlayerLogic.nextIndex(2, 5, true, AudioPlayerLogic.RepeatMode.ONE, intArrayOf(2, 0, 1)))
    }

    @Test
    fun nextIndexSingleTrackAndInvalidInputs() {
        assertEquals(-1, AudioPlayerLogic.nextIndex(0, 1, false, AudioPlayerLogic.RepeatMode.OFF, null))
        assertEquals(0, AudioPlayerLogic.nextIndex(0, 1, false, AudioPlayerLogic.RepeatMode.ALL, null))
        assertEquals(0, AudioPlayerLogic.nextIndex(0, 1, false, AudioPlayerLogic.RepeatMode.ONE, null))
        assertEquals(-1, AudioPlayerLogic.nextIndex(0, 0, false, AudioPlayerLogic.RepeatMode.ALL, null))
        assertEquals(-1, AudioPlayerLogic.nextIndex(9, 5, false, AudioPlayerLogic.RepeatMode.ALL, null))
    }

    @Test
    fun skipIndexWalksBothDirectionsLinearly() {
        val off = AudioPlayerLogic.RepeatMode.OFF
        assertEquals(3, AudioPlayerLogic.skipIndex(2, 5, 1, false, off, null))
        assertEquals(1, AudioPlayerLogic.skipIndex(2, 5, -1, false, off, null))
        assertEquals(-1, AudioPlayerLogic.skipIndex(4, 5, 1, false, off, null))
        assertEquals(-1, AudioPlayerLogic.skipIndex(0, 5, -1, false, off, null))
        // direction 0 counts as forward
        assertEquals(3, AudioPlayerLogic.skipIndex(2, 5, 0, false, off, null))
    }

    @Test
    fun skipIndexWrapsBothWaysWithRepeatAll() {
        val all = AudioPlayerLogic.RepeatMode.ALL
        assertEquals(0, AudioPlayerLogic.skipIndex(4, 5, 1, false, all, null))
        assertEquals(4, AudioPlayerLogic.skipIndex(0, 5, -1, false, all, null))
    }

    @Test
    fun skipIndexTreatsRepeatOneLikeNoWrapForManualSkips() {
        val one = AudioPlayerLogic.RepeatMode.ONE
        assertEquals(3, AudioPlayerLogic.skipIndex(2, 5, 1, false, one, null))
        assertEquals(-1, AudioPlayerLogic.skipIndex(4, 5, 1, false, one, null))
        assertEquals(-1, AudioPlayerLogic.skipIndex(0, 5, -1, false, one, null))
    }

    @Test
    fun skipIndexSingleTrackAndInvalidInputs() {
        assertEquals(-1, AudioPlayerLogic.skipIndex(0, 1, 1, false, AudioPlayerLogic.RepeatMode.OFF, null))
        assertEquals(0, AudioPlayerLogic.skipIndex(0, 1, 1, false, AudioPlayerLogic.RepeatMode.ALL, null))
        assertEquals(0, AudioPlayerLogic.skipIndex(0, 1, -1, false, AudioPlayerLogic.RepeatMode.ONE, null))
        assertEquals(-1, AudioPlayerLogic.skipIndex(0, 0, 1, false, AudioPlayerLogic.RepeatMode.ALL, null))
        assertEquals(-1, AudioPlayerLogic.skipIndex(-1, 5, 1, false, AudioPlayerLogic.RepeatMode.ALL, null))
    }

    @Test
    fun skipIndexShuffleFollowsTheOrderAndWrapsOnlyWithRepeatAll() {
        val order = intArrayOf(2, 1, 3, 0) // current track 2 sits at order[0]
        val off = AudioPlayerLogic.RepeatMode.OFF
        val all = AudioPlayerLogic.RepeatMode.ALL
        assertEquals(1, AudioPlayerLogic.skipIndex(2, 4, 1, true, off, order))
        assertEquals(3, AudioPlayerLogic.skipIndex(1, 4, 1, true, off, order))
        assertEquals(2, AudioPlayerLogic.skipIndex(1, 4, -1, true, off, order))
        assertEquals(-1, AudioPlayerLogic.skipIndex(0, 4, 1, true, off, order))
        assertEquals(-1, AudioPlayerLogic.skipIndex(2, 4, -1, true, off, order))
        assertEquals(2, AudioPlayerLogic.skipIndex(0, 4, 1, true, all, order))
        assertEquals(0, AudioPlayerLogic.skipIndex(2, 4, -1, true, all, order))
    }

    @Test
    fun skipIndexFallsBackToLinearWhenShuffleOrderIsUnusable() {
        val off = AudioPlayerLogic.RepeatMode.OFF
        assertEquals(3, AudioPlayerLogic.skipIndex(2, 5, 1, true, off, null))
        // Wrong size order is ignored.
        assertEquals(3, AudioPlayerLogic.skipIndex(2, 5, 1, true, off, intArrayOf(1, 0)))
        // Current index missing from the order also falls back to linear.
        assertEquals(3, AudioPlayerLogic.skipIndex(2, 5, 1, true, off, intArrayOf(0, 1, 3, 4, 0)))
    }

    // ---- shuffle order ----

    @Test
    fun buildShuffleOrderStartsWithCurrentAndContainsEveryTrackOnce() {
        val order = AudioPlayerLogic.buildShuffleOrder(8, 3, 42L)
        assertEquals(8, order.size)
        assertEquals(3, order[0])
        assertEquals((0 until 8).toList(), order.toList().sorted())
        assertEquals(8, order.toSet().size)
    }

    @Test
    fun buildShuffleOrderIsDeterministicForTheSameSeed() {
        val a = AudioPlayerLogic.buildShuffleOrder(10, 4, 12345L)
        val b = AudioPlayerLogic.buildShuffleOrder(10, 4, 12345L)
        assertArrayEquals(a, b)
        // A different seed changes the order (the first element is pinned, the rest is shuffled).
        val c = AudioPlayerLogic.buildShuffleOrder(10, 4, 54321L)
        assertNotEquals(a.toList(), c.toList())
    }

    @Test
    fun buildShuffleOrderEdgeCases() {
        assertArrayEquals(IntArray(0), AudioPlayerLogic.buildShuffleOrder(0, 0, 1L))
        assertArrayEquals(intArrayOf(0), AudioPlayerLogic.buildShuffleOrder(1, 0, 1L))
        // Out-of-range start is clamped into the queue.
        val clamped = AudioPlayerLogic.buildShuffleOrder(4, 99, 7L)
        assertEquals(3, clamped[0])
        assertEquals(listOf(0, 1, 2, 3), clamped.toList().sorted())
        val negative = AudioPlayerLogic.buildShuffleOrder(4, -5, 7L)
        assertEquals(0, negative[0])
    }

    // ---- progress / seek ----

    @Test
    fun progressFractionNormalizesAndClamps() {
        assertEquals(0f, AudioPlayerLogic.progressFraction(0L, 100_000L), 0f)
        assertEquals(0.5f, AudioPlayerLogic.progressFraction(50_000L, 100_000L), 0.0001f)
        assertEquals(1f, AudioPlayerLogic.progressFraction(120_000L, 100_000L), 0f)
        assertEquals(0f, AudioPlayerLogic.progressFraction(50_000L, 0L), 0f)
        assertEquals(0f, AudioPlayerLogic.progressFraction(-10L, 100L), 0f)
    }

    @Test
    fun positionForFractionClampsAndHandlesUnknownDuration() {
        assertEquals(50_000L, AudioPlayerLogic.positionForFraction(0.5f, 100_000L))
        assertEquals(100_000L, AudioPlayerLogic.positionForFraction(1.7f, 100_000L))
        assertEquals(0L, AudioPlayerLogic.positionForFraction(-0.2f, 100_000L))
        assertEquals(0L, AudioPlayerLogic.positionForFraction(0.5f, 0L))
        assertEquals(0L, AudioPlayerLogic.positionForFraction(Float.NaN, 100_000L))
    }

    @Test
    fun seekTargetClampsToKnownDurationAndToZeroOtherwise() {
        assertEquals(46_000L, AudioPlayerLogic.seekTarget(36_000L, 10_000L, 354_000L))
        assertEquals(26_000L, AudioPlayerLogic.seekTarget(36_000L, -10_000L, 354_000L))
        assertEquals(0L, AudioPlayerLogic.seekTarget(4_000L, -10_000L, 354_000L))
        assertEquals(354_000L, AudioPlayerLogic.seekTarget(350_000L, 10_000L, 354_000L))
        // Unknown duration: only the lower bound is enforced.
        assertEquals(0L, AudioPlayerLogic.seekTarget(1_000L, -10_000L, 0L))
        assertEquals(11_000L, AudioPlayerLogic.seekTarget(1_000L, 10_000L, 0L))
    }

    @Test
    fun fractionForXTracksInsideTheBarSpan() {
        assertEquals(0f, AudioPlayerLogic.fractionForX(20f, 20f, 200f), 0f)
        assertEquals(0.5f, AudioPlayerLogic.fractionForX(120f, 20f, 200f), 0.0001f)
        assertEquals(1f, AudioPlayerLogic.fractionForX(300f, 20f, 200f), 0f)
        assertEquals(0f, AudioPlayerLogic.fractionForX(5f, 20f, 200f), 0f)
        assertEquals(0f, AudioPlayerLogic.fractionForX(50f, 20f, 0f), 0f)
        assertEquals(0f, AudioPlayerLogic.fractionForX(Float.NaN, 20f, 200f), 0f)
    }

    // ---- speed ----

    @Test
    fun clampSpeedBoundsAndHandlesNaN() {
        assertEquals(0.75f, AudioPlayerLogic.clampSpeed(0.1f), 0f)
        assertEquals(2.0f, AudioPlayerLogic.clampSpeed(5f), 0f)
        assertEquals(1.25f, AudioPlayerLogic.clampSpeed(1.25f), 0f)
        assertEquals(1.0f, AudioPlayerLogic.clampSpeed(Float.NaN), 0f)
    }

    @Test
    fun snapSpeedRoundsToFiveHundredths() {
        assertEquals(1.4f, AudioPlayerLogic.snapSpeed(1.375f), 0.0001f)
        assertEquals(1.25f, AudioPlayerLogic.snapSpeed(1.26f), 0.0001f)
        assertEquals(2.0f, AudioPlayerLogic.snapSpeed(9f), 0.0001f)
        assertEquals(0.75f, AudioPlayerLogic.snapSpeed(0.1f), 0.0001f)
    }

    @Test
    fun formatSpeedTrimsTrailingZeros() {
        assertEquals("1×", AudioPlayerLogic.formatSpeed(1.0f))
        assertEquals("2×", AudioPlayerLogic.formatSpeed(2.0f))
        assertEquals("0.75×", AudioPlayerLogic.formatSpeed(0.75f))
        assertEquals("1.25×", AudioPlayerLogic.formatSpeed(1.25f))
        assertEquals("1.5×", AudioPlayerLogic.formatSpeed(1.5f))
        assertEquals("1.4×", AudioPlayerLogic.formatSpeed(1.4f))
        // Out-of-range input clamps before formatting.
        assertEquals("2×", AudioPlayerLogic.formatSpeed(4f))
    }

    @Test
    fun speedSliderMappingIsBoundedAndInvertible() {
        assertEquals(0.75f, AudioPlayerLogic.speedFromSlider(0f), 0.0001f)
        assertEquals(2.0f, AudioPlayerLogic.speedFromSlider(1f), 0.0001f)
        assertEquals(0.75f, AudioPlayerLogic.speedFromSlider(-1f), 0.0001f)
        assertEquals(2.0f, AudioPlayerLogic.speedFromSlider(2f), 0.0001f)
        assertEquals(0f, AudioPlayerLogic.sliderForSpeed(0.75f), 0.0001f)
        assertEquals(1f, AudioPlayerLogic.sliderForSpeed(2.0f), 0.0001f)
        assertEquals(0.2f, AudioPlayerLogic.sliderForSpeed(1.0f), 0.0001f)
        // Round trip through the slider keeps every preset.
        for (preset in AudioPlayerLogic.SPEED_OPTIONS) {
            val back = AudioPlayerLogic.speedFromSlider(AudioPlayerLogic.sliderForSpeed(preset))
            assertEquals(preset, back, 0.0001f)
        }
    }

    @Test
    fun speedOptionsMatchTheDesignList() {
        assertArrayEquals(
            floatArrayOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f),
            AudioPlayerLogic.SPEED_OPTIONS,
            0f
        )
    }

    // ---- sleep timer ----

    @Test
    fun sleepDeadlineAndRemaining() {
        assertEquals(0L, AudioPlayerLogic.sleepDeadline(1_000L, 0))
        assertEquals(0L, AudioPlayerLogic.sleepDeadline(1_000L, -1))
        assertEquals(1_000L + 10 * 60_000L, AudioPlayerLogic.sleepDeadline(1_000L, 10))
        assertEquals(10 * 60_000L, AudioPlayerLogic.sleepRemaining(1_000L + 10 * 60_000L, 1_000L))
        assertEquals(0L, AudioPlayerLogic.sleepRemaining(1_000L, 5_000L))
    }

    @Test
    fun sleepTimerActiveCoversMinutesAndTrackEnd() {
        assertFalse(AudioPlayerLogic.sleepTimerActive(AudioPlayerLogic.SLEEP_OFF))
        assertTrue(AudioPlayerLogic.sleepTimerActive(10))
        assertTrue(AudioPlayerLogic.sleepTimerActive(AudioPlayerLogic.SLEEP_TRACK_END))
        assertEquals(
            listOf(0, 10, 20, 30, 60, -1),
            AudioPlayerLogic.SLEEP_OPTIONS_MINUTES.toList()
        )
    }

    // ---- waveform ----

    @Test
    fun waveformSeedIsStableAndDistinguishesKeys() {
        assertEquals(AudioPlayerLogic.waveformSeed("Queen - Bohemian Rhapsody.mp3"), AudioPlayerLogic.waveformSeed("Queen - Bohemian Rhapsody.mp3"))
        assertNotEquals(AudioPlayerLogic.waveformSeed("track-a.mp3"), AudioPlayerLogic.waveformSeed("track-b.mp3"))
        assertNotEquals(AudioPlayerLogic.waveformSeed("a"), AudioPlayerLogic.waveformSeed("a "))
    }

    @Test
    fun buildWaveformIsDeterministicAndBounded() {
        val seed = AudioPlayerLogic.waveformSeed("album/track.flac|12345")
        val a = AudioPlayerLogic.buildWaveform(seed)
        val b = AudioPlayerLogic.buildWaveform(seed)
        assertEquals(AudioPlayerLogic.BAR_COUNT, a.size)
        assertArrayEquals(a, b, 0f)
        for (v in a) {
            assertTrue("amp $v too small", v >= AudioPlayerLogic.WAVE_MIN)
            assertTrue("amp $v too large", v <= 1f)
        }
        // The shape is not flat.
        val min = a.minOrNull() ?: 0f
        val max = a.maxOrNull() ?: 0f
        assertTrue("waveform is flat", max - min > 0.15f)
    }

    @Test
    fun buildWaveformDiffersBetweenSeedsAndRespectsCustomBarCount() {
        val a = AudioPlayerLogic.buildWaveform(1L)
        val b = AudioPlayerLogic.buildWaveform(2L)
        assertFalse(a.contentEquals(b))
        assertEquals(12, AudioPlayerLogic.buildWaveform(3L, 12).size)
        // Degenerate counts still produce a drawable bar.
        assertEquals(1, AudioPlayerLogic.buildWaveform(3L, 0).size)
    }

    @Test
    fun normalizeWaveformPeaksAtOneAndKeepsFloor() {
        val samples = floatArrayOf(0.1f, 0.2f, 0.4f, 0.8f, 0.2f, 0.05f, 0.0f, 0.6f)
        val bars = AudioPlayerLogic.normalizeWaveform(samples, 4)
        assertEquals(4, bars.size)
        assertEquals(1f, bars.maxOrNull() ?: 0f, 0.0001f)
        for (v in bars) {
            assertTrue("bar $v below floor", v >= AudioPlayerLogic.WAVE_MIN)
            assertTrue("bar $v above one", v <= 1f)
        }
        // Negative peaks are treated as magnitude.
        val neg = AudioPlayerLogic.normalizeWaveform(floatArrayOf(-1f, -0.5f), 2)
        assertEquals(1f, neg[0], 0.0001f)
        assertTrue(neg[1] < 1f && neg[1] >= AudioPlayerLogic.WAVE_MIN)
    }

    @Test
    fun normalizeWaveformHandlesEmptyAndSilentInput() {
        val empty = AudioPlayerLogic.normalizeWaveform(FloatArray(0), 6)
        assertEquals(6, empty.size)
        assertTrue(empty.all { it == AudioPlayerLogic.WAVE_MIN })
        val silent = AudioPlayerLogic.normalizeWaveform(FloatArray(10), 5)
        assertEquals(5, silent.size)
        assertTrue(silent.all { it == AudioPlayerLogic.WAVE_MIN })
        assertEquals(0, AudioPlayerLogic.normalizeWaveform(floatArrayOf(1f), 0).size)
    }

    @Test
    fun normalizeWaveformUpsamplesFewerSamplesThanBars() {
        val bars = AudioPlayerLogic.normalizeWaveform(floatArrayOf(0.2f, 1.0f), 10)
        assertEquals(10, bars.size)
        assertEquals(1f, bars.maxOrNull() ?: 0f, 0.0001f)
        assertTrue(bars.all { it in AudioPlayerLogic.WAVE_MIN..1f })
    }

    // ---- metadata fallbacks ----

    @Test
    fun titleFromFileNameStripsOnlyTheLastExtension() {
        assertEquals("Queen - Bohemian Rhapsody", AudioPlayerLogic.titleFromFileName("Queen - Bohemian Rhapsody.mp3"))
        assertEquals("01. Song (Live)", AudioPlayerLogic.titleFromFileName("01. Song (Live).flac"))
        assertEquals("noextension", AudioPlayerLogic.titleFromFileName("noextension"))
        assertEquals("", AudioPlayerLogic.titleFromFileName("   "))
        // A leading dot (hidden file) is not an extension separator.
        assertEquals(".hidden", AudioPlayerLogic.titleFromFileName(".hidden"))
    }

    @Test
    fun resolveTrackInfoPrefersEmbeddedTags() {
        val info = AudioPlayerLogic.resolveTrackInfo(
            "01 track.mp3", "Queen", "  Bohemian Rhapsody ", " Queen ", " A Night At The Opera "
        )
        assertEquals("Bohemian Rhapsody", info.title)
        assertEquals("Queen", info.artist)
        assertEquals("A Night At The Opera", info.album)
    }

    @Test
    fun resolveTrackInfoFallsBackToFileNameAndFolder() {
        val info = AudioPlayerLogic.resolveTrackInfo("Queen - Bohemian Rhapsody.mp3", "Queen", null, null, null)
        assertEquals("Queen - Bohemian Rhapsody", info.title)
        assertEquals("Queen", info.artist)
        assertEquals(null, info.album)
    }

    @Test
    fun resolveTrackInfoTreatsBlankTagsAsMissing() {
        val info = AudioPlayerLogic.resolveTrackInfo("song.m4a", "My Folder", "  ", "", "   ")
        assertEquals("song", info.title)
        assertEquals("My Folder", info.artist)
        assertEquals(null, info.album)
    }

    @Test
    fun folderNameOfPathHandlesSeparatorsAndRoots() {
        assertEquals("Queen", AudioPlayerLogic.folderNameOfPath("/storage/emulated/0/Music/Queen/song.mp3"))
        assertEquals("Queen", AudioPlayerLogic.folderNameOfPath("C:\\Music\\Queen\\song.mp3"))
        assertEquals(null, AudioPlayerLogic.folderNameOfPath("/song.mp3"))
        assertEquals(null, AudioPlayerLogic.folderNameOfPath("/"))
        assertEquals(null, AudioPlayerLogic.folderNameOfPath(null))
        assertEquals(null, AudioPlayerLogic.folderNameOfPath("   "))
        assertEquals(null, AudioPlayerLogic.folderNameOfPath("song.mp3"))
    }

    @Test
    fun archiveDisplayNameExtractsTheFileNameWithoutExtension() {
        assertEquals("Album", AudioPlayerLogic.archiveDisplayName("primary:Download/Album.zip"))
        assertEquals("Album", AudioPlayerLogic.archiveDisplayName("primary:Album.zip"))
        assertEquals("Album", AudioPlayerLogic.archiveDisplayName("Album.zip"))
        assertEquals("My Album", AudioPlayerLogic.archiveDisplayName("Music/My Album.flac"))
        assertEquals(null, AudioPlayerLogic.archiveDisplayName(null))
        assertEquals(null, AudioPlayerLogic.archiveDisplayName("  "))
        assertEquals(null, AudioPlayerLogic.archiveDisplayName("primary:"))
    }

    @Test
    fun sourceLabelChoosesArchiveFolderOrFallback() {
        assertEquals(
            "Album",
            AudioPlayerLogic.sourceLabel("Queen/song.mp3", "Album", null, "ZIP", "내 기기")
        )
        // ZIP entry whose archive name could not be read.
        assertEquals(
            "ZIP",
            AudioPlayerLogic.sourceLabel("Queen/song.mp3", null, null, "ZIP", "내 기기")
        )
        assertEquals(
            "ZIP",
            AudioPlayerLogic.sourceLabel("Queen/song.mp3", "   ", null, "ZIP", "내 기기")
        )
        assertEquals(
            "Queen",
            AudioPlayerLogic.sourceLabel(null, null, "/storage/emulated/0/Music/Queen/song.mp3", "ZIP", "내 기기")
        )
        assertEquals(
            "내 기기",
            AudioPlayerLogic.sourceLabel(null, "Album", null, "ZIP", "내 기기")
        )
        // A blank zipEntry behaves like a plain file.
        assertEquals(
            "Queen",
            AudioPlayerLogic.sourceLabel("  ", "Album", "/Music/Queen/song.mp3", "ZIP", "내 기기")
        )
    }
}
