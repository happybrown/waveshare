package com.waveshare.app.ui

import android.Manifest
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.waveshare.app.R
import com.waveshare.app.databinding.ActivitySettingsBinding
import com.waveshare.app.service.TransferForegroundService
import com.waveshare.app.storage.StorageAdapter
import com.waveshare.app.storage.TransferHistoryStore
import com.waveshare.app.update.ChangelogText
import com.waveshare.app.update.UpdateCheck
import com.waveshare.app.update.UpdateSheet
import com.waveshare.app.util.AllFilesAccess
import com.waveshare.app.util.AppPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Dedicated Settings screen (replaces the old AlertDialog):
 *  - 프로필 · 주변 공유: the name other devices see, background receiving (the receiver service),
 *    the default save folder (SAF), and the "모든 파일 접근" permission with a live status pill;
 *  - 화면: Light / Dark / System theme, applied immediately through AppCompatDelegate's
 *    default night mode, and the 숨김 파일 표시 switch (default off);
 *  - 앱 정보 및 업데이트: installed version, update check (UpdateCheck + UpdateSheet),
 *    reopening the guide, and clearing the transfer history.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var storage: StorageAdapter
    private lateinit var historyStore: TransferHistoryStore
    private lateinit var prefs: SharedPreferences
    private lateinit var updatePrefs: SharedPreferences

    private var checkingUpdate = false
    private var suppressSwitchCallback = false

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional: the service still runs without the notification */ }

    private val folderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val persisted = runCatching { storage.persistTreePermission(uri) }.isSuccess
        if (persisted) {
            prefs.edit().putString(TransferForegroundService.KEY_FOLDER_URI, uri.toString()).apply()
        }
        renderSaveFolder()
        val message = if (persisted) R.string.settings_folder_changed else R.string.settings_folder_failed
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        SystemBarInsets.apply(binding.root)

        storage = StorageAdapter(this)
        historyStore = TransferHistoryStore(this)
        prefs = getSharedPreferences(AppPreferences.PREFS_NAME, MODE_PRIVATE)
        updatePrefs = getSharedPreferences(UpdateCheck.PREFS_NAME, MODE_PRIVATE)

        binding.btnSettingsBack.setOnClickListener { finish() }

        binding.rowDisplayName.setOnClickListener { showDisplayNameDialog() }
        binding.switchBackgroundReceive.setOnCheckedChangeListener { _, checked ->
            onBackgroundReceiveToggled(checked)
        }
        // The whole row toggles the switch so the tap target matches the other settings rows.
        binding.rowBackgroundReceive.setOnClickListener {
            binding.switchBackgroundReceive.toggle()
        }
        binding.rowSaveFolder.setOnClickListener { pickSaveFolder() }
        binding.rowAllFiles.setOnClickListener { openAllFilesSettings() }

        binding.btnThemeSystem.setOnClickListener { selectTheme(AppPreferences.THEME_SYSTEM) }
        binding.btnThemeLight.setOnClickListener { selectTheme(AppPreferences.THEME_LIGHT) }
        binding.btnThemeDark.setOnClickListener { selectTheme(AppPreferences.THEME_DARK) }

        binding.switchShowHidden.setOnCheckedChangeListener { _, checked ->
            onShowHiddenToggled(checked)
        }
        // The whole row toggles the switch, like the background-receive row.
        binding.rowShowHidden.setOnClickListener {
            binding.switchShowHidden.toggle()
        }

        binding.btnCheckUpdate.setOnClickListener { checkForUpdate() }
        binding.btnChangelog.setOnClickListener { showChangelog() }
        binding.rowHelp.setOnClickListener { HelpDialog.show(this, firstRun = false) }
        binding.rowClearHistory.setOnClickListener { confirmClearHistory() }

        binding.txtSettingsFooter.text =
            getString(R.string.settings_footer, UpdateCheck.installedVersion(this))

        renderAll()

        // Rotated while an update download was running (or right as it finished): the
        // download kept going in UpdateDownloadManager, so show its sheet again here.
        if (savedInstanceState != null) {
            UpdateSheet.showIfActive(this, updatePrefs) { renderUpdateInfo() }
        }
    }

    override fun onResume() {
        super.onResume()
        // All-files access can be granted from system Settings and back; refresh every live value.
        renderAll()
    }

    private fun renderAll() {
        renderDisplayName()
        renderBackgroundReceive()
        renderSaveFolder()
        renderAllFilesStatus()
        renderTheme()
        renderShowHidden()
        renderUpdateInfo()
    }

    // ---- 다른 사람에게 보일 이름 ----

    private fun renderDisplayName() {
        val model = AppPreferences.deviceModelName()
        val custom = AppPreferences.customDisplayName(this)
        binding.txtDisplayName.text = AppPreferences.effectiveDisplayName(this)
        binding.txtDisplayNameHint.text = if (custom != null) {
            getString(R.string.settings_name_custom_hint)
        } else {
            getString(R.string.settings_name_default_hint, model)
        }
    }

    private fun showDisplayNameDialog() {
        val model = AppPreferences.deviceModelName()
        val d = resources.displayMetrics.density
        fun px(dp: Int) = (dp * d).toInt()

        val inputLayout = TextInputLayout(this).apply {
            isHintEnabled = false
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            setBoxCornerRadii(px(14).toFloat(), px(14).toFloat(), px(14).toFloat(), px(14).toFloat())
            setCounterEnabled(true)
            counterMaxLength = AppPreferences.MAX_DISPLAY_NAME_LENGTH
        }
        val input = TextInputEditText(this).apply {
            hint = model
            setText(AppPreferences.customDisplayName(this@SettingsActivity).orEmpty())
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 1
            setSingleLine()
            setPadding(px(14), px(12), px(14), px(12))
        }
        inputLayout.addView(input)

        // Live preview of exactly what nearby devices will list.
        val previewBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.bg_card_clean)
            setPadding(px(14), px(12), px(14), px(12))
        }
        val previewLabel = TextView(this).apply {
            text = getString(R.string.settings_name_preview_label)
            setTextColor(ContextCompat.getColor(context, R.color.ws_text_secondary))
            textSize = 12f
        }
        val previewName = TextView(this).apply {
            setTextColor(ContextCompat.getColor(context, R.color.ws_accent))
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val previewHint = TextView(this).apply {
            text = getString(R.string.settings_name_preview_fallback, model)
            setTextColor(ContextCompat.getColor(context, R.color.ws_text_secondary))
            textSize = 12f
        }
        previewBox.addView(previewLabel)
        previewBox.addView(previewName, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = px(2) })
        previewBox.addView(previewHint, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = px(2) })

        fun renderPreview(raw: String?) {
            previewName.text = AppPreferences.effectiveDisplayName(raw, model)
            previewHint.visibility =
                if (AppPreferences.sanitizeDisplayName(raw) == null) View.VISIBLE else View.GONE
        }
        renderPreview(input.text?.toString())
        input.doAfterTextChanged { renderPreview(it?.toString()) }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(24), px(8), px(24), 0)
        }
        container.addView(TextView(this).apply {
            text = getString(R.string.settings_name_dialog_message, model)
            setTextColor(ContextCompat.getColor(context, R.color.ws_text_secondary))
            textSize = 13f
            setLineSpacing(0f, 1.25f)
        })
        container.addView(inputLayout, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = px(14) })
        container.addView(previewBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = px(12) })

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_name_dialog_title)
            .setView(container)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save) { _, _ -> saveDisplayName(input.text?.toString()) }
            .create()

        // Inline reset action so the bottom bar stays a clean 2-button horizontal row.
        val resetLink = TextView(this).apply {
            text = getString(R.string.settings_name_reset)
            setTextColor(ContextCompat.getColor(context, R.color.ws_accent))
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(px(4), px(10), px(4), px(2))
            setOnClickListener {
                saveDisplayName(null)
                dialog.dismiss()
            }
        }
        container.addView(resetLink)
        dialog.show()
    }

    private fun saveDisplayName(raw: String?) {
        val saved = AppPreferences.setCustomDisplayName(this, raw)
        renderDisplayName()
        // Keep the running receiver's notification in step; MainActivity re-announces on return.
        if (AppPreferences.isSharingEnabled(this)) {
            TransferForegroundService.refreshNotification(this)
        }
        val message = if (saved == null) {
            getString(R.string.settings_name_reset_done, AppPreferences.deviceModelName())
        } else {
            getString(R.string.settings_name_saved, saved)
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    // ---- 백그라운드 수신 ----

    private fun renderBackgroundReceive() {
        val enabled = AppPreferences.isSharingEnabled(this)
        suppressSwitchCallback = true
        binding.switchBackgroundReceive.isChecked = enabled
        suppressSwitchCallback = false
        binding.txtBackgroundHint.text =
            getString(if (enabled) R.string.settings_bg_on else R.string.settings_bg_off)
    }

    private fun onBackgroundReceiveToggled(checked: Boolean) {
        if (suppressSwitchCallback) return
        AppPreferences.setSharingEnabled(this, checked)
        if (checked) {
            requestNotifPermissionIfNeeded()
            TransferForegroundService.start(this)
        } else if (TransferForegroundService.progress.value?.active != true) {
            TransferForegroundService.stop(this)
        }
        // Mid-transfer: leave the service up; it stops itself when the transfer finishes
        // and sharing is off (see TransferForegroundService.onProgress).
        renderBackgroundReceive()
        Toast.makeText(
            this,
            if (checked) R.string.settings_bg_toast_on else R.string.settings_bg_toast_off,
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun requestNotifPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // ---- 기본 저장 폴더 ----

    private fun renderSaveFolder() {
        val saved = prefs.getString(TransferForegroundService.KEY_FOLDER_URI, null)
        binding.txtSaveFolder.text = if (saved == null) {
            getString(R.string.settings_folder_default)
        } else {
            savedFolderLabel(saved)
        }
    }

    private fun savedFolderLabel(uriString: String): String {
        val segment = runCatching { Uri.parse(uriString).lastPathSegment }.getOrNull()
            .orEmpty().ifBlank { uriString }
        // SAF tree ids look like "primary:Download/WaveShare"; show the human part.
        return segment.substringAfter(':', segment)
    }

    private fun pickSaveFolder() {
        val current = prefs.getString(TransferForegroundService.KEY_FOLDER_URI, null)
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }
        try {
            folderPicker.launch(current)
        } catch (_: Exception) {
            Toast.makeText(this, R.string.settings_folder_pick_failed, Toast.LENGTH_SHORT).show()
        }
    }

    // ---- 모든 파일 접근 권한 ----

    private fun renderAllFilesStatus() {
        val granted = AllFilesAccess.hasAllFilesAccess(this)
        val label = getString(
            if (granted) R.string.settings_all_files_granted else R.string.settings_all_files_needed
        )
        binding.pillAllFiles.text = label
        binding.pillAllFiles.contentDescription =
            getString(R.string.settings_all_files_status_cd, label)
        val bg = ContextCompat.getColor(
            this, if (granted) R.color.ws_teal_soft else R.color.ws_cat_doc_bg
        )
        val fg = ContextCompat.getColor(
            this, if (granted) R.color.ws_teal else R.color.ws_cat_doc_fg
        )
        binding.pillAllFiles.backgroundTintList = ColorStateList.valueOf(bg)
        binding.pillAllFiles.setTextColor(fg)
    }

    private fun openAllFilesSettings() {
        if (!AllFilesAccess.openSettings(this)) {
            Toast.makeText(this, R.string.all_files_settings_missing, Toast.LENGTH_SHORT).show()
        }
    }

    // ---- 테마 ----

    private fun selectTheme(mode: String) {
        val normalized = AppPreferences.normalizeThemeMode(mode)
        if (AppPreferences.themeMode(this) == normalized) {
            renderTheme()
            return
        }
        AppPreferences.setThemeMode(this, normalized)
        renderTheme()
    }

    private fun renderTheme() {
        val mode = AppPreferences.themeMode(this)
        styleThemePill(binding.btnThemeSystem, mode == AppPreferences.THEME_SYSTEM)
        styleThemePill(binding.btnThemeLight, mode == AppPreferences.THEME_LIGHT)
        styleThemePill(binding.btnThemeDark, mode == AppPreferences.THEME_DARK)
    }

    private fun styleThemePill(btn: MaterialButton, active: Boolean) {
        val accent = ContextCompat.getColor(this, R.color.ws_accent)
        val accentSoft = ContextCompat.getColor(this, R.color.ws_accent_soft)
        val card = ContextCompat.getColor(this, R.color.ws_card)
        val stroke = ContextCompat.getColor(this, R.color.ws_stroke)
        val secondary = ContextCompat.getColor(this, R.color.ws_text_secondary)
        val d = resources.displayMetrics.density

        btn.backgroundTintList = ColorStateList.valueOf(if (active) accentSoft else card)
        btn.strokeColor = ColorStateList.valueOf(if (active) accent else stroke)
        btn.strokeWidth = ((if (active) 1.5f else 1f) * d).toInt().coerceAtLeast(1)
        btn.setTextColor(if (active) accent else secondary)
        btn.setTypeface(btn.typeface, if (active) Typeface.BOLD else Typeface.NORMAL)
        btn.isSelected = active
    }

    // ---- 숨김 파일 표시 ----

    private fun renderShowHidden() {
        suppressSwitchCallback = true
        binding.switchShowHidden.isChecked = AppPreferences.isShowHiddenFiles(this)
        suppressSwitchCallback = false
    }

    private fun onShowHiddenToggled(checked: Boolean) {
        if (suppressSwitchCallback) return
        // Files and MainActivity read the same key on resume, so lists refresh on return.
        AppPreferences.setShowHiddenFiles(this, checked)
    }

    // ---- 앱 업데이트 ----

    private fun renderUpdateInfo() {
        val versionName = UpdateCheck.installedVersion(this)
        binding.txtUpdateCurrent.text = getString(R.string.settings_about_version, versionName)
        binding.btnCheckUpdate.isEnabled = !checkingUpdate
        binding.btnCheckUpdate.text = getString(
            if (checkingUpdate) R.string.settings_update_checking else R.string.settings_update_check
        )
        if (checkingUpdate) return
        val state = UpdateCheck.state(updatePrefs)
        binding.txtUpdateState.text = when {
            state.answeredAt <= 0L -> getString(R.string.settings_update_state_never)
            state.skipped != null && state.latest == state.skipped ->
                getString(R.string.settings_update_state_skipped, state.latest)
            state.latest != null && UpdateCheck.compare(state.latest, versionName) > 0 ->
                getString(R.string.settings_update_state_newer, state.latest)
            state.latest != null ->
                getString(R.string.settings_update_state_latest, formatCheckTime(state.answeredAt))
            else -> getString(R.string.settings_update_state_never)
        }
    }

    private fun checkForUpdate() {
        if (checkingUpdate) return
        checkingUpdate = true
        renderUpdateInfo()
        binding.txtUpdateState.text = getString(R.string.settings_update_checking)
        val versionName = UpdateCheck.installedVersion(this)
        UpdateCheck.checkNow(updatePrefs, lifecycleScope, versionName, korean = wantsKorean()) { result ->
            checkingUpdate = false
            renderUpdateInfo()
            when (result) {
                is UpdateCheck.Result.Newer -> {
                    UpdateCheck.told(updatePrefs, result.release)
                    if (!isFinishing && !isDestroyed) {
                        UpdateSheet.show(this, result.release, updatePrefs) { renderUpdateInfo() }
                    }
                }
                UpdateCheck.Result.Latest -> Toast.makeText(
                    this,
                    getString(R.string.update_check_latest, versionName),
                    Toast.LENGTH_SHORT
                ).show()
                UpdateCheck.Result.Failed -> Toast.makeText(
                    this,
                    R.string.update_check_failed,
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /** True while the changelog is loading or its dialog is up, so rapid taps show one dialog. */
    private var changelogShowing = false

    /** Past changes from the bundled CHANGELOG.md, newest first, readable offline. */
    private fun showChangelog() {
        if (changelogShowing) return
        changelogShowing = true
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    assets.open("CHANGELOG.md").bufferedReader().use { it.readText() }
                }.getOrNull()?.let { ChangelogText.format(it) }
            }
            if (isFinishing || isDestroyed) {
                changelogShowing = false
                return@launch
            }
            val body = TextView(this@SettingsActivity).apply {
                setText(text?.ifBlank { null } ?: getString(R.string.settings_changelog_empty))
                textSize = 14f
                setPadding(dp(20), dp(8), dp(20), dp(8))
                setTextIsSelectable(true)
            }
            val scroll = android.widget.ScrollView(this@SettingsActivity).apply { addView(body) }
            MaterialAlertDialogBuilder(this@SettingsActivity)
                .setTitle(R.string.settings_changelog_title)
                .setView(scroll)
                .setPositiveButton(R.string.help_close, null)
                .setOnDismissListener { changelogShowing = false }
                .show()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun formatCheckTime(millis: Long): String =
        SimpleDateFormat("M월 d일 HH:mm", Locale.getDefault()).format(Date(millis))

    /** Korean release notes when the device language is Korean (the app's own copy is Korean). */
    private fun wantsKorean(): Boolean = Locale.getDefault().language == "ko"

    // ---- 전송 기록 지우기 ----

    private fun confirmClearHistory() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_history_confirm_title)
            .setMessage(R.string.settings_history_confirm_message)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.settings_history_confirm_action) { _, _ ->
                historyStore.clear()
                Toast.makeText(this, R.string.settings_history_cleared, Toast.LENGTH_SHORT).show()
            }
            .show()
    }
}
