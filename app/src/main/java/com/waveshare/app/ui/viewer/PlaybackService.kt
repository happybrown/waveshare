package com.waveshare.app.ui.viewer

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.waveshare.app.viewer.MediaOpenTarget
import com.waveshare.app.viewer.ViewerLauncher

/**
 * Media3 MediaSessionService so audio keeps playing (with a media notification) when the
 * viewer activity is in the background or the screen is off.
 */
class PlaybackService : MediaSessionService() {

    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            // Keep audio playing with the screen off (WAKE_LOCK is already declared).
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        // Tapping the media notification returns to the viewer on the item that is playing.
        session = MediaSession.Builder(this, player)
            .setSessionActivity(viewerIntent())
            .build()
        // The item changes as the playlist advances, so keep the tap target in step. Without
        // this the viewer is opened with no extras and stops with a playback-error toast.
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                updateSessionActivity(mediaItem)
            }
        })
    }

    /** Intent that returns to the media viewer, carrying [item] when it is known. */
    private fun viewerIntent(item: MediaItem? = null): PendingIntent {
        val openViewer = Intent(this, MediaViewerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            MediaOpenTarget.parse(item?.mediaId)?.let { target ->
                putExtra(ViewerLauncher.EXTRA_URI, target.uri)
                putExtra(ViewerLauncher.EXTRA_NAME, target.name)
                putExtra(ViewerLauncher.EXTRA_ZIP_ENTRY, target.zipEntry)
                putExtra(ViewerLauncher.EXTRA_ARCHIVE_URI, target.archiveUri)
                putExtra(ViewerLauncher.EXTRA_FILE_PATH, target.filePath)
            }
        }
        var pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= 23) pendingFlags = pendingFlags or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(this, 0, openViewer, pendingFlags)
    }

    private fun updateSessionActivity(mediaItem: MediaItem?) {
        val current = session ?: return
        if (mediaItem == null) return
        current.setSessionActivity(viewerIntent(mediaItem))
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = session?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0 ||
            player.playbackState == Player.STATE_ENDED
        ) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }
}