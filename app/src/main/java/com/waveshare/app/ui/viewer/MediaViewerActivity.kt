package com.waveshare.app.ui.viewer

import com.waveshare.app.ui.ActionItem
import com.waveshare.app.ui.SystemBarInsets
import com.waveshare.app.ui.WaveSheet
import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.common.util.concurrent.ListenableFuture
import com.waveshare.app.R
import com.waveshare.app.util.FileNames
import com.waveshare.app.viewer.ViewerItem
import com.waveshare.app.viewer.ViewerKind
import com.waveshare.app.viewer.ViewerLauncher
import com.waveshare.app.viewer.ViewerSession
import com.waveshare.app.viewer.ViewerSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Video/audio player on Media3 1.8.0 (last version supporting API 22 on the Galaxy Tab A6):
 * playlist of the folder's media, speed, subtitle tracks, resume position, keep-screen-on,
 * background audio through [PlaybackService].
 *
 * v0.28.0: audio-only playback uses the dedicated turntable music player UI
 * ([MusicPlayerUi] + [TurntableView] + [WaveformSeekView]).
 * v0.30.3: video turns PlayerView's built-in controller off and uses one custom controller
 * (center transport, two-row bottom bar with seekbar + time and five equal action slots).
 */
@OptIn(UnstableApi::class)
class MediaViewerActivity : AppCompatActivity() {

    // ---- video UI (created only when !isAudio) ----
    private var playerView: PlayerView? = null
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var counterView: TextView
    private var centerControls: LinearLayout? = null
    private var centerPrev: ImageView? = null
    private var centerPlayPause: ImageView? = null
    private var centerNext: ImageView? = null
    private var speedButton: TextView? = null
    private var lockOverlay: FrameLayout? = null
    private var unlockButton: ImageView? = null

    // ---- custom video controller (PlayerView's built-in controller is disabled) ----
    private var videoSeek: SeekBar? = null
    private var videoPosition: TextView? = null
    private var videoDuration: TextView? = null
    private var videoScrubbing = false
    private var pendingVideoSeekMs = 0L

    /** Video chrome (top/bottom bars) follows the PlayerView controller visibility. */
    private var chromeVisible = true

    /** Touch+rotation lock: touches are swallowed and orientation is pinned. */
    private var touchLocked = false
    private var videoSpeed = 1.0f
    private val chromeHandler = Handler(Looper.getMainLooper())
    private val hideUnlockRunnable = Runnable { unlockButton?.visibility = View.GONE }
    private val videoHideRunnable = Runnable {
        if (!isAudio && !touchLocked) setChromeVisible(false)
    }
    private val videoTicker = object : Runnable {
        override fun run() {
            if (isAudio || !chromeVisible || touchLocked) return
            updateVideoProgress()
            chromeHandler.postDelayed(this, VIDEO_TICK_MS)
        }
    }

    private var items: List<ViewerItem> = emptyList()
    private var index = 0
    private var isAudio = false

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null

    /** Index whose MediaItem is currently loaded on the controller (-1 while resolving). */
    private var resolvedIndex = -1

    /** Bumped whenever playback should switch; a late extraction from an older request is dropped. */
    private var playGeneration = 0L

    private val prefs by lazy { getSharedPreferences("viewer_media", MODE_PRIVATE) }

    // ---- music player state (audio only) ----
    private var musicUi: MusicPlayerUi? = null
    private var repeatMode = AudioPlayerLogic.RepeatMode.OFF
    private var shuffle = false
    private var shuffleOrder: IntArray? = null
    private var speed = 1.0f
    private var sleepMinutes = AudioPlayerLogic.SLEEP_OFF
    private var sleepDeadlineElapsed = 0L
    private var lastSleepLabel: String? = null
    private var scrubbing = false
    private var currentTags: AudioTags? = null
    private var currentArt: Bitmap? = null
    private var metaDurationMs = 0L
    private var displayTitle = ""
    private var metaGeneration = 0L
    private val uiHandler = Handler(Looper.getMainLooper())
    private var tickerRunning = false

