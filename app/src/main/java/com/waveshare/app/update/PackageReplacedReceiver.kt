package com.waveshare.app.update

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.waveshare.app.R
import com.waveshare.app.ui.MainActivity

/**
 * Pure rules of the update-complete notice, kept apart from Android types so unit tests can
 * cover them on the JVM.
 */
internal object PackageReplacedLogic {

    /** Its own channel: the update notice is not part of the transfer progress channel. */
    const val CHANNEL_ID = "waveshare_update"

    /** Distinct from the transfer service's 1001 / 1002. */
    const val NOTIFICATION_ID = 1003

    /** Tapping the notice opens MainActivity on top of any existing task. */
    const val CONTENT_INTENT_FLAGS = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP

    /** Only the system's "my package was replaced" broadcast opens the notice. */
    fun handles(action: String?): Boolean = action == Intent.ACTION_MY_PACKAGE_REPLACED

    /**
     * Before API 33 POST_NOTIFICATIONS does not exist and notices always show; from API 33 the
     * user's grant decides, and without it the notice is skipped silently.
     */
    fun mayPost(sdkInt: Int, notificationsGranted: Boolean): Boolean =
        sdkInt < Build.VERSION_CODES.TIRAMISU || notificationsGranted

    /**
     * Flags for the tap PendingIntent: FLAG_UPDATE_CURRENT always, plus FLAG_IMMUTABLE from
     * API 23 (Android 6+ requires an explicit mutability flag; below 23 the constant is absent).
     */
    fun pendingIntentFlags(sdkInt: Int): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or
            if (sdkInt >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

    /** The body line with the installed version, or the generic line when it is unknown. */
    fun bodyRes(versionName: String?): Int =
        if (versionName.isNullOrBlank()) R.string.update_replaced_body_generic else R.string.update_replaced_body
}

/**
 * Tells the user the update finished. Right after WaveShare replaces itself (the in-app update
 * committed by [UpdateInstaller], or any other upgrade of the package), the system sends
 * ACTION_MY_PACKAGE_REPLACED to this package.
 *
 * Declared exported="false" in the manifest: the broadcast comes from the system only.
 *  - API 33+: nothing is posted unless POST_NOTIFICATIONS is granted (skipped silently).
 *  - Tapping the notice opens [MainActivity] and clears the notice (setAutoCancel).
 *  - API 22~35 compatible (NotificationChannel API 26+, permission check API 33+).
 */
class PackageReplacedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (!PackageReplacedLogic.handles(intent.action)) return
        val app = context.applicationContext
        if (!PackageReplacedLogic.mayPost(Build.VERSION.SDK_INT, notificationsGranted(app))) return
        // A receiver must never crash the app: a failure here only loses the notice.
        runCatching { postNotice(app) }
    }

    private fun notificationsGranted(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun postNotice(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    PackageReplacedLogic.CHANNEL_ID,
                    context.getString(R.string.update_replaced_channel),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val versionName = installedVersionName(context)
        val bodyRes = PackageReplacedLogic.bodyRes(versionName)
        val body = if (bodyRes == R.string.update_replaced_body) {
            context.getString(bodyRes, versionName)
        } else {
            context.getString(bodyRes)
        }
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = PackageReplacedLogic.CONTENT_INTENT_FLAGS
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            PackageReplacedLogic.NOTIFICATION_ID,
            openIntent,
            PackageReplacedLogic.pendingIntentFlags(Build.VERSION.SDK_INT)
        )
        val notice = NotificationCompat.Builder(context, PackageReplacedLogic.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(context.getString(R.string.update_replaced_title))
            .setContentText(body)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()
        manager.notify(PackageReplacedLogic.NOTIFICATION_ID, notice)
    }

    /** The version that was just installed (this package's versionName), or null if unreadable. */
    private fun installedVersionName(context: Context): String? = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull()
}
