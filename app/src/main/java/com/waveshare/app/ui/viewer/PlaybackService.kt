package com.waveshare.app.ui.viewer

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/**
 * Media3 MediaSessionService so audio keeps playing (with a media notification) when the
 * viewer activity is in the background or the screen is off.
 */
class PlaybackService : MediaSessionService() {

    private var session: MediaSession? = null
    private val handler = Handler(Looper.getMainLooper())
    private var sleepRunnable: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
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
        // Tapping the media notification returns to the viewer instead of doing nothing.
        val openViewer = Intent(this, MediaViewerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        var pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= 23) pendingFlags = pendingFlags or PendingIntent.FLAG_IMMUTABLE
        val sessionActivity = PendingIntent.getActivity(this, 0, openViewer, pendingFlags)
        session = MediaSession.Builder(this, player)
            .setSessionActivity(sessionActivity)
            .build()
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
        cancelSleepTimer()
        if (instance === this) instance = null
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }

    /**
     * Sleep timer deadline: pauses the player even when the viewer activity is in the
     * background or the screen is off (ExoPlayer's local wake lock keeps the CPU awake while
     * playing, so this Handler message fires on time).
     */
    private fun startSleepTimer(delayMs: Long) {
        cancelSleepTimer()
        val task = Runnable {
            sleepRunnable = null
            runCatching { session?.player?.pause() }
        }
        sleepRunnable = task
        handler.postDelayed(task, delayMs.coerceAtLeast(0L))
    }

    private fun cancelSleepTimer() {
        sleepRunnable?.let { handler.removeCallbacks(it) }
        sleepRunnable = null
    }

    companion object {
        @Volatile private var instance: PlaybackService? = null

        /** Pauses playback after [delayMs]; no-op when the service is not running. */
        fun scheduleSleepPause(delayMs: Long) {
            instance?.startSleepTimer(delayMs)
        }

        fun cancelSleepPause() {
            instance?.cancelSleepTimer()
        }
    }
}
