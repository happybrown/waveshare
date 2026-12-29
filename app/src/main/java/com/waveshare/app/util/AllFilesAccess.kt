package com.waveshare.app.util

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * "All files access" (MANAGE_EXTERNAL_STORAGE) helper for Android 11+.
 *
 * READ_MEDIA_* permissions only expose media collections. PDF, HWP, HWPX,
 * DOC(X), XLS(X), PPT(X), TXT, ZIP and APK files written by other apps into
 * Download/ or Documents/ only become visible once the user grants
 * "모든 파일 접근" (Environment.isExternalStorageManager).
 */
object AllFilesAccess {

    /** True when the app can read every file in shared storage. */
    fun hasAllFilesAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }

    /**
     * Settings intent for the per-app "All files access" screen, falling back
     * to the global list (and to app details before Android 11) when the
     * per-app screen cannot be resolved on this device.
     */
    fun createManageAllFilesIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val specific = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                .setData(Uri.parse("package:${context.packageName}"))
            val canResolve = runCatching {
                context.packageManager.resolveActivity(specific, 0) != null
            }.getOrDefault(false)
            if (canResolve) return specific
            return Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        }
        return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:${context.packageName}"))
    }

    /** Opens the system screen; returns false when no settings activity handled it. */
    fun openSettings(context: Context): Boolean =
        runCatching { context.startActivity(createManageAllFilesIntent(context)) }.isSuccess
}