    private val musicTicker = object : Runnable {
        override fun run() {
            if (!isAudio) return
            tickMusic()
            if (tickerRunning) uiHandler.postDelayed(this, MUSIC_TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val token = intent.getLongExtra(ViewerLauncher.EXTRA_TOKEN, -1L)
        val startIndex = intent.getIntExtra(ViewerLauncher.EXTRA_INDEX, 0)
        items = ViewerSession.itemsFor(token).ifEmpty { listOf(itemFromIntent()) }
        // Reopened from the media notification after process death: no session and no
        // item extras, so there is nothing to play. Say so instead of a blank screen.
        if (items.isEmpty() || items.all { it.name.isEmpty() && it.uri == Uri.EMPTY }) {
            toast(getString(R.string.viewer_media_error))
            finish()
            return
        }
        index = startIndex.coerceIn(0, items.lastIndex)
        isAudio = ViewerKind.kindOf(items[index].name, items[index].mime) == ViewerKind.Kind.AUDIO

        if (isAudio) {
            window.statusBarColor = MusicPlayerUi.BG
            window.navigationBarColor = MusicPlayerUi.BG
            // The music player canvas is always dark, so keep system bar icons light.
            WindowInsetsControllerCompat(window, window.decorView).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        } else {
            window.statusBarColor = Color.BLACK
            window.navigationBarColor = Color.BLACK
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val root = if (isAudio) buildMusicRoot() else buildRoot()
        setContentView(root)
        SystemBarInsets.apply(root)
        connect()
    }

    /** True when onStop paused a playing video, so onStart can resume it. */
    private var pausedByStop = false

    override fun onStart() {
        super.onStart()
        if (pausedByStop) {
            pausedByStop = false
            runCatching { controller?.play() }
        }
        if (isAudio) startMusicTicker()
    }

    override fun onResume() {
        super.onResume()
        if (!isAudio) {
            applyImmersive(chromeVisible && !touchLocked)
            resetChromeTimer()
        }
        if (isAudio) {
            musicUi?.turntable?.resumeAnimations()
            syncTransportUi()
            startMusicTicker()
        }
    }

    override fun onPause() {
        super.onPause()
        if (!isAudio) {
            chromeHandler.removeCallbacks(videoHideRunnable)
            chromeHandler.removeCallbacks(videoTicker)
        }
        if (isAudio) {
            stopMusicTicker()
            // Cancel the LP spin loop and tonearm animator while the screen is in the
            // background (audio itself keeps playing through PlaybackService).
            musicUi?.turntable?.stopAnimations()
        }
    }

    override fun onStop() {
        super.onStop()
        savePosition()
        if (isAudio) {
            stopMusicTicker()
            musicUi?.turntable?.stopAnimations()
        }
        // Background playback is intended for audio only. A closing viewer stops video
        // outright; going home (not finishing) pauses it and onStart resumes.
        if (!isAudio) {
            if (isFinishing) {
                runCatching { controller?.stop() }
            } else if (controller?.isPlaying == true) {
                pausedByStop = true
                runCatching { controller?.pause() }
            }
        }
    }

    override fun onBackPressed() {
        // While locked, Back only reveals the unlock button instead of leaving.
        if (!isAudio && touchLocked) {
            showUnlockButtonTemporarily()
            return
        }
        super.onBackPressed()
    }

    override fun onDestroy() {
        chromeHandler.removeCallbacksAndMessages(null)
        playGeneration++
        metaGeneration++
        stopMusicTicker()
        musicUi?.turntable?.stopAnimations()
        currentArt?.let { if (!it.isRecycled) it.recycle() }
        currentArt = null
        controllerFuture?.let { runCatching { MediaController.releaseFuture(it) } }
        controllerFuture = null
        runCatching { controller?.release() }
        controller = null
        super.onDestroy()
    }

    // =====================================================================================
    // Video UI — one custom controller (PlayerView's built-in controller is disabled)
    // =====================================================================================

    private fun buildRoot(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        val pv = PlayerView(this).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
            // v0.30.3: the built-in Media3 controller is turned off completely. Leaving it on
            // while drawing our own center transport and bottom bar stacked two control layers
            // on top of each other (its 00:05 / 00:18 time bar, settings gear and 5s/15s skip
            // buttons sat underneath 1.0× · 화면비 · 자막 · 잠금 · 더보기). Every control below is
            // ours now, so nothing can overlap. Playlist switching stays on the center overlay
            // because ZIP entries are extracted lazily one at a time.
            useController = false
            setShowNextButton(false)
            setShowPreviousButton(false)
        }
        playerView = pv
        root.addView(pv)

        // Tap catcher between the video and the chrome: a tap toggles the chrome, like Gallery.
        val tapLayer = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = true
            setOnClickListener { onVideoScreenTap() }
        }
        root.addView(tapLayer)

        val top = ViewerChrome.topBar(this, "", scrim = true) { finish() }
        topBar = top.view
        topBar.layoutParams = FrameLayout.LayoutParams(MATCH, WRAP).apply { gravity = Gravity.TOP }
        titleView = top.title
        counterView = top.addPill()
        root.addView(topBar)

        // Center transport overlay: previous / -10s / play-pause / +10s / next, like Samsung
        // Gallery. Both seek jumps are the same 10 seconds (AudioPlayerLogic.SEEK_STEP_MS, the
        // same step as the music player) — Media3's old built-in controller had uneven 5s/15s
        // defaults. Sizes + 4dp margins total 312dp, so all five fit a 320dp-wide phone.
        centerPrev = centerButton(
            R.drawable.ic_skip_previous, getString(R.string.viewer_prev_media), 48, 12
        ) { skip(-1) }
        val centerRewind = centerButton(
            R.drawable.ic_replay_10, getString(R.string.viewer_music_rewind_10), 52, 14
        ) { seekVideoBy(-AudioPlayerLogic.SEEK_STEP_MS) }
        centerPlayPause = centerButton(
            R.drawable.ic_pause_filled, getString(R.string.viewer_media_pause), 72, 18
        ) { toggleVideoPlayPause() }
        val centerForward = centerButton(
            R.drawable.ic_forward_10, getString(R.string.viewer_music_forward_10), 52, 14
        ) { seekVideoBy(AudioPlayerLogic.SEEK_STEP_MS) }
        centerNext = centerButton(
            R.drawable.ic_skip_next, getString(R.string.viewer_next_media), 48, 12
        ) { skip(1) }
        val center = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(WRAP, WRAP).apply { gravity = Gravity.CENTER }
            addView(centerPrev)
            addView(centerRewind)
            addView(centerPlayPause)
            addView(centerForward)
            addView(centerNext)
        }
        centerControls = center
        root.addView(center)

        // Bottom chrome: two crisp rows on one scrim.
        //   Row 1  [00:05] ────────●──────── [00:18]   elapsed left, duration right of the bar
        //   Row 2  [1.0×] [화면비] [자막] [🔒] [더보기]  equal fifths, single line
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = dp(ViewerChrome.BOTTOM_BAR_HEIGHT_DP)
            background = ContextCompat.getDrawable(
                this@MediaViewerActivity, R.drawable.bg_viewer_scrim_bottom
            )
        }
        bottomBar = bottom
        bottomBar.layoutParams = FrameLayout.LayoutParams(MATCH, WRAP).apply { gravity = Gravity.BOTTOM }

