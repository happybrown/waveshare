package com.waveshare.app

import android.app.Application
import com.waveshare.app.util.AppPreferences

/**
 * Applies the saved theme (system / light / dark) before any activity is created, so
 * WaveShare's very first frame already opens in the night mode the user chose — no flash
 * of the wrong palette on launch.
 */
class WaveShareApp : Application() {

    override fun onCreate() {
        super.onCreate()
        AppPreferences.applyTheme(AppPreferences.themeMode(this))
    }
}
