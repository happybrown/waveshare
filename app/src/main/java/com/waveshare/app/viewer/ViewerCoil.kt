package com.waveshare.app.viewer

import android.content.Context
import coil.Coil
import coil.ImageLoader
import coil.decode.GifDecoder
import coil.decode.VideoFrameDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.waveshare.app.util.DeviceTier
import java.io.File

/**
 * One shared Coil loader for the viewers (GIF animation, video frame thumbnails) with
 * budgets sized for a low-RAM Galaxy Tab A6.
 */
object ViewerCoil {

    @Volatile private var loader: ImageLoader? = null

    fun get(context: Context): ImageLoader {
        loader?.let { return it }
        synchronized(this) {
            loader?.let { return it }
            val app = context.applicationContext
            val lowRam = DeviceTier.isLowRamTier(app)
            val built = ImageLoader.Builder(app)
                .components {
                    add(GifDecoder.Factory())
                    add(VideoFrameDecoder.Factory())
                }
                .memoryCache {
                    MemoryCache.Builder(app)
                        .maxSizeBytes((if (lowRam) 12 else 32) * 1024 * 1024)
                        .build()
                }
                .diskCache {
                    DiskCache.Builder()
                        .directory(File(app.cacheDir, "viewer-coil"))
                        .maxSizeBytes(64L * 1024 * 1024)
                        .build()
                }
                .build()
            Coil.setImageLoader(built)
            loader = built
            return built
        }
    }
}
