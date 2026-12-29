package com.waveshare.app.ui

import android.content.Context
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.waveshare.app.R
import com.waveshare.app.util.AppPreferences

/**
 * First-run 3-step guide; reopenable anytime from the home bar or from Settings
 * ("사용 가이드 다시 보기").
 */
object HelpDialog {

    private const val KEY_HELP_DISMISSED = "help_dismissed"

    /** True until the user ticks "다시 보지 않기" on the first-run guide. */
    fun shouldShowOnLaunch(context: Context): Boolean =
        !prefs(context).getBoolean(KEY_HELP_DISMISSED, false)

    fun show(activity: AppCompatActivity, firstRun: Boolean) {
        val prefs = prefs(activity)
        val padding = (24 * activity.resources.displayMetrics.density).toInt()
        val dontShow = CheckBox(activity).apply {
            text = activity.getString(R.string.help_dont_show_again)
            visibility = if (firstRun) View.VISIBLE else View.GONE
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
            addView(TextView(activity).apply { text = activity.getString(R.string.help_body) })
            addView(dontShow)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.help_title)
            .setView(content)
            .setPositiveButton(if (firstRun) R.string.help_start else R.string.help_close) { _, _ ->
                if (firstRun && dontShow.isChecked) {
                    prefs.edit().putBoolean(KEY_HELP_DISMISSED, true).apply()
                }
            }
            .show()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(AppPreferences.PREFS_NAME, Context.MODE_PRIVATE)
}
