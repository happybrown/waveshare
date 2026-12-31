package com.waveshare.app.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast
import com.waveshare.app.R

/**
 * The package installer's answer to an update session committed by [UpdateInstaller].
 *
 * Declared exported="false" in the manifest: the installer delivers the answer through
 * WaveShare's own PendingIntent broadcast, so no other app can reach it.
 *
 *  - STATUS_PENDING_USER_ACTION: Android asks the user to confirm the install. EXTRA_INTENT
 *    holds the system's confirmation screen (or the unknown-sources permission screen), which
 *    is opened in a new task.
 *  - STATUS_SUCCESS / STATUS_FAILURE*: a toast tells the user how the install ended.
 */
class UpdateInstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != UpdateInstaller.ACTION_INSTALL_STATUS) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (UpdateInstaller.outcomeOf(status)) {
            UpdateInstaller.Outcome.CONFIRM -> openConfirmation(context, intent)
            else -> toast(context, UpdateInstaller.messageFor(status))
        }
    }

    private fun openConfirmation(context: Context, intent: Intent) {
        val confirm = confirmationIntent(intent)
        val opened = confirm != null && runCatching {
            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(confirm)
        }.isSuccess
        if (!opened) toast(context, R.string.update_install_failed)
    }

    /** The system's confirmation screen from EXTRA_INTENT; the typed getter from API 33. */
    private fun confirmationIntent(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }

    private fun toast(context: Context, message: Int) {
        Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
    }
}
