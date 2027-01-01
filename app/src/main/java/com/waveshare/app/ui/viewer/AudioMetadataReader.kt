package com.waveshare.app.ui.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import com.waveshare.app.viewer.ViewerItem
import com.waveshare.app.viewer.ViewerSource
import java.io.File
import kotlin.math.max

/** Tags and embedded cover art pulled from one audio file. */
internal data class AudioTags(
    val title: String?,
    val artist: String?,
    val album: String?,
    val art: Bitmap?,
    val durationMs: Long
)

/**
 * MediaMetadataRetriever wrapper for the music player (always called off the main thread).
 * The retriever is released in a finally block, cover art is sampled down to at most
 * [MAX_ART_PX] px (a 10 MB embedded JPEG must not decode into a 40 MB bitmap on the Tab A6) and
 * corrupt/missing tags never fail playback.
 */
internal object AudioMetadataReader {

    private const val MAX_ART_PX = 320

    fun read(context: Context, item: ViewerItem): AudioTags {
        val retriever = MediaMetadataRetriever()
        try {
            // ZIP entries are read from the cache file the player extracts when it loads the
            // track. Never extract a second time concurrently here: two extractions of the
            // same entry would rename over each other while ExoPlayer opens the file.
            val local = if (item.isZipEntry) {
                awaitCachedZipEntry(context, item)
            } else {
                item.localFile
            }
            if (local != null && local.exists()) {
                retriever.setDataSource(local.absolutePath)
            } else {
                retriever.setDataSource(context, item.uri)
            }
            val title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
            val artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
            val album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.trim()?.toLongOrNull() ?: 0L
            val art = decodeArt(runCatching { retriever.embeddedPicture }.getOrNull())
            return AudioTags(title, artist, album, art, duration.coerceAtLeast(0L))
        } catch (_: Throwable) {
            return AudioTags(null, null, null, null, 0L)
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Waits briefly for the playback path to finish extracting this ZIP entry (it is usually
     * already cached). Gives up quietly so the player still opens with filename fallbacks.
     */
    private fun awaitCachedZipEntry(context: Context, item: ViewerItem): File? {
        for (attempt in 0 until 20) {
            ViewerSource.cachedZipEntry(context, item)?.let { return it }
            try {
                Thread.sleep(100L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return null
    }

    private fun decodeArt(bytes: ByteArray?): Bitmap? {
        if (bytes == null || bytes.isEmpty()) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val longest = max(bounds.outWidth, bounds.outHeight)
            if (longest <= 0) return null
            var sample = 1
            while (longest / (sample * 2) >= MAX_ART_PX) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }.getOrNull()
    }
}
