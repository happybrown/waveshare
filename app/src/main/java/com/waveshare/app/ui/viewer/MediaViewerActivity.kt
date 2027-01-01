package com.waveshare.app.ui.viewer

import com.waveshare.app.ui.SystemBarInsets
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.PlayerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.common.util.concurrent.ListenableFuture
import com.waveshare.app.R
import com.waveshare.app.viewer.ViewerItem
import com.waveshare.app.viewer.ViewerKind
import com.waveshare.app.viewer.ViewerLauncher
import com.waveshare.app.viewer.ViewerSession
import com.waveshare.app.viewer.ViewerSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Video/audio player on Media3 1.8.0 (last version supporting API 22 on the Galaxy Tab A6):
 * playlist of the folder's media, speed, subtitle tracks, resume position, keep-screen-on,
 * background audio through [PlaybackService].
 */
@OptIn(UnstableApi::class)
class MediaViewerActivity : AppCompatActivity() {

    private lateinit var playerView: PlayerView
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var counterView: TextView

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

        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        if (!isAudio) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildRoot().also { SystemBarInsets.apply(it) })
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
    }

    override fun onStop() {
        super.onStop()
        savePosition()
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

    override fun onDestroy() {
        playGeneration++
        controllerFuture?.let { runCatching { MediaController.releaseFuture(it) } }
        controllerFuture = null
        runCatching { controller?.release() }
        controller = null
        super.onDestroy()
    }

    private fun buildRoot(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        playerView = PlayerView(this).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
            // Playlist switching is handled by the bottom-bar buttons so ZIP entries can be
            // extracted lazily one at a time.
            setShowNextButton(false)
            setShowPreviousButton(false)
        }
        root.addView(playerView)

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x99000000.toInt())
            setPadding(dp(4), dp(4), dp(8), dp(4))
            layoutParams = FrameLayout.LayoutParams(MATCH, WRAP).apply { gravity = Gravity.TOP }
        }
        topBar.addView(barButton("←", 22f) { finish() })
        titleView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        topBar.addView(titleView, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(4) })
        counterView = TextView(this).apply {
            setTextColor(0xFFB0B0B0.toInt())
            textSize = 12f
        }
        topBar.addView(counterView)
        root.addView(topBar)

        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x99000000.toInt())
            layoutParams = FrameLayout.LayoutParams(MATCH, WRAP).apply { gravity = Gravity.BOTTOM }
        }
        bottomBar.addView(barButton("◀") { skip(-1) })
        bottomBar.addView(barButton("▶") { skip(1) })
        bottomBar.addView(barButton(getString(R.string.viewer_media_speed)) { showSpeedMenu() })
        bottomBar.addView(barButton(getString(R.string.viewer_media_subtitle)) { showSubtitleMenu() })
        bottomBar.addView(barButton(getString(R.string.viewer_more)) { showMoreMenu() })
        root.addView(bottomBar)

        updateTitle()
        return root
    }

    private fun barButton(label: String, size: Float = 14f, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = size
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { onClick() }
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
        titleView.text = item.name
        counterView.text = "${index + 1} / ${items.size}"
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
            playerView.player = ctrl
            ctrl.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_ENDED && resolvedIndex == index && index + 1 < items.size) {
                        skip(1)
                    }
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
            ctrl.playWhenReady = true
            resolvedIndex = target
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

    private fun skip(delta: Int) {
        val ctrl = controller ?: return
        val target = (index + delta).coerceIn(0, items.lastIndex)
        if (target == index) return
        savePositionFor(index)
        runCatching { ctrl.pause() }
        index = target
        updateTitle()
        playIndex(target)
    }

    private fun showSpeedMenu() {
        val ctrl = controller ?: return
        val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val labels = speeds.map { if (it == 1.0f) "1.0× (기본)" else "${it}×" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.viewer_media_speed)
            .setItems(labels) { _, which ->
                ctrl.setPlaybackSpeed(speeds[which])
            }
            .show()
    }

    private fun showSubtitleMenu() {
        val ctrl = controller ?: return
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
            .show()
    }

    private fun showMoreMenu() {
        val popup = PopupMenu(this, bottomBar)
        popup.menu.add(0, 1, 0, getString(R.string.viewer_media_resize))
        popup.menu.add(0, 2, 1, getString(R.string.viewer_share))
        popup.menu.add(0, 3, 2, getString(R.string.viewer_open_with))
        popup.setOnMenuItemClickListener { mi ->
            when (mi.itemId) {
                1 -> cycleResize()
                2 -> shareCurrent()
                3 -> openWithCurrent()
            }
            true
        }
        popup.show()
    }

    private fun cycleResize() {
        playerView.resizeMode = when (playerView.resizeMode) {
            androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT ->
                androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM ->
                androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        toast(
            when (playerView.resizeMode) {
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

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
