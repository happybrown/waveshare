package com.waveshare.app.update

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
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
import androidx.core.view.isVisible
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.waveshare.app.R
import com.waveshare.app.databinding.SheetUpdateBinding
import com.waveshare.app.ui.DialogLayout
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
 * Neither the download nor the install belongs to this screen: the download runs in
 * UpdateDownloadManager's process scope and the install session in [installScope]. This sheet
 * only observes and draws them, so rotating the phone mid-download keeps the download going
 * (and the file in the cache); the recreated screen shows the sheet again via [showIfActive]
 * and reconnects to the same session.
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

    /**
     * Shows the sheet again on a recreated screen (after rotation) when the update download
     * this sheet started is still running, or finished while no screen was attached. Returns
     * true when a sheet was shown.
     */
    fun showIfActive(
        activity: AppCompatActivity,
        prefs: SharedPreferences,
        onClose: () -> Unit = {},
    ): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        val release = UpdateDownloadManager.release ?: return false
        if (!UpdateDownloadManager.hasLiveSession) return false
        show(activity, release, prefs, onClose)
        return true
    }

    fun show(
        activity: AppCompatActivity,
        release: UpdateCheck.Release,
        prefs: SharedPreferences,
        onClose: () -> Unit = {},
    ) {
        val v = SheetUpdateBinding.inflate(activity.layoutInflater)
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
        var installJob: Job? = null
        var sessionJob: Job? = null
        var closed = false
        var file: File? = null

        // ── Progress bar (progressRow: bar + % on one row, right above the status line) ──

        /** Nothing in flight (ready, permission, failed): drop the bar so only the status stays. */
        fun hideProgressBar() {
            v.progressRow.isVisible = false
            if (v.progress.isIndeterminate) v.progress.isIndeterminate = false
            v.progress.setProgressCompat(0, false)
            v.txtPercent.text = ""
        }

        /**
         * A spinning bar with no number: the download is starting, the whole size is not known
         * yet, or the checked APK is being streamed into the installer session.
         */
        fun showIndeterminateProgress() {
            v.progressRow.isVisible = true
            if (!v.progress.isIndeterminate) v.progress.isIndeterminate = true
            // The next determinate run starts from 0, not from where an earlier one stopped.
            v.progress.setProgressCompat(0, false)
            v.txtPercent.text = ""
        }

        /** A bar filled to [percent] with the number beside it ("42%"). */
        fun showDeterminateProgress(percent: Int) {
            v.progressRow.isVisible = true
            if (v.progress.isIndeterminate) v.progress.isIndeterminate = false
            v.progress.setProgressCompat(percent, true)
            v.txtPercent.text = activity.getString(R.string.update_percent, percent)
        }

        fun resetToReady() {
            step = Step.READY
            v.progressBox.isVisible = false
            hideProgressBar()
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
                UpdateDownload.Failure.CHECKSUM_MISSING -> R.string.update_failed_checksum_missing
                UpdateDownload.Failure.CHECKSUM_MISMATCH -> R.string.update_failed_checksum_mismatch
                UpdateDownload.Failure.SIGNATURE_MISMATCH -> R.string.update_failed_signature
                UpdateDownload.Failure.APK_UNREADABLE -> R.string.update_failed_apk_unreadable
                UpdateDownload.Failure.NOT_NEWER -> R.string.update_failed_not_newer
                UpdateDownload.Failure.VERSION_MISMATCH -> R.string.update_failed_version_mismatch
                else -> R.string.update_failed_download
            }
            v.progressBox.isVisible = true
            hideProgressBar()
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
            // null = the whole size is not known: spin the bar instead of claiming 0 %.
            val percent = UpdateProgress.percentOf(read, total)
            v.status.setTextColor(ContextCompat.getColor(activity, R.color.ws_text_secondary))
            if (percent == null) {
                showIndeterminateProgress()
                v.status.text = activity.getString(R.string.update_downloading_indeterminate)
            } else {
                showDeterminateProgress(percent)
                v.status.text = activity.getString(
                    R.string.update_downloading,
                    Formatter.formatShortFileSize(activity, read),
                    Formatter.formatShortFileSize(activity, total),
                )
            }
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
            // The bytes are in and checked; from here until Android's installer answers, the
            // bar spins so the hand-off after the download never looks stalled (BusEta style).
            showIndeterminateProgress()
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
                if (result is UpdateInstaller.Result.Committed) UpdateDownloadManager.consume()
                if (closed || step != Step.INSTALL_READY) return@launch
                // The installer has answered (its confirmation is Android's screen now), so
                // the in-flight bar has nothing left to say: hide it, the hint below carries it.
                hideProgressBar()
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

        fun onDownloaded(f: File, openSettings: Boolean = true) {
            file = f
            if (canInstall(activity)) {
                openInstaller()
            } else {
                step = Step.PERMISSION
                v.progressBox.isVisible = true
                hideProgressBar()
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
                if (openSettings) openUnknownSourcesSettings()
            }
            // Keep the session live at the permission/install step: rotating here re-shows
            // the sheet at this step (showIfActive) instead of losing the downloaded file.
            // It ends on explicit dismiss or when the installer commits.
            UpdateDownloadManager.markInstallReady()
        }

        fun showDownloadingUi() {
            step = Step.DOWNLOADING
            v.btnSkip.isVisible = false
            v.btnLater.isVisible = true
            v.btnLater.isEnabled = true
            v.btnLater.text = activity.getString(R.string.update_button_cancel)
            v.btnPrimary.isVisible = false
            v.installHint.isVisible = false
            v.progressBox.isVisible = true
            // Starts spinning at once; the first byte report turns it into a filling bar with %.
            showIndeterminateProgress()
            v.status.setTextColor(ContextCompat.getColor(activity, R.color.ws_text_secondary))
            v.status.text = activity.getString(R.string.update_downloading_indeterminate)
        }

        fun startDownload() {
            if (apk == null) return
            showDownloadingUi()
            // Runs in UpdateDownloadManager's process scope: rotating the screen does not
            // cancel the download or delete its file.
            UpdateDownloadManager.start(activity.applicationContext, release)
        }

        // Draws the process-scope download session on this screen. Rotation cancels this
        // collector (with the activity), never the download; the recreated screen's sheet
        // subscribes again (see the end of show()) and picks the session up where it is.
        fun observeSession() {
            sessionJob = activity.lifecycleScope.launch {
                UpdateDownloadManager.state.collect { s ->
                    if (closed) return@collect
                    val stateVersion = when (s) {
                        is UpdateDownloadManager.State.Downloading -> s.release.version
                        is UpdateDownloadManager.State.Done -> s.release.version
                        is UpdateDownloadManager.State.InstallReady -> s.release.version
                        is UpdateDownloadManager.State.Failed -> s.release.version
                        UpdateDownloadManager.State.Idle -> null
                    }
                    // A session for another version is not this sheet's business.
                    if (stateVersion != null && stateVersion != release.version) return@collect
                    when (s) {
                        is UpdateDownloadManager.State.Downloading -> {
                            if (step == Step.READY || step == Step.DOWNLOADING) {
                                if (step != Step.DOWNLOADING) showDownloadingUi()
                                updateProgress(s.read, s.total)
                            }
                        }
                        is UpdateDownloadManager.State.Done -> {
                            if (step == Step.DOWNLOADING || step == Step.READY) onDownloaded(s.file)
                        }
                        is UpdateDownloadManager.State.InstallReady -> {
                            // Restored after rotation at the permission/install step. Do not
                            // auto-open Settings again; the button offers it.
                            if (step == Step.READY) onDownloaded(s.file, openSettings = false)
                        }
                        is UpdateDownloadManager.State.Failed -> {
                            if (step == Step.DOWNLOADING) showFailed(s.failure)
                        }
                        UpdateDownloadManager.State.Idle -> {
                            if (step == Step.DOWNLOADING) resetToReady()
                        }
                    }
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
                        hideProgressBar()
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
                UpdateDownloadManager.cancel(activity)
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
        // Width, centering and the navigation-bar bottom padding are set before show(), so the
        // first frame is already final: the answers (이 버전 건너뛰기 / 나중에 / 업데이트) sit
        // clear of 3-button and gesture bars without a resize or re-pad jump after the sheet
        // appears.
        DialogLayout.prepareCenteredSheet(dialog, activity, v.root, MAX_SHEET_WIDTH_DP)
        dialog.setOnDismissListener {
            closed = true
            sessionJob?.cancel()
            // Rotation dismisses the sheet too, but the download (UpdateDownloadManager) and
            // the install (installScope) run in process scopes and should finish; only an
            // explicit dismiss cancels them.
            if (!activity.isChangingConfigurations) {
                installJob?.cancel()
                installJob = null
                if (step == Step.DOWNLOADING) {
                    UpdateDownloadManager.cancel(activity)
                }
                if (step == Step.PERMISSION || step == Step.INSTALL_READY) {
                    UpdateDownloadManager.consume()
                }
                // The cache only: a downloaded APK a later check may still use stays until clean().
                if (step == Step.DOWNLOADING || step == Step.FAILED) UpdateDownload.clearCache(activity)
                if (step == Step.FAILED) UpdateDownloadManager.reset()
            }
            activity.lifecycle.removeObserver(watcher)
            onClose()
        }
        resetToReady()
        dialog.show()
        // After the dialog is up: a session already running for this version (the screen was
        // rotated mid-download) is drawn immediately instead of the READY layout.
        observeSession()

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
