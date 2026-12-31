package com.waveshare.app.update

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.format.Formatter
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import android.app.Dialog
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.waveshare.app.R
import com.waveshare.app.databinding.SheetUpdateBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * A newer WaveShare, as the update check found it (UpdateCheck): what it brings, from the
 * release's own notes, and the answers later / skip this version / update. Update fetches and
 * checks the signed APK (UpdateDownload) with its progress here, then installs it through a
 * PackageInstaller session (UpdateInstaller) -- after checking, on Android 8+, that WaveShare
 * may install unknown apps; when it may not, Settings opens and the install resumes on return.
 * The installer's answer (confirmation screen, success or failure) goes to UpdateInstallReceiver.
 *
 * Mirrors hush-browser's UpdateSheet, except WaveShare installs through the package installer
 * directly (REQUEST_INSTALL_PACKAGES) instead of saving the file to Downloads first.
 */
object UpdateSheet {

    /**
     * Process scope for the install session: rotation recreates the activity (and its
     * lifecycleScope) but must not cancel an install already streaming; only dismissing
     * the sheet explicitly cancels it (see the dismiss listener).
     */
    private val installScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private const val MAX_SHEET_WIDTH_DP = 560
    private const val MAX_NOTES_HEIGHT_DP = 260

    private enum class Step { READY, DOWNLOADING, PERMISSION, INSTALL_READY, FAILED }