        val seekRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(2), dp(12), 0)
        }
        val posText = videoTimeText(AudioPlayerLogic.formatTime(0L))
        val durText = videoTimeText(AudioPlayerLogic.formatTime(0L))
        videoPosition = posText
        videoDuration = durText
        val seek = SeekBar(this).apply {
            max = VIDEO_SEEK_MAX
            progress = 0
            contentDescription = getString(R.string.viewer_media_seek)
            progressTintList = ColorStateList.valueOf(Color.WHITE)
            progressBackgroundTintList = ColorStateList.valueOf(0x66FFFFFF)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setSplitTrack(false)
            setPadding(0, 0, 0, 0)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val dur = videoDurationMs()
                    if (dur <= 0L) return
                    pendingVideoSeekMs = dur * progress / VIDEO_SEEK_MAX
                    videoPosition?.text = AudioPlayerLogic.formatTime(pendingVideoSeekMs)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    videoScrubbing = true
                    chromeHandler.removeCallbacks(videoHideRunnable)
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    val dur = videoDurationMs()
                    if (dur > 0L) {
                        runCatching { controller?.seekTo(pendingVideoSeekMs.coerceIn(0L, dur)) }
                    }
                    videoScrubbing = false
                    updateVideoProgress()
                    resetChromeTimer()
                }
            })
        }
        videoSeek = seek
        seekRow.addView(posText, LinearLayout.LayoutParams(WRAP, WRAP))
        seekRow.addView(
            seek,
            LinearLayout.LayoutParams(0, dp(32), 1f).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
            }
        )
        seekRow.addView(durText, LinearLayout.LayoutParams(WRAP, WRAP))
        bottom.addView(seekRow, LinearLayout.LayoutParams(MATCH, WRAP))

        val actions = ViewerChrome.actionsRow(this)
        // The speed button shows the current value (1.0x by default), not just "배속".
        speedButton = actions.weightedText(formatSpeedLabel(videoSpeed)) { showSpeedMenu() }.apply {
            contentDescription = getString(R.string.viewer_media_speed)
        }
        actions.weightedText(getString(R.string.viewer_media_resize)) { cycleResize() }
        actions.weightedText(getString(R.string.viewer_media_subtitle)) { showSubtitleMenu() }
        actions.weightedIcon(R.drawable.ic_lock_open, getString(R.string.viewer_media_lock)) {
            setTouchLocked(true)
        }
        actions.weightedText(getString(R.string.viewer_more)) { showMoreMenu() }
        bottom.addView(actions.view, LinearLayout.LayoutParams(MATCH, WRAP))
        root.addView(bottomBar)

        // Touch lock overlay: swallows every touch; tapping reveals the unlock button.
        unlockButton = centerButton(
            R.drawable.ic_lock, getString(R.string.viewer_media_unlock), 52, 13
        ) { setTouchLocked(false) }.apply {
            layoutParams = FrameLayout.LayoutParams(dp(52), dp(52)).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                marginEnd = dp(20)
                bottomMargin = dp(24)
            }
            visibility = View.GONE
        }
        val overlay = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            setOnTouchListener { _, _ ->
                showUnlockButtonTemporarily()
                true
            }
            addView(unlockButton)
        }
        lockOverlay = overlay
        root.addView(overlay)

        updateTitle()
        return root
    }

    /** One round scrim button of the center transport / unlock overlay. */
    private fun centerButton(
        iconRes: Int,
        desc: String,
        sizeDp: Int,
        paddingDp: Int,
        onClick: () -> Unit
    ): ImageView = ImageView(this).apply {
        setImageResource(iconRes)
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(paddingDp), dp(paddingDp), dp(paddingDp), dp(paddingDp))
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x66000000)
        }
        contentDescription = desc
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply {
            marginStart = dp(4)
            marginEnd = dp(4)
        }
    }

    /**
     * Shows/hides the video chrome together with the system bars (immersive mode).
     * The center transport stays up while paused even after the bars fade, so a
     * paused video always offers play/previous/next without a first tap.
     */
    private fun setChromeVisible(visible: Boolean) {
        if (isAudio) return
        chromeVisible = visible
        val v = if (visible) View.VISIBLE else View.GONE
        topBar.visibility = v
        bottomBar.visibility = v
        updateCenterVisibility()
        applyImmersive(visible)
        if (!visible) chromeHandler.removeCallbacks(videoTicker)
    }

    /** Tap on the video: hide the chrome while playing, bring it back (and restart auto-hide) otherwise. */
    private fun onVideoScreenTap() {
        if (isAudio || touchLocked) return
        val playing = runCatching { controller?.isPlaying }.getOrNull() == true
        if (chromeVisible && playing) {
            chromeHandler.removeCallbacks(videoHideRunnable)
            chromeHandler.removeCallbacks(videoTicker)
            setChromeVisible(false)
        } else {
            showVideoChrome()
        }
    }

    /** Shows the video chrome immediately and restarts the 3s auto-hide + progress ticker. */
    private fun showVideoChrome() {
        if (isAudio) return
        if (!chromeVisible) setChromeVisible(true)
        resetChromeTimer()
    }

    /** Auto-hide runs only while playing; a paused video keeps its controls up. */
    private fun resetChromeTimer() {
        if (isAudio) return
        chromeHandler.removeCallbacks(videoHideRunnable)
        chromeHandler.removeCallbacks(videoTicker)
        if (!chromeVisible || touchLocked) return
        val playing = runCatching { controller?.isPlaying }.getOrNull() == true
        if (playing) {
            chromeHandler.postDelayed(videoHideRunnable, CONTROLLER_TIMEOUT_MS.toLong())
        }
        chromeHandler.post(videoTicker)
    }

    private fun updateCenterVisibility() {
        val playing = runCatching { controller?.isPlaying }.getOrNull() == true
        centerControls?.visibility =
            if (!touchLocked && (chromeVisible || !playing)) View.VISIBLE else View.GONE
    }

    private fun applyImmersive(showBars: Boolean) {
        if (isAudio) return
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (showBars) {
                show(WindowInsetsCompat.Type.systemBars())
            } else {
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    /** Locks/unlocks touches and rotation together, like Samsung Gallery's lock. */
    private fun setTouchLocked(locked: Boolean) {
        if (isAudio) return
        touchLocked = locked
        if (locked) {
            lockOverlay?.visibility = View.VISIBLE
            chromeHandler.removeCallbacks(videoHideRunnable)
            chromeHandler.removeCallbacks(videoTicker)
            setChromeVisible(false)
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
            showUnlockButtonTemporarily()
            toast(getString(R.string.viewer_media_locked))
        } else {
            chromeHandler.removeCallbacks(hideUnlockRunnable)
            unlockButton?.visibility = View.GONE
            lockOverlay?.visibility = View.GONE
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            setChromeVisible(true)
            resetChromeTimer()
        }
        updateCenterVisibility()
    }

    private fun showUnlockButtonTemporarily() {
        unlockButton?.visibility = View.VISIBLE
        chromeHandler.removeCallbacks(hideUnlockRunnable)
        chromeHandler.postDelayed(hideUnlockRunnable, UNLOCK_BUTTON_MS)
    }

    private fun toggleVideoPlayPause() {
        val ctrl = controller ?: return
        if (runCatching { ctrl.isPlaying }.getOrDefault(false)) {
            runCatching { ctrl.pause() }
        } else {
            if (runCatching { ctrl.playbackState }.getOrDefault(Player.STATE_IDLE) ==
                Player.STATE_ENDED
            ) {
                runCatching { ctrl.seekTo(0L) }
            }
            runCatching { ctrl.play() }
        }
        updateCenterPlayPause()
        // Restart the auto-hide timer from this interaction.
        resetChromeTimer()
    }

    private fun updateCenterPlayPause() {
        val playing = runCatching { controller?.isPlaying }.getOrNull() == true
        centerPlayPause?.setImageResource(
            if (playing) R.drawable.ic_pause_filled else R.drawable.ic_play_filled
        )
        centerPlayPause?.contentDescription = getString(
            if (playing) R.string.viewer_media_pause else R.string.viewer_media_play
        )
        updateCenterVisibility()
    }

    /** "1.0x"-style label: always at least one decimal, no trailing zeros beyond it. */
    private fun formatSpeedLabel(speed: Float): String {
        val trimmed = String.format(Locale.US, "%.2f", speed)
            .trimEnd('0').trimEnd('.')
        return if (trimmed.contains('.')) "${trimmed}×" else "$trimmed.0×"
    }

    private fun updateSpeedLabel() {
        speedButton?.text = formatSpeedLabel(videoSpeed)
    }

    /** Time label of the video seek row: white, tabular digits, fixed min width so the bar stays put. */
    private fun videoTimeText(initial: String): TextView = TextView(this).apply {
        text = initial
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        fontFeatureSettings = "tnum"
        gravity = Gravity.CENTER
        includeFontPadding = false
        isSingleLine = true
        minWidth = dp(46)
    }

    /** Refreshes the seek row (elapsed / bar / duration) from the player. */
    private fun updateVideoProgress() {
        if (isAudio || videoScrubbing) return
        val ctrl = controller ?: return
        val dur = videoDurationMs()
        val pos = runCatching { ctrl.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
        val shown = if (dur > 0L) pos.coerceAtMost(dur) else pos
        videoPosition?.text = AudioPlayerLogic.formatTime(shown)
        videoDuration?.text = AudioPlayerLogic.formatTime(dur)
        val bar = videoSeek ?: return
        bar.isEnabled = dur > 0L
        bar.progress =
            if (dur > 0L) {
                ((shown.toDouble() / dur) * VIDEO_SEEK_MAX).toInt().coerceIn(0, VIDEO_SEEK_MAX)
            } else {
                0
            }
    }

    /** Video duration in ms, or 0 while the player has not resolved it yet. */
    private fun videoDurationMs(): Long {
        val d = runCatching { controller?.duration ?: C.TIME_UNSET }.getOrDefault(C.TIME_UNSET)
        return if (d > 0L) d else 0L
    }

    /** Jumps the video by [deltaMs] (the ±10s center buttons), clamped to the clip. */
    private fun seekVideoBy(deltaMs: Long) {
        val ctrl = controller ?: return
        val pos = runCatching { ctrl.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
        val target = AudioPlayerLogic.seekTarget(pos, deltaMs, videoDurationMs())
        runCatching { ctrl.seekTo(target) }
        pendingVideoSeekMs = target
        updateVideoProgress()
        resetChromeTimer()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun itemFromIntent(): ViewerItem {
        val uri = intent.getStringExtra(ViewerLauncher.EXTRA_URI)?.let { Uri.parse(it) } ?: Uri.EMPTY
        return ViewerItem(
            uri = uri,
            name = intent.getStringExtra(ViewerLauncher.EXTRA_NAME) ?: "",
            mime = intent.getStringExtra(ViewerLauncher.EXTRA_MIME),
            size = intent.getLongExtra(ViewerLauncher.EXTRA_SIZE, 0L),
            modified = intent.getLongExtra(ViewerLauncher.EXTRA_MODIFIED, 0L),
            zipEntry = intent.getStringExtra(ViewerLauncher.EXTRA_ZIP_ENTRY),
            archiveUri = intent.getStringExtra(ViewerLauncher.EXTRA_ARCHIVE_URI)?.let { Uri.parse(it) },
            filePath = intent.getStringExtra(ViewerLauncher.EXTRA_FILE_PATH)
        )
    }

    private fun updateTitle() {
        val item = items.getOrNull(index) ?: return
        if (isAudio) {
            updateMusicTrack()
            updateMusicNav()
            return
        }
        titleView.text = item.name
        counterView.text = "${index + 1} / ${items.size}"
        setCenterEnabled(centerPrev, index > 0)
        setCenterEnabled(centerNext, index < items.lastIndex)
        // New item: clear the previous clip's seek row until the player prepares it.
        pendingVideoSeekMs = 0L
        videoScrubbing = false
        if (resolvedIndex != index) {
            videoPosition?.text = AudioPlayerLogic.formatTime(0L)
            videoDuration?.text = AudioPlayerLogic.formatTime(0L)
            videoSeek?.progress = 0
        }
    }

    private fun setCenterEnabled(button: ImageView?, enabled: Boolean) {
        button?.isEnabled = enabled
        button?.alpha = if (enabled) 1f else 0.35f
    }

    private fun connect() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            val ctrl = runCatching { future.get() }.getOrNull()
            if (ctrl == null) {
                toast(getString(R.string.viewer_media_error))
                return@addListener
            }
            if (isDestroyed || isFinishing) {
                runCatching { ctrl.release() }
                return@addListener
            }
            controller = ctrl
            playerView?.player = ctrl
            if (isAudio) {
                // The media session may already have a player with a speed (e.g. reopened from
                // the notification while audio kept playing) — reflect it instead of resetting.
                speed = AudioPlayerLogic.clampSpeed(
                    runCatching { ctrl.playbackParameters.speed }.getOrDefault(1.0f)
                )
                musicUi?.setSpeed(speed)
                runCatching { ctrl.setPlaybackSpeed(speed) }
            } else {
                // The session player may keep a speed from an earlier video/audio;
                // the button must show the value that is actually in effect.
                videoSpeed = runCatching { ctrl.playbackParameters.speed }.getOrDefault(1.0f)
                updateSpeedLabel()
                updateCenterPlayPause()
                updateVideoProgress()
            }
            ctrl.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_ENDED && resolvedIndex == index) {
                        if (isAudio) {
                            onTrackEnded()
                        } else if (index + 1 < items.size) {
                            skip(1)
                        }
                    }
                    if (isAudio) {
                        syncTransportUi()
                        updateMusicProgress()
                    } else {
                        updateCenterPlayPause()
                        updateVideoProgress()
                        resetChromeTimer()
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isAudio) {
                        syncTransportUi()
                    } else {
                        updateCenterPlayPause()
                        resetChromeTimer()
                    }
                }

                override fun onPlaybackParametersChanged(params: PlaybackParameters) {
                    if (!isAudio) {
                        videoSpeed = params.speed
                        updateSpeedLabel()
                    }
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (isAudio) syncTransportUi()
                }

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int
                ) {
                    if (isAudio) updateMusicProgress() else updateVideoProgress()
                }

                override fun onPlayerError(error: PlaybackException) {
                    toast(getString(R.string.viewer_media_error))
                }
            })
            playIndex(index)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun posKey(item: ViewerItem): String = "pos_" + item.uri + "|" + item.name

    private fun savedPosition(item: ViewerItem): Long = prefs.getLong(posKey(item), 0L)

    private fun buildMediaItem(item: ViewerItem): MediaItem? {
        val data: Uri = when {
            item.localFile != null -> Uri.fromFile(item.localFile)
            item.isZipEntry -> ViewerSource.resolveLocal(this, item)?.let { Uri.fromFile(it) } ?: return null
            else -> item.uri
        }
        return MediaItem.Builder()
            .setUri(data)
            .setMediaId(item.uri.toString() + "|" + item.name)
            .apply { if (item.mime != null) setMimeType(item.mime) }
            .build()
    }

    /** Loads [target] into the controller; a ZIP entry is extracted only when it is played. */
    private fun playIndex(target: Int) {
        val ctrl = controller ?: return
        val item = items.getOrNull(target) ?: return
        val generation = ++playGeneration
        resolvedIndex = -1
        lifecycleScope.launch {
            val media = withContext(Dispatchers.IO) { buildMediaItem(item) }
            if (generation != playGeneration) return@launch
            if (media == null) {
                toast(getString(R.string.viewer_media_error))
                return@launch
            }
            val saved = savedPosition(item)
            val startAt = if (saved > 3000L) saved else 0L
            ctrl.setMediaItem(media, startAt)
            ctrl.prepare()
            if (isAudio) {
                runCatching { ctrl.setPlaybackSpeed(speed) }
            } else {
                runCatching { ctrl.setPlaybackSpeed(videoSpeed) }
                pendingVideoSeekMs = 0L
                updateCenterPlayPause()
                updateVideoProgress()
            }
            ctrl.playWhenReady = true
            resolvedIndex = target
            if (isAudio) {
                syncTransportUi()
                updateMusicProgress()
            }
        }
    }

    private fun savePosition() {
        savePositionFor(index)
    }

    private fun savePositionFor(target: Int) {
        val ctrl = controller ?: return
        // Only save for the item actually loaded: never overwrite a saved position with 0
        // while a switch is still resolving or before the player is prepared.
        if (resolvedIndex != target) return
        val item = items.getOrNull(target) ?: return
        val pos = runCatching { ctrl.currentPosition }.getOrDefault(0L)
        val dur = runCatching { ctrl.duration }.getOrDefault(0L)
        if (dur <= 0 && pos <= 0) return
        val value = if (dur > 0 && pos > dur * 0.95) 0L else pos.coerceAtLeast(0L)
        prefs.edit().putLong(posKey(item), value).apply()
    }

    /** Video-only previous/next (music uses [skipAudio] through the music navigation rules). */
    private fun skip(delta: Int) {
        val ctrl = controller ?: return
        val target = (index + delta).coerceIn(0, items.lastIndex)
        if (target == index) return
        savePositionFor(index)
        runCatching { ctrl.pause() }
        index = target
        updateTitle()
        playIndex(target)
        resetChromeTimer()
    }

    private fun showSpeedMenu() {
        val ctrl = controller ?: return
        chromeHandler.removeCallbacks(videoHideRunnable)
        val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val labels = speeds.map {
            if (it == 1.0f) "${formatSpeedLabel(it)} (기본)" else formatSpeedLabel(it)
        }.toTypedArray()
        val selected = speeds.indexOfFirst { kotlin.math.abs(it - videoSpeed) < 0.001f }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.viewer_media_speed)
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                dialog.dismiss()
                videoSpeed = speeds[which]
                ctrl.setPlaybackSpeed(videoSpeed)
                updateSpeedLabel()
            }
            .setNegativeButton(R.string.qr_scanner_close, null)
            .setOnDismissListener { resetChromeTimer() }
            .show()
    }

    private fun showSubtitleMenu() {
        val ctrl = controller ?: return
        chromeHandler.removeCallbacks(videoHideRunnable)
        val tracks = ctrl.currentTracks
        val groups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        val options = mutableListOf(getString(R.string.viewer_media_subtitle_off))
        val refs = mutableListOf<Pair<androidx.media3.common.Tracks.Group, Int>?>() 
        refs.add(null)
        groups.forEach { g ->
            for (i in 0 until g.length) {
                val fmt = g.getTrackFormat(i)
                options.add(fmt.label ?: fmt.language ?: "자막 ${options.size}")
                refs.add(g to i)
            }
        }
        if (options.size == 1) {
            toast(getString(R.string.viewer_media_no_subtitle))
            resetChromeTimer()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.viewer_media_subtitle)
            .setItems(options.toTypedArray()) { _, which ->
                val sel = refs[which]
                val params = ctrl.trackSelectionParameters.buildUpon()
                if (sel == null) {
                    params.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                } else {
                    params.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    params.setOverrideForType(TrackSelectionOverride(sel.first.mediaTrackGroup, sel.second))
                }
                ctrl.trackSelectionParameters = params.build()
            }
            .setOnDismissListener { resetChromeTimer() }
            .show()
    }

    private fun showMoreMenu() {
        chromeHandler.removeCallbacks(videoHideRunnable)
        // 화면비는 하단 바의 직접 버튼으로 옮겼다; 더보기에는 공유/열기만 남긴다.
        val dialog = WaveSheet.show(
            activity = this,
            items = listOf(
                ActionItem(getString(R.string.viewer_share), R.drawable.ic_share) { shareCurrent() },
                ActionItem(getString(R.string.viewer_open_with), R.drawable.ic_open_in_new) { openWithCurrent() },
            ),
            title = getString(R.string.viewer_more),
            darkMode = true,
        )
        dialog?.setOnDismissListener { resetChromeTimer() }
    }

    private fun cycleResize() {
        val pv = playerView ?: return
        resetChromeTimer()
        pv.resizeMode = when (pv.resizeMode) {
            androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT ->
                androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM ->
                androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        toast(
            when (pv.resizeMode) {
                androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> getString(R.string.viewer_media_resize_zoom)
                androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL -> getString(R.string.viewer_media_resize_fill)
                else -> getString(R.string.viewer_media_resize_fit)
            }
        )
    }

    private fun shareUriFor(item: ViewerItem): Uri? = ViewerSource.shareUri(this, item)

    private fun shareCurrent() {
        val item = items.getOrNull(index) ?: return
        val uri = shareUriFor(item)
        if (uri == null) {
            toast(getString(R.string.viewer_share_failed))
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = item.mime ?: if (isAudio) "audio/*" else "video/*"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(intent, getString(R.string.viewer_share))) }
            .onFailure { toast(getString(R.string.viewer_open_failed)) }
    }

    private fun openWithCurrent() {
        val item = items.getOrNull(index) ?: return
        val uri = shareUriFor(item)
        if (uri == null) {
            toast(getString(R.string.viewer_open_failed))
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, item.mime ?: if (isAudio) "audio/*" else "video/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(intent, getString(R.string.viewer_open_with))) }
            .onFailure { toast(getString(R.string.viewer_open_failed)) }
    }

    // =====================================================================================
    // Music player UI (audio only, v0.28.0)
    // =====================================================================================

    private fun buildMusicRoot(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(MusicPlayerUi.BG) }
        val item = items.getOrNull(index)
        val source = AudioPlayerLogic.sourceLabel(
            zipEntry = item?.zipEntry,
            archiveName = archiveNameOf(item),
            filePath = item?.filePath,
            zipFallback = getString(R.string.viewer_music_source_zip),
            fallback = getString(R.string.viewer_music_source_default)
        )
        val ui = MusicPlayerUi(this, source, object : MusicPlayerUi.Listener {
            override fun onClose() {
                finish()
            }

            override fun onInfo() {
                showMusicInfoMenu()
            }

            override fun onPlayPause() {
                togglePlayPause()
            }

            override fun onPrev() {
                skipAudio(-1)
            }

            override fun onNext() {
                skipAudio(1)
            }

            override fun onShuffleToggle() {
                toggleShuffle()
            }

            override fun onRepeatCycle() {
                cycleRepeat()
            }

            override fun onRewind() {
                seekBy(-AudioPlayerLogic.SEEK_STEP_MS)
            }

            override fun onForward() {
                seekBy(AudioPlayerLogic.SEEK_STEP_MS)
            }

            override fun onSpeedTap() {
                showSpeedDialog()
            }

            override fun onSpeedChanging(value: Float) {
                speed = AudioPlayerLogic.clampSpeed(value)
                musicUi?.setSpeed(speed, syncSlider = false)
            }

            override fun onSpeedChanged(value: Float) {
                setSpeedFromUser(value)
            }

            override fun onSleepTimer() {
                showSleepTimerDialog()
            }

            override fun onPlaylist() {
                showQueueSheet()
            }

            override fun onScrub(fraction: Float, done: Boolean) {
                onWaveformScrub(fraction, done)
            }
        })
        musicUi = ui
        root.addView(ui.root, FrameLayout.LayoutParams(MATCH, MATCH))
        updateMusicTrack()
        updateMusicNav()
        return root
    }

    private fun archiveNameOf(item: ViewerItem?): String? =
        item?.archiveUri?.lastPathSegment
            ?.let { runCatching { Uri.decode(it) }.getOrDefault(it) }
            ?.let { AudioPlayerLogic.archiveDisplayName(it) }

    private fun fallbackArtist(item: ViewerItem): String =
        AudioPlayerLogic.folderNameOfPath(item.filePath)
            ?: archiveNameOf(item)
            ?: getString(R.string.viewer_music_source_default)

    /** Called at track start: immediate filename/folder fallback, then tags + cover art off-thread. */
    private fun updateMusicTrack() {
        val ui = musicUi ?: return
        val item = items.getOrNull(index) ?: return
        val fallback = fallbackArtist(item)
        val initial = AudioPlayerLogic.resolveTrackInfo(item.name, fallback, null, null, null)
        displayTitle = initial.title
        currentTags = null
        metaDurationMs = 0L
        ui.setTrack(initial.title, initial.artist, initial.album)
        ui.setWaveform(
            AudioPlayerLogic.buildWaveform(
                AudioPlayerLogic.waveformSeed(item.name + "|" + item.size + "|" + item.uri)
            )
        )
        ui.setProgress(0f)
        ui.setTimes(0L, 0L)
        ui.setAlbumArt(null)
        currentArt?.let { if (!it.isRecycled) it.recycle() }
        currentArt = null

        val gen = ++metaGeneration
        lifecycleScope.launch {
            val tags = withContext(Dispatchers.IO) {
                AudioMetadataReader.read(this@MediaViewerActivity, item)
            }
            if (gen != metaGeneration || isDestroyed || isFinishing) {
                tags.art?.let { if (!it.isRecycled) it.recycle() }
                return@launch
            }
            currentTags = tags
            if (tags.durationMs > 0) metaDurationMs = tags.durationMs
            val info = AudioPlayerLogic.resolveTrackInfo(
                item.name, fallback, tags.title, tags.artist, tags.album
            )
            displayTitle = info.title
            ui.setTrack(info.title, info.artist, info.album)
            tags.art?.let { bmp ->
                currentArt = bmp
                ui.setAlbumArt(bmp)
            }
            updateMusicProgress()
        }
    }

    private fun updateMusicNav() {
        val ui = musicUi ?: return
        // Previous stays usable on the first track (it restarts the track); next is disabled
        // only at the end when repeat is off and the listener wants to understand why.
        val hasPrev = items.isNotEmpty()
        val hasNext = AudioPlayerLogic.skipIndex(
            index, items.size, 1, shuffle, repeatMode, shuffleOrder
        ) >= 0
        ui.setNav(hasPrev, hasNext)
    }

    private fun durationMs(): Long {
        val d = runCatching { controller?.duration ?: C.TIME_UNSET }.getOrDefault(C.TIME_UNSET)
        if (d > 0) return d
        return metaDurationMs
    }

    private fun updateMusicProgress() {
        val ui = musicUi ?: return
        if (scrubbing) return
        val ctrl = controller ?: return
        val dur = durationMs()
        val pos = runCatching { ctrl.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
        val clamped = if (dur > 0) pos.coerceAtMost(dur) else pos
        ui.setProgress(AudioPlayerLogic.progressFraction(clamped, dur))
        ui.setTimes(clamped, dur)
    }

    /** Play icon / pause icon / LP spin follow the controller's playWhenReady intent. */
    private fun syncTransportUi() {
        val ui = musicUi ?: return
        val ctrl = controller ?: return
        val showPause = runCatching {
            ctrl.playWhenReady &&
                ctrl.playbackState != Player.STATE_ENDED &&
                ctrl.playbackState != Player.STATE_IDLE
        }.getOrDefault(false)
        ui.setPlaying(showPause)
    }

    private fun startMusicTicker() {
        if (!isAudio || tickerRunning) return
        tickerRunning = true
        uiHandler.removeCallbacks(musicTicker)
        uiHandler.post(musicTicker)
    }

    private fun stopMusicTicker() {
        tickerRunning = false
        uiHandler.removeCallbacks(musicTicker)
    }

    private fun tickMusic() {
        if (!isAudio) return
        syncTransportUi()
        updateMusicProgress()
        updateSleepCountdown()
    }

    private fun togglePlayPause() {
        val ctrl = controller ?: return
        val active = runCatching {
            ctrl.playWhenReady &&
                ctrl.playbackState != Player.STATE_ENDED &&
                ctrl.playbackState != Player.STATE_IDLE
        }.getOrDefault(false)
        if (active) {
            runCatching { ctrl.pause() }
        } else {
            if (runCatching { ctrl.playbackState }.getOrDefault(Player.STATE_IDLE) == Player.STATE_ENDED) {
                runCatching { ctrl.seekTo(0L) }
                updateMusicProgress()
            }
            runCatching { ctrl.play() }
        }
        uiHandler.post {
            syncTransportUi()
            updateMusicProgress()
        }
    }

    private fun skipAudio(direction: Int) {
        val ctrl = controller ?: return
        val target = AudioPlayerLogic.skipIndex(
            index, items.size, direction, shuffle, repeatMode, shuffleOrder
        )
        if (target < 0) {
            if (direction < 0) {
                // Already at the first track: restart it instead of doing nothing.
                runCatching { ctrl.seekTo(0L) }
                val dur = durationMs()
                musicUi?.setProgress(0f)
                musicUi?.setTimes(0L, dur)
                uiHandler.post { updateMusicProgress() }
            }
            return
        }
        jumpTo(target)
    }

    private fun jumpTo(target: Int) {
        if (target !in items.indices || target == index) return
        savePositionFor(index)
        runCatching { controller?.pause() }
        index = target
        updateTitle()
        playIndex(target)
    }

    /** STATE_ENDED on the loaded track: repeat-one, sleep-timer, shuffle/repeat or stop. */
    private fun onTrackEnded() {
        val ctrl = controller ?: return
        if (sleepMinutes == AudioPlayerLogic.SLEEP_TRACK_END) {
            finishSleepTimer()
            return
        }
        if (repeatMode == AudioPlayerLogic.RepeatMode.ONE) {
            runCatching { ctrl.seekTo(0L) }
            runCatching { ctrl.play() }
            val dur = durationMs()
            musicUi?.setProgress(0f)
            musicUi?.setTimes(0L, dur)
            return
        }
        val target = AudioPlayerLogic.nextIndex(index, items.size, shuffle, repeatMode, shuffleOrder)
        if (target < 0) {
            // End of the queue without repeat: stay on the last track (play icon returns).
            uiHandler.post {
                syncTransportUi()
                updateMusicProgress()
            }
            return
        }
        if (target == index) {
            // Single-track queue with repeat: replay it in place.
            runCatching { ctrl.seekTo(0L) }
            runCatching { ctrl.play() }
            val dur = durationMs()
            musicUi?.setProgress(0f)
            musicUi?.setTimes(0L, dur)
            return
        }
        jumpTo(target)
    }

    private fun onWaveformScrub(fraction: Float, done: Boolean) {
        val ui = musicUi ?: return
        val dur = durationMs()
        val pos = AudioPlayerLogic.positionForFraction(fraction, dur)
        if (!done) {
            scrubbing = true
            ui.setTimes(pos, dur)
            return
        }
        scrubbing = false
        val ctrl = controller ?: return
        if (dur > 0) {
            runCatching { ctrl.seekTo(pos) }
        }
        // Show the target immediately; the ticker refines once the player reports position.
        ui.setProgress(AudioPlayerLogic.progressFraction(pos, dur))
        ui.setTimes(pos, dur)
    }

    private fun seekBy(deltaMs: Long) {
        val ctrl = controller ?: return
        val dur = durationMs()
        val pos = runCatching { ctrl.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
        val target = AudioPlayerLogic.seekTarget(pos, deltaMs, dur)
        scrubbing = false
        runCatching { ctrl.seekTo(target) }
        val ui = musicUi ?: return
        ui.setProgress(AudioPlayerLogic.progressFraction(target, dur))
        ui.setTimes(target, dur)
    }

    private fun toggleShuffle() {
        shuffle = !shuffle
        shuffleOrder = if (shuffle) {
            AudioPlayerLogic.buildShuffleOrder(items.size, index, System.nanoTime())
        } else {
            null
        }
        musicUi?.setShuffle(shuffle)
        updateMusicNav()
        toast(
            getString(
                if (shuffle) R.string.viewer_music_shuffle_on_toast
                else R.string.viewer_music_shuffle_off_toast
            )
        )
    }

    private fun cycleRepeat() {
        repeatMode = AudioPlayerLogic.nextRepeat(repeatMode)
        musicUi?.setRepeat(repeatMode)
        updateMusicNav()
        toast(
            getString(
                when (repeatMode) {
                    AudioPlayerLogic.RepeatMode.OFF -> R.string.viewer_music_repeat_off
                    AudioPlayerLogic.RepeatMode.ALL -> R.string.viewer_music_repeat_all
                    AudioPlayerLogic.RepeatMode.ONE -> R.string.viewer_music_repeat_one
                }
            )
        )
    }

    private fun setSpeedFromUser(value: Float) {
        speed = AudioPlayerLogic.clampSpeed(value)
        runCatching { controller?.setPlaybackSpeed(speed) }
        musicUi?.setSpeed(speed)
    }

    private fun sheetContext(): Context =
        ContextThemeWrapper(this, R.style.Theme_WaveShare_MusicSheet)

    private fun showSpeedDialog() {
        val options = AudioPlayerLogic.SPEED_OPTIONS
        val labels = options.map { v ->
            val label = AudioPlayerLogic.formatSpeed(v)
            if (v == 1.0f) getString(R.string.viewer_music_speed_default, label) else label
        }.toTypedArray()
        val selected = options.indexOfFirst { kotlin.math.abs(it - speed) < 0.001f }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(sheetContext())
            .setTitle(R.string.viewer_music_speed_choice)
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                dialog.dismiss()
                setSpeedFromUser(options[which])
            }
            .setNegativeButton(R.string.qr_scanner_close, null)
            .show()
    }

    private fun showSleepTimerDialog() {
        val options = AudioPlayerLogic.SLEEP_OPTIONS_MINUTES
        val labels = options.map { m ->
            when (m) {
                AudioPlayerLogic.SLEEP_OFF -> getString(R.string.viewer_music_sleep_off)
                AudioPlayerLogic.SLEEP_TRACK_END -> getString(R.string.viewer_music_sleep_track_end)
                else -> getString(R.string.viewer_music_sleep_minutes, m)
            }
        }.toTypedArray()
        val selected = options.indexOf(sleepMinutes).coerceAtLeast(0)
        val title = if (sleepMinutes > 0) {
            val remaining = AudioPlayerLogic.sleepRemaining(
                sleepDeadlineElapsed, SystemClock.elapsedRealtime()
            )
            getString(
                R.string.viewer_music_sleep_remaining_title,
                AudioPlayerLogic.formatCountdown(remaining)
            )
        } else {
            getString(R.string.viewer_music_sleep)
        }
        MaterialAlertDialogBuilder(sheetContext())
            .setTitle(title)
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                dialog.dismiss()
                applySleepOption(options[which])
            }
            .setNegativeButton(R.string.qr_scanner_close, null)
            .show()
    }

    private fun applySleepOption(option: Int) {
        lastSleepLabel = null
        PlaybackService.cancelSleepPause()
        when (option) {
            AudioPlayerLogic.SLEEP_OFF -> {
                sleepMinutes = AudioPlayerLogic.SLEEP_OFF
                sleepDeadlineElapsed = 0L
                musicUi?.setSleep(false, null)
                toast(getString(R.string.viewer_music_sleep_cleared))
            }
            AudioPlayerLogic.SLEEP_TRACK_END -> {
                sleepMinutes = AudioPlayerLogic.SLEEP_TRACK_END
                sleepDeadlineElapsed = 0L
                musicUi?.setSleep(true, 0L)
                toast(getString(R.string.viewer_music_sleep_set_track))
            }
            else -> {
                sleepMinutes = option
                val delay = option * 60_000L
                sleepDeadlineElapsed =
                    AudioPlayerLogic.sleepDeadline(SystemClock.elapsedRealtime(), option)
                // The service pauses playback at the deadline even with the screen off; the
                // activity ticker only mirrors the countdown and resets the UI.
                PlaybackService.scheduleSleepPause(delay)
                musicUi?.setSleep(true, delay)
                toast(getString(R.string.viewer_music_sleep_set_minutes, option))
            }
        }
    }

    private fun updateSleepCountdown() {
        if (!isAudio || sleepMinutes <= 0) return
        val remaining = AudioPlayerLogic.sleepRemaining(
            sleepDeadlineElapsed, SystemClock.elapsedRealtime()
        )
        if (remaining <= 0L) {
            finishSleepTimer()
            return
        }
        val label = AudioPlayerLogic.formatCountdown(remaining)
        if (label != lastSleepLabel) {
            lastSleepLabel = label
            musicUi?.setSleep(true, remaining)
        }
    }

    private fun finishSleepTimer() {
        sleepMinutes = AudioPlayerLogic.SLEEP_OFF
        sleepDeadlineElapsed = 0L
        lastSleepLabel = null
        PlaybackService.cancelSleepPause()
        runCatching { controller?.pause() }
        musicUi?.setSleep(false, null)
        uiHandler.post {
            syncTransportUi()
            updateMusicProgress()
        }
        toast(getString(R.string.viewer_music_sleep_done))
    }

    // ---- info / share / queue overlays ----

    private fun showMusicInfoMenu() {
        val labels = arrayOf(
            getString(R.string.viewer_info),
            getString(R.string.viewer_share),
            getString(R.string.viewer_open_with)
        )
        MaterialAlertDialogBuilder(sheetContext())
            .setTitle(R.string.viewer_music_info_menu_title)
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> showMusicFileInfo()
                    1 -> shareCurrent()
                    2 -> openWithCurrent()
                }
            }
            .show()
    }

    private fun showMusicFileInfo() {
        val item = items.getOrNull(index) ?: return
        val lines = mutableListOf<String>()
        lines += "${getString(R.string.viewer_info_name)}: ${item.name}"
        val dur = durationMs()
        if (dur > 0) {
            lines += "${getString(R.string.viewer_info_duration)}: ${AudioPlayerLogic.formatTime(dur)}"
        }
        val tags = currentTags
        tags?.artist?.takeIf { it.isNotBlank() }?.let {
            lines += "${getString(R.string.viewer_info_artist)}: $it"
        }
        tags?.album?.takeIf { it.isNotBlank() }?.let {
            lines += "${getString(R.string.viewer_info_album)}: $it"
        }
        lines += "${getString(R.string.viewer_info_size)}: ${if (item.size > 0) FileNames.formatSize(item.size) else "-"}"
        lines += "${getString(R.string.viewer_info_mime)}: ${item.mime ?: "-"}"
        if (item.modified > 0) {
            lines += "${getString(R.string.viewer_info_modified)}: " +
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.KOREA).format(Date(item.modified))
        }
        if (item.isZipEntry) lines += "ZIP: ${item.zipEntry}"
        MaterialAlertDialogBuilder(sheetContext())
            .setTitle(R.string.viewer_info)
            .setMessage(lines.joinToString("\n"))
            .setPositiveButton(R.string.qr_scanner_close, null)
            .show()
    }

    private fun showQueueSheet() {
        val ctx = sheetContext()
        val sheet = BottomSheetDialog(ctx)
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(14))
            background = GradientDrawable().apply {
                orientation = GradientDrawable.Orientation.TOP_BOTTOM
                colors = intArrayOf(0xFF1D2130.toInt(), 0xFF151822.toInt())
                val r = dp(22).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
        }
        val header = TextView(ctx).apply {
            text = getString(R.string.viewer_music_playlist_title, items.size)
            setTextColor(0xFFF3F4F8.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(8), dp(6), dp(8), dp(12))
        }
        container.addView(header, LinearLayout.LayoutParams(MATCH, WRAP))

        val titles = items.indices.map { i ->
            val item = items[i]
            if (i == index && displayTitle.isNotBlank()) displayTitle
            else AudioPlayerLogic.titleFromFileName(item.name).ifBlank { item.name }
        }
        val rowHeight = dp(56)
        val maxListHeight = (resources.displayMetrics.heightPixels * 0.55f).toInt()
            .coerceAtLeast(rowHeight * 3)
        val listHeight = (titles.size * rowHeight).coerceAtMost(maxListHeight).coerceAtLeast(rowHeight)
        val adapter = QueueAdapter(ctx, titles, index) { picked ->
            sheet.dismiss()
            if (picked != index) {
                if (shuffle) {
                    shuffleOrder = AudioPlayerLogic.buildShuffleOrder(
                        items.size, picked, System.nanoTime()
                    )
                    updateMusicNav()
                }
                jumpTo(picked)
            }
        }
        val recycler = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            this.adapter = adapter
            setHasFixedSize(true)
        }
        container.addView(recycler, LinearLayout.LayoutParams(MATCH, listHeight))
        sheet.setContentView(container)
        sheet.show()
    }

    private class QueueAdapter(
        private val context: Context,
        private val titles: List<String>,
        private val currentIndex: Int,
        private val onClick: (Int) -> Unit
    ) : RecyclerView.Adapter<QueueAdapter.Holder>() {

        class Holder(
            val root: LinearLayout,
            val title: TextView,
            val badge: TextView
        ) : RecyclerView.ViewHolder(root)

        private val density = context.resources.displayMetrics.density
        private val currentBg: Drawable? =
            ContextCompat.getDrawable(context, R.drawable.bg_music_row_current)
        private val normalBg: Drawable? = run {
            val value = TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)) {
                ContextCompat.getDrawable(context, value.resourceId)
            } else {
                null
            }
        }

        private fun dp(v: Int): Int = (v * density + 0.5f).toInt()

        override fun getItemCount(): Int = titles.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val root = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, dp(12), 0)
                layoutParams = RecyclerView.LayoutParams(MATCH, dp(56))
                isClickable = true
                isFocusable = true
            }
            val title = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                includeFontPadding = false
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                maxLines = 1
            }
            root.addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))

            val badge = TextView(context).apply {
                text = context.getString(R.string.viewer_music_now_playing)
                setTextColor(0xFFB9A2FF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                includeFontPadding = false
                gravity = Gravity.CENTER
                isSingleLine = true
                setPadding(dp(8), dp(4), dp(2), dp(4))
            }
            root.addView(
                badge,
                LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(8) }
            )
            return Holder(root, title, badge)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val isCurrent = position == currentIndex
            holder.title.text = titles[position]
            holder.title.setTextColor(if (isCurrent) 0xFFC9B8FF.toInt() else 0xFFE6E8EE.toInt())
            holder.title.typeface = Typeface.create(
                Typeface.DEFAULT, if (isCurrent) Typeface.BOLD else Typeface.NORMAL
            )
            holder.badge.visibility = if (isCurrent) View.VISIBLE else View.GONE
            holder.root.background = if (isCurrent) currentBg else normalBg
            holder.root.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onClick(pos)
            }
        }
    }

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        private const val MUSIC_TICK_MS = 200L
        private const val VIDEO_TICK_MS = 250L
        private const val CONTROLLER_TIMEOUT_MS = 3000
        private const val UNLOCK_BUTTON_MS = 2500L
        private const val VIDEO_SEEK_MAX = 1000
    }
}
