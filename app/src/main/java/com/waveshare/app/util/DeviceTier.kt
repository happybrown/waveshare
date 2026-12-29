package com.waveshare.app.util

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/**
 * Adaptive tuning for Galaxy Tab A6 (API 22~27, RAM 1.5~2 GB) vs modern phones.
 */
object DeviceTier {
    fun isLowRamTier(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        return Build.VERSION.SDK_INT <= Build.VERSION_CODES.M || (am?.isLowRamDevice == true)
    }

    /**
     * Chunk size for TCP streaming:
     * - Low RAM / older Tab A6 (2.4 GHz): 64 KB
     * - Modern phones (Wi-Fi 5/6): 256 KB
     */
    fun recommendedChunkBytes(context: Context): Int =
        if (isLowRamTier(context)) 64 * 1024 else 256 * 1024
}