    /** Whether this Android lets WaveShare ask the package installer to install an APK. */
    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    fun show(
        activity: AppCompatActivity,
        release: UpdateCheck.Release,
        prefs: SharedPreferences,
        onClose: () -> Unit = {},
    ) {
        val v = SheetUpdateBinding.inflate(activity.layoutInflater)
        val update = UpdateDownload(activity.applicationContext)
        val current = UpdateCheck.installedVersion(activity)
        val apk = release.apk
        val density = activity.resources.displayMetrics.density
        fun px(dp: Int) = (dp * density).toInt()

        v.txtTitle.text = activity.getString(R.string.update_sheet_title, release.version)
        v.txtSub.text = if (apk != null) {
            activity.getString(
                R.string.update_sheet_sub,
                current,
                Formatter.formatShortFileSize(activity, apk.size),
            )
        } else {
            activity.getString(R.string.update_sheet_sub_no_apk, current)
        }
        v.txtVersionBadge.text = activity.getString(R.string.update_version_badge, current, release.version)
        v.txtDate.text = formatDate(release.publishedAt)
            ?.let { activity.getString(R.string.update_published_format, it) }.orEmpty()
        v.txtDate.isVisible = v.txtDate.text.isNotEmpty()
        buildNotes(activity, v, release.notes)

        // Assigned as the sheet is shown below; no listener runs before then.
        lateinit var dialog: Dialog
        var step = Step.READY
        var job: Job? = null
        var installJob: Job? = null
        var closed = false
        var file: File? = null

        fun resetToReady() {
            step = Step.READY
            v.progressBox.isVisible = false
            v.progress.isVisible = true
            v.installHint.isVisible = false
            v.btnSkip.isVisible = true
            v.btnLater.isVisible = true
            v.btnLater.isEnabled = true
            v.btnPrimary.isVisible = true
            v.btnPrimary.isEnabled = true
            v.btnLater.text = activity.getString(R.string.update_button_later)
            v.btnPrimary.text = activity.getString(
                if (apk != null) R.string.update_button_update else R.string.update_button_open_page
            )
        }

        fun showFailed(failure: UpdateDownload.Failure?) {
            step = Step.FAILED
            val message = when (failure) {
                UpdateDownload.Failure.VERIFY -> R.string.update_failed_verify
                else -> R.string.update_failed_download
            }
            v.progressBox.isVisible = true
            v.progress.isVisible = false
            v.txtPercent.text = ""
            v.status.text = activity.getString(message)
            v.status.setTextColor(ContextCompat.getColor(activity, R.color.ws_danger))
            v.installHint.isVisible = false
            v.btnSkip.isVisible = false
            v.btnLater.isEnabled = true
            v.btnLater.text = activity.getString(R.string.update_button_close)
            v.btnPrimary.isVisible = true
            v.btnPrimary.isEnabled = true
            v.btnPrimary.text = activity.getString(R.string.update_button_retry)
        }

        fun updateProgress(read: Long, total: Long) {
            val percent = if (total > 0) ((read * 100) / total).toInt().coerceIn(0, 100) else 0
            v.status.setTextColor(ContextCompat.getColor(activity, R.color.ws_text_secondary))
            v.status.text = activity.getString(
                R.string.update_downloading,
                Formatter.formatShortFileSize(activity, read),
                Formatter.formatShortFileSize(activity, total),
            )
            v.txtPercent.text = activity.getString(R.string.update_percent, percent)
            v.progress.isIndeterminate = false
            v.progress.setProgressCompat(percent, true)
        }

        fun openUnknownSourcesSettings() {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}")
            )
            val opened = runCatching { activity.startActivity(intent) }.isSuccess
            if (!opened) {
                Toast.makeText(activity, R.string.update_install_settings_missing, Toast.LENGTH_LONG).show()
            }
        }

        fun openInstaller() {
            val f = file ?: return
            if (installJob?.isActive == true) return
            step = Step.INSTALL_READY
            v.progressBox.isVisible = true
            v.progress.isVisible = false
            v.txtPercent.text = ""
            v.status.setTextColor(ContextCompat.getColor(activity, R.color.ws_text_secondary))
            v.status.text = activity.getString(R.string.update_ready_install, release.version)
            v.installHint.isVisible = true
            v.installHint.text = activity.getString(R.string.update_install_preparing)
            v.btnSkip.isVisible = false
            v.btnLater.isEnabled = true
            v.btnLater.text = activity.getString(R.string.update_button_close)
            v.btnPrimary.isVisible = true
            v.btnPrimary.isEnabled = false
            v.btnPrimary.text = activity.getString(R.string.update_button_install)

            // Stream the checked APK into a PackageInstaller session off the main thread. The
            // installer's own answer (confirmation screen, success, failure) is a broadcast to
            // UpdateInstallReceiver, which opens the confirmation and tells the user the result.
            installJob = installScope.launch {
                // Dismissing the sheet (not rotating) cancels this job; the installer polls it per chunk
                // and before commit, abandoning the session instead of installing anyway.
                val self = currentCoroutineContext()[Job]
                val result = withContext(Dispatchers.IO) {
                    UpdateInstaller.install(activity.applicationContext, f) {
                        self?.isCancelled == true
                    }
                }
                installJob = null
                if (closed || step != Step.INSTALL_READY) return@launch
                // Committed: keep the button disabled so a second tap cannot start another
                // session while the installer is answering. Only a failure may retry.
                v.btnPrimary.isEnabled = result is UpdateInstaller.Result.Failed
                v.installHint.text = activity.getString(
                    when (result) {
                        UpdateInstaller.Result.Committed -> R.string.update_install_prompt
                        is UpdateInstaller.Result.Failed -> R.string.update_failed_install
                    }
                )
            }
        }

        fun onDownloaded(f: File) {
            file = f
            if (canInstall(activity)) {
                openInstaller()
            } else {
                step = Step.PERMISSION
                v.progressBox.isVisible = true
                v.progress.isVisible = false
                v.txtPercent.text = ""
                v.status.setTextColor(ContextCompat.getColor(activity, R.color.ws_text_secondary))
                v.status.text = activity.getString(R.string.update_ready_install, release.version)
                v.installHint.isVisible = true
                v.installHint.text = activity.getString(R.string.update_install_permission)
                v.btnSkip.isVisible = false
                v.btnLater.isEnabled = true
                v.btnLater.text = activity.getString(R.string.update_button_close)
                v.btnPrimary.isVisible = true
                v.btnPrimary.isEnabled = true
                v.btnPrimary.text = activity.getString(R.string.update_button_open_settings)
                openUnknownSourcesSettings()
            }
        }

        fun startDownload() {
            val a = apk ?: return
            step = Step.DOWNLOADING
            v.btnSkip.isVisible = false
            v.btnLater.isVisible = true
            v.btnLater.isEnabled = true
            v.btnLater.text = activity.getString(R.string.update_button_cancel)
            v.btnPrimary.isVisible = false
            v.installHint.isVisible = false
            v.progressBox.isVisible = true
            v.progress.isVisible = true
            v.progress.isIndeterminate = true
            v.txtPercent.text = ""
            v.status.setTextColor(ContextCompat.getColor(activity, R.color.ws_text_secondary))
            v.status.text = activity.getString(R.string.update_downloading_indeterminate)
            v.progress.setProgressCompat(0, false)
            job = activity.lifecycleScope.launch {
                val (downloaded, failure) = update.download(release) { read, total ->
                    if (step == Step.DOWNLOADING) updateProgress(read, total)
                }
                job = null
                if (!isActive) return@launch
                if (downloaded == null) {
                    showFailed(failure)
                } else {
                    onDownloaded(downloaded)
                }
            }
        }

        // Back from the unknown-apps settings with the permission granted: resume installing.
        val watcher = object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                if (step == Step.PERMISSION && canInstall(activity)) openInstaller()
            }
        }
        activity.lifecycle.addObserver(watcher)

        v.btnPrimary.setOnClickListener {
            when (step) {
                Step.READY -> if (apk != null) {
                    startDownload()
                } else {
                    dialog.dismiss()
                    openPage(activity, release.page)
                }
                Step.PERMISSION -> openUnknownSourcesSettings()
                Step.INSTALL_READY -> {
                    if (canInstall(activity)) {
                        openInstaller()
                    } else {
                        step = Step.PERMISSION
                        openUnknownSourcesSettings()
                    }
                }
                Step.FAILED -> if (apk != null) {
                    file?.delete()
                    file = null
                    startDownload()
                } else {
                    dialog.dismiss()
                    openPage(activity, release.page)
                }
                Step.DOWNLOADING -> Unit
            }
        }
        v.btnLater.setOnClickListener {
            if (step == Step.DOWNLOADING) {
                job?.cancel()
                job = null
                UpdateDownload.clearCache(activity)
                file = null
                resetToReady()
            } else {
                dialog.dismiss()
            }
        }
        v.btnSkip.setOnClickListener {
            UpdateCheck.skip(prefs, release)
            dialog.dismiss()
        }

        dialog = Dialog(activity)
        dialog.setContentView(v.root)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setGravity(Gravity.CENTER)

        // The sheet window is edge-to-edge and Material pads nothing for the navigation bar,
        // so the root adds the system-bar inset under its own padding: the answers
        // (이 버전 건너뛰기 / 나중에 / 업데이트) then sit clear of 3-button and gesture bars.
        val baseBottomPadding = v.root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(v.root) { view, insets ->
            val barsBottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            view.updatePadding(bottom = baseBottomPadding + barsBottom)
            insets
        }

        dialog.setOnShowListener {
            val lp = dialog.window?.attributes
            if (lp != null) {
                lp.width = minOf(activity.resources.displayMetrics.widthPixels - px(32), px(MAX_SHEET_WIDTH_DP))
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                dialog.window?.attributes = lp
            }
            v.root.requestApplyInsets()
        }
        dialog.setOnDismissListener {
            closed = true
            job?.cancel()
            job = null
            // Rotation dismisses the sheet too, but the install runs in a process scope
            // and should finish; only an explicit dismiss cancels it.
            if (!activity.isChangingConfigurations) {
                installJob?.cancel()
                installJob = null
            }
            activity.lifecycle.removeObserver(watcher)
            // The cache only: a downloaded APK a later check may still use stays until clean().
            if (step == Step.DOWNLOADING || step == Step.FAILED) UpdateDownload.clearCache(activity)
            onClose()
        }
        resetToReady()
        dialog.show()

        // Long release notes scroll inside the sheet instead of pushing the answers off screen.
        val maxNotesHeight = px(MAX_NOTES_HEIGHT_DP)
        fun capNotesHeight() {
            if (v.notesContent.height > maxNotesHeight &&
                v.notesScroll.layoutParams.height != maxNotesHeight
            ) {
                val lp = v.notesScroll.layoutParams
                lp.height = maxNotesHeight
                v.notesScroll.layoutParams = lp
            }
        }
        v.notesContent.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> capNotesHeight() }
        v.notesContent.post { capNotesHeight() }
    }

    /** Each release note line as a bullet row on the card. */
    private fun buildNotes(activity: AppCompatActivity, v: SheetUpdateBinding, lines: List<String>) {
        if (lines.isEmpty()) {
            v.notesScroll.isVisible = false
            v.noNotes.isVisible = true
            return
        }
        v.noNotes.isVisible = false
        val d = activity.resources.displayMetrics.density
        fun px(dp: Int) = (dp * d).toInt()
        lines.forEach { line ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, px(4), 0, px(4))
            }
            row.addView(TextView(activity).apply {
                text = "•"
                setTextColor(ContextCompat.getColor(activity, R.color.ws_accent))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = px(8) })
            row.addView(TextView(activity).apply {
                text = line
                setTextColor(ContextCompat.getColor(activity, R.color.ws_text_primary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setLineSpacing(0f, 1.2f)
                gravity = Gravity.START
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            v.notesContent.addView(row)
        }
    }

    /** "2026-12-29T08:13:22Z" as "2026년 12월 29일" in the device's locale, or null. */
    private fun formatDate(iso: String?): String? {
        if (iso.isNullOrBlank()) return null
        return runCatching {
            val parser = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val date = parser.parse(iso) ?: return null
            SimpleDateFormat("yyyy년 M월 d일", Locale.getDefault()).format(date)
        }.getOrNull()
    }

    private fun openPage(activity: AppCompatActivity, url: String) {
        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }
}
