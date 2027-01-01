package com.waveshare.app.ui.viewer

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import com.waveshare.app.R

/**
 * Programmatic view tree for the audio-only (music) player introduced in v0.28.0: dark
 * `#0B0B0F` canvas, turntable hero, marquee track info, gradient waveform scrub bar, transport
 * row and the utility row (∓10s, speed capsule, sleep timer, queue). Video playback keeps the
 * existing PlayerView chrome in [MediaViewerActivity].
 *
 * This class only builds views and reflects state pushed by the activity; every tap goes back
 * through [Listener] so playback stays owned by the single MediaController.
 */
internal class MusicPlayerUi(
    private val context: Context,
    sourceName: String,
    private val listener: Listener
) {

    interface Listener {
        fun onClose()
        fun onInfo()
        fun onPlayPause()
        fun onPrev()
        fun onNext()
        fun onShuffleToggle()
        fun onRepeatCycle()
        fun onRewind()
        fun onForward()
        fun onSpeedTap()
        fun onSpeedChanging(speed: Float)
        fun onSpeedChanged(speed: Float)
        fun onSleepTimer()
        fun onPlaylist()
        fun onScrub(fraction: Float, done: Boolean)
    }

    val root: View
    val turntable: TurntableView
    val waveform: WaveformSeekView

    private val titleView: TextView
    private val artistView: TextView
    private val albumView: TextView
    private val elapsedView: TextView
    private val remainingView: TextView
    private val playButton: ImageView
    private val prevIcon: ImageView
    private val nextIcon: ImageView
    private val shuffleIcon: ImageView
    private val repeatIcon: ImageView
    private val moonIcon: ImageView
    private val speedLabel: TextView
    private val speedSlider: SpeedSliderView
    private var lastPlaying: Boolean? = null

    init {
        val topBar = buildTopBar(sourceName)
        turntable = TurntableView(context)
        waveform = WaveformSeekView(context)

        val hero = FrameLayout(context).apply { clipChildren = false }
        hero.addView(turntable, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER))

        // ---- track info ----
        val trackBlock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(10), dp(22), 0)
        }
        titleView = TextView(context).apply {
            setTextColor(TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 25f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            includeFontPadding = false
            isSingleLine = true
            setHorizontallyScrolling(true)
            ellipsize = TextUtils.TruncateAt.MARQUEE
            marqueeRepeatLimit = -1
            isSelected = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        trackBlock.addView(titleView, LinearLayout.LayoutParams(MATCH, WRAP))

        artistView = TextView(context).apply {
            setTextColor(TEXT_ARTIST)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            includeFontPadding = false
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            maxLines = 1
        }
        trackBlock.addView(
            artistView,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(9) }
        )

        albumView = TextView(context).apply {
            setTextColor(TEXT_ALBUM)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            includeFontPadding = false
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            maxLines = 1
        }
        trackBlock.addView(
            albumView,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(2) }
        )

        // ---- waveform + times ----
        val waveBlock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(14), dp(22), 0)
        }
        waveform.layoutParams = LinearLayout.LayoutParams(MATCH, dp(62))
        waveform.listener = object : WaveformSeekView.ScrubListener {
            override fun onScrub(fraction: Float, done: Boolean) {
                this@MusicPlayerUi.listener.onScrub(fraction, done)
            }
        }
        waveBlock.addView(waveform)

        val timesRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        elapsedView = timeText().apply { text = AudioPlayerLogic.formatTime(0L) }
        remainingView = timeText().apply { text = AudioPlayerLogic.formatRemaining(0L, 0L) }
        timesRow.addView(elapsedView, LinearLayout.LayoutParams(WRAP, WRAP))
        timesRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        timesRow.addView(remainingView, LinearLayout.LayoutParams(WRAP, WRAP))
        waveBlock.addView(
            timesRow,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) }
        )

        // ---- main transport row ----
        val transport = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(14), 0)
        }
        shuffleIcon = iconButton(
            R.drawable.ic_shuffle, str(R.string.viewer_music_shuffle), 11, ICON_IDLE
        ) { listener.onShuffleToggle() }
        transport.addView(slot(shuffleIcon), slotParams())

        prevIcon = iconButton(
            R.drawable.ic_skip_previous, str(R.string.viewer_music_prev), 9, TEXT_PRIMARY
        ) { listener.onPrev() }
        transport.addView(slot(prevIcon), slotParams())

        playButton = ImageView(context).apply {
            setImageResource(R.drawable.ic_play_filled)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(27), dp(27), dp(27), dp(27))
            contentDescription = str(R.string.viewer_music_play)
            isClickable = true
            isFocusable = true
            val content = ContextCompat.getDrawable(context, R.drawable.bg_music_play_button)
            val mask = ContextCompat.getDrawable(context, R.drawable.bg_music_play_button)
            background = RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), content, mask)
            setOnClickListener { listener.onPlayPause() }
        }
        transport.addView(playButton, LinearLayout.LayoutParams(dp(84), dp(84)))

        nextIcon = iconButton(
            R.drawable.ic_skip_next, str(R.string.viewer_music_next), 9, TEXT_PRIMARY
        ) { listener.onNext() }
        transport.addView(slot(nextIcon), slotParams())

        repeatIcon = iconButton(
            R.drawable.ic_repeat, str(R.string.viewer_music_repeat_off), 11, ICON_IDLE
        ) { listener.onRepeatCycle() }
        transport.addView(slot(repeatIcon), slotParams())

        // ---- utility row: -10s · speed capsule · +10s · sleep timer · queue ----
        val utils = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(14), 0)
        }
        val rewindIcon = iconButton(
            R.drawable.ic_replay_10, str(R.string.viewer_music_rewind_10), 10, ICON_LIGHT
        ) { listener.onRewind() }
        utils.addView(slot(rewindIcon), slotParams())

        val capsule = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
            background = ContextCompat.getDrawable(context, R.drawable.bg_music_capsule)
        }
        speedLabel = TextView(context).apply {
            text = AudioPlayerLogic.formatSpeed(1.0f)
            setTextColor(TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            includeFontPadding = false
            gravity = Gravity.CENTER
            minWidth = dp(28)
            isSingleLine = true
            isClickable = true
            isFocusable = true
            background = ripple()
            setPadding(dp(2), dp(8), dp(2), dp(8))
            contentDescription = str(R.string.viewer_music_speed_desc, AudioPlayerLogic.formatSpeed(1.0f))
            setOnClickListener { listener.onSpeedTap() }
        }
        capsule.addView(speedLabel, LinearLayout.LayoutParams(WRAP, WRAP))

        speedSlider = SpeedSliderView(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f)
            listener = object : SpeedSliderView.Listener {
                override fun onSpeedChanging(fraction: Float) {
                    this@MusicPlayerUi.listener.onSpeedChanging(AudioPlayerLogic.speedFromSlider(fraction))
                }

                override fun onSpeedChanged(fraction: Float) {
                    this@MusicPlayerUi.listener.onSpeedChanged(AudioPlayerLogic.speedFromSlider(fraction))
                }
            }
        }
        capsule.addView(speedSlider)
        utils.addView(capsule, LinearLayout.LayoutParams(dp(96), dp(40)))

        val forwardIcon = iconButton(
            R.drawable.ic_forward_10, str(R.string.viewer_music_forward_10), 10, ICON_LIGHT
        ) { listener.onForward() }
        utils.addView(slot(forwardIcon), slotParams())

        moonIcon = iconButton(
            R.drawable.ic_bedtime, str(R.string.viewer_music_sleep), 11, ICON_LIGHT
        ) { listener.onSleepTimer() }
        utils.addView(slot(moonIcon), slotParams())

        val playlistIcon = iconButton(
            R.drawable.ic_playlist_music, str(R.string.viewer_music_playlist), 10, ICON_LIGHT
        ) { listener.onPlaylist() }
        utils.addView(slot(playlistIcon), slotParams())

        // ---- assemble ----
        // ScrollView + fillViewport lets the two weighted spacers center the turntable on tall
        // screens, while short viewports (phone in landscape) scroll instead of clipping the
        // utility row. The weighted spacers collapse to 0 when the content is taller.
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
        }
        column.addView(topBar, LinearLayout.LayoutParams(MATCH, dp(56)))
        column.addView(View(context), LinearLayout.LayoutParams(MATCH, 0, 1f))
        column.addView(hero, LinearLayout.LayoutParams(MATCH, WRAP))
        column.addView(View(context), LinearLayout.LayoutParams(MATCH, 0, 1f))
        column.addView(trackBlock, LinearLayout.LayoutParams(MATCH, WRAP))
        column.addView(waveBlock, LinearLayout.LayoutParams(MATCH, WRAP))
        column.addView(
            transport,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(16) }
        )
        column.addView(
            utils,
            LinearLayout.LayoutParams(MATCH, dp(62)).apply {
                topMargin = dp(4)
                bottomMargin = dp(6)
            }
        )
        root = ScrollView(context).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setBackgroundColor(BG)
            addView(column, ViewGroup.LayoutParams(MATCH, WRAP))
        }
    }

    // ---- state pushed from the activity ----

    fun setTrack(title: String, artist: String, album: String?) {
        titleView.text = title
        // Restart the marquee from the beginning when the track changes.
        titleView.isSelected = false
        titleView.isSelected = true
        artistView.text = artist
        artistView.visibility = if (artist.isBlank()) View.GONE else View.VISIBLE
        albumView.text = album.orEmpty()
        albumView.visibility = if (album.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    fun setPlaying(playing: Boolean) {
        // The activity ticker pushes this every 200ms; only touch the views on a change.
        if (lastPlaying == playing) return
        lastPlaying = playing
        playButton.setImageResource(if (playing) R.drawable.ic_pause_filled else R.drawable.ic_play_filled)
        playButton.contentDescription =
            str(if (playing) R.string.viewer_music_pause else R.string.viewer_music_play)
        turntable.setPlaying(playing)
    }

    fun setShuffle(on: Boolean) {
        shuffleIcon.imageTintList = ColorStateList.valueOf(if (on) ICON_ACTIVE else ICON_IDLE)
        shuffleIcon.isSelected = on
        shuffleIcon.contentDescription =
            str(if (on) R.string.viewer_music_shuffle_on else R.string.viewer_music_shuffle_off)
    }

    fun setRepeat(mode: AudioPlayerLogic.RepeatMode) {
        repeatIcon.setImageResource(
            if (mode == AudioPlayerLogic.RepeatMode.ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat
        )
        val active = mode != AudioPlayerLogic.RepeatMode.OFF
        repeatIcon.imageTintList = ColorStateList.valueOf(if (active) ICON_ACTIVE else ICON_IDLE)
        repeatIcon.isSelected = active
        repeatIcon.contentDescription = str(
            when (mode) {
                AudioPlayerLogic.RepeatMode.OFF -> R.string.viewer_music_repeat_off
                AudioPlayerLogic.RepeatMode.ALL -> R.string.viewer_music_repeat_all
                AudioPlayerLogic.RepeatMode.ONE -> R.string.viewer_music_repeat_one
            }
        )
    }

    fun setSpeed(speed: Float, syncSlider: Boolean = true) {
        val label = AudioPlayerLogic.formatSpeed(speed)
        speedLabel.text = label
        speedLabel.contentDescription = str(R.string.viewer_music_speed_desc, label)
        // While the finger drags the mini slider its thumb stays where the finger is; the
        // label still shows the snapped 0.05× value the activity will apply on release.
        if (syncSlider) speedSlider.setFraction(AudioPlayerLogic.sliderForSpeed(speed))
    }

    fun setSleep(active: Boolean, remainingMs: Long?) {
        moonIcon.imageTintList = ColorStateList.valueOf(if (active) ICON_ACTIVE else ICON_LIGHT)
        moonIcon.isSelected = active
        val desc = when {
            !active -> str(R.string.viewer_music_sleep)
            remainingMs != null && remainingMs > 0L ->
                str(R.string.viewer_music_sleep_remaining_desc, AudioPlayerLogic.formatCountdown(remainingMs))
            else -> str(R.string.viewer_music_sleep_track_desc)
        }
        moonIcon.contentDescription = desc
        ViewCompat.setTooltipText(moonIcon, desc)
    }

    fun setProgress(fraction: Float) {
        waveform.setProgress(fraction)
    }

    fun setTimes(positionMs: Long, durationMs: Long) {
        elapsedView.text = AudioPlayerLogic.formatTime(positionMs)
        remainingView.text = AudioPlayerLogic.formatRemaining(positionMs, durationMs)
    }

    fun setWaveform(values: FloatArray) {
        waveform.setAmplitudes(values)
    }

    fun setAlbumArt(bitmap: Bitmap?) {
        turntable.setAlbumArt(bitmap)
    }

    fun setNav(hasPrev: Boolean, hasNext: Boolean) {
        setIconEnabled(prevIcon, hasPrev)
        setIconEnabled(nextIcon, hasNext)
    }

    // ---- builders ----

    private fun str(res: Int, vararg args: Any): String =
        if (args.isEmpty()) context.getString(res) else context.getString(res, *args)

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun timeText(): TextView = TextView(context).apply {
        setTextColor(TEXT_TIME)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        fontFeatureSettings = "tnum"
        includeFontPadding = false
        isSingleLine = true
    }

    private fun buildTopBar(sourceName: String): View {
        val bar = FrameLayout(context)
        val close = iconButton(
            R.drawable.ic_chevron_down, str(R.string.viewer_music_close), 12, TEXT_PRIMARY
        ) { listener.onClose() }
        bar.addView(
            close,
            FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START or Gravity.CENTER_VERTICAL).apply {
                marginStart = dp(4)
            }
        )

        val center = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val nowPlaying = TextView(context).apply {
            text = str(R.string.viewer_music_now_playing)
            setTextColor(TEXT_SUBTITLE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            includeFontPadding = false
            gravity = Gravity.CENTER
            maxLines = 1
        }
        center.addView(nowPlaying, LinearLayout.LayoutParams(WRAP, WRAP))

        val source = TextView(context).apply {
            text = sourceName
            setTextColor(TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            includeFontPadding = false
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            isSingleLine = true
        }
        center.addView(
            source,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(1) }
        )
        bar.addView(
            center,
            FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER).apply {
                marginStart = dp(56)
                marginEnd = dp(56)
            }
        )

        val info = iconButton(
            R.drawable.ic_info_circle, str(R.string.viewer_info), 11, Color.WHITE
        ) { listener.onInfo() }
        // The vector draws its own white disc + dark "i", so no tint is applied.
        info.imageTintList = null
        bar.addView(
            info,
            FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL).apply {
                marginEnd = dp(4)
            }
        )
        return bar
    }

    private fun iconButton(
        iconRes: Int,
        desc: String,
        paddingDp: Int,
        tint: Int,
        onClick: () -> Unit
    ): ImageView = ImageView(context).apply {
        setImageResource(iconRes)
        imageTintList = ColorStateList.valueOf(tint)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(paddingDp), dp(paddingDp), dp(paddingDp), dp(paddingDp))
        contentDescription = desc
        isClickable = true
        isFocusable = true
        background = ripple()
        setOnClickListener { onClick() }
    }

    private fun slot(view: View): FrameLayout = FrameLayout(context).apply {
        addView(view, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
    }

    private fun slotParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, dp(60), 1f)

    private fun setIconEnabled(button: ImageView, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else DISABLED_ALPHA
    }

    private fun ripple(): Drawable? {
        val value = TypedValue()
        if (!context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, value, true)) {
            return null
        }
        return ContextCompat.getDrawable(context, value.resourceId)
    }

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        const val BG = 0xFF0B0B0F.toInt()
        private const val TEXT_PRIMARY = 0xFFFFFFFF.toInt()
        private const val TEXT_SUBTITLE = 0xFF9CA1AE.toInt()
        private const val TEXT_ARTIST = 0xFFE7E9EF.toInt()
        private const val TEXT_ALBUM = 0xFF979DA9.toInt()
        private const val TEXT_TIME = 0xFFC3C7D2.toInt()
        private const val ICON_IDLE = 0xFF8B90A0.toInt()
        private const val ICON_ACTIVE = 0xFFA78BFF.toInt()
        private const val ICON_LIGHT = 0xFFEFF0F4.toInt()
        private const val DISABLED_ALPHA = 0.3f
    }
}
