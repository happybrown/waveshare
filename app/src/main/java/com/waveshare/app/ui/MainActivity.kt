package com.waveshare.app.ui

import android.Manifest
import android.app.Dialog
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.webkit.MimeTypeMap
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.waveshare.app.R
import com.waveshare.app.databinding.ActivityMainBinding
import com.waveshare.app.databinding.ItemPeerBinding
import com.waveshare.app.databinding.ItemRecentFileBinding
import com.waveshare.app.databinding.SheetMyQrBinding
import com.waveshare.app.discovery.PeerDevice
import com.waveshare.app.discovery.UdpDiscoveryEngine
import com.waveshare.app.pairing.PairingTarget
import com.waveshare.app.pairing.QrCodeBitmap
import com.waveshare.app.pairing.QrMessages
import com.waveshare.app.pairing.QrPairResult
import com.waveshare.app.pairing.QrPairingUri
import com.waveshare.app.pairing.QrScannerActivity
import com.waveshare.app.service.PendingPairPrompt
import com.waveshare.app.service.TransferForegroundService
import com.waveshare.app.storage.StorageAdapter
import com.waveshare.app.storage.TransferHistoryFormat
import com.waveshare.app.storage.TransferHistoryStore
import com.waveshare.app.storage.TransferRecord
import com.waveshare.app.transfer.FileItemMeta
import com.waveshare.app.transfer.TransferProtocol
import com.waveshare.app.update.UpdateCheck
import com.waveshare.app.update.UpdateDownload
import com.waveshare.app.update.UpdateDownloadManager
import com.waveshare.app.update.UpdateSheet
import com.waveshare.app.util.AllFilesAccess
import com.waveshare.app.util.AppPreferences
import com.waveshare.app.util.DeviceTier
import com.waveshare.app.util.FileMetadataFormat
import com.waveshare.app.util.FileNames
import com.waveshare.app.util.LocalFiles
import com.waveshare.app.util.NetworkUtils
import com.waveshare.app.util.StorageBreakdown
import com.waveshare.app.util.TransferStatusFormat
import java.io.File
import java.io.InputStream
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Files-first home. WaveShare opens as a calm file manager (storage usage,
 * categories, quick access). Nearby LAN sharing is a toggle: when ON, the
 * sharing panel (discovery, peers, manual IP, clipboard, transfer progress,
 * history) appears and the foreground transfer service starts; when OFF the
 * service and UDP discovery stop so there is no idle background work.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var discovery: UdpDiscoveryEngine
    private lateinit var storage: StorageAdapter
    private lateinit var historyStore: TransferHistoryStore
    private var selectedFolderUri: Uri? = null
    private var targetPeerForSend: PeerDevice? = null
    private var latestPeers: List<PeerDevice> = emptyList()
    private var pendingShareUris: List<Uri> = emptyList()
    /** The launch share intent was already turned into [pendingShareUris] (saved across rotation). */
    private var shareIntentHandled = false
    private var scanning = false
    private var scanFailed = false
    private var shareEnabled = false
    private var transferActive = false
    private var shownPromptId: Long = -1L
    private var pairDialog: Dialog? = null
    private var sendConfirmDialog: Dialog? = null
    /** The "내 QR 보기" modal; kept so it is dismissed when the activity leaves the screen. */
    private var myQrDialog: Dialog? = null
    private var myIpAddress: String? = null
    private var dotAnimator: ObjectAnimator? = null
    private var lastPeerSignature: List<String> = emptyList()

    /** Keeps the home screen in step when Settings changes the name other devices see. */
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppPreferences.KEY_DEVICE_ALIAS || key == AppPreferences.KEY_DEVICE_NAME_LEGACY) {
            runOnUiThread { refreshIdentity() }
        }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

    /** CAMERA is requested only when "QR 스캔 연결" is tapped; a "no" falls back to address entry. */
    private val cameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) launchQrScanner() else showQrCameraDeniedDialog()
    }

    private val qrScannerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val raw = result.data?.getStringExtra(QrScannerActivity.EXTRA_RESULT)
        if (result.resultCode == RESULT_OK && raw != null) {
            handleQrScanResult(raw)
        }
    }

    private val folderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            val persisted = runCatching { storage.persistTreePermission(uri) }.isSuccess
            selectedFolderUri = uri
            if (persisted) {
                getSharedPreferences(TransferForegroundService.PREFS_NAME, MODE_PRIVATE).edit()
                    .putString(TransferForegroundService.KEY_FOLDER_URI, uri.toString()).apply()
            }
            val label = folderLabel(uri)
            val suffix = if (persisted) "" else getString(R.string.main_save_path_permission_failed)
            binding.txtSavePath.text = getString(R.string.main_save_path_format, label + suffix)
        }
    }

    private val sendFilePicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val peer = targetPeerForSend ?: return@registerForActivityResult
        if (uris.isNotEmpty()) {
            sendUrisToPeer(peer, uris)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        storage = StorageAdapter(this)
        historyStore = TransferHistoryStore(this)
        discovery = UdpDiscoveryEngine(
            context = this,
            deviceNameProvider = { currentDeviceName() }
        )

        refreshMyIpDisplay()
        renderStorage()

        if (savedInstanceState != null) {
            val restored = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                savedInstanceState.getParcelableArrayList(STATE_PENDING_URIS, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                savedInstanceState.getParcelableArrayList(STATE_PENDING_URIS)
            }
            if (!restored.isNullOrEmpty()) {
                pendingShareUris = restored
            }
            shareIntentHandled = savedInstanceState.getBoolean(STATE_SHARE_HANDLED, false)
        }

        renderHistory()
        refreshSavePathLabel()
        refreshIdentity()

        binding.btnPickFolder.setOnClickListener {
            try {
                folderPicker.launch(selectedFolderUri)
            } catch (_: Exception) {
                Toast.makeText(this, R.string.save_path_default, Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnToggleScan.setOnClickListener { toggleScanning() }
        binding.btnManualConnect.setOnClickListener { showManualIpDialog() }
        binding.btnShowQr.setOnClickListener { showMyQrSheet() }
        binding.btnScanQr.setOnClickListener { requestQrScan() }
        binding.btnSendClipboard.setOnClickListener { queueClipboardText() }
        binding.btnClearHistory.setOnClickListener {
            historyStore.clear()
            renderHistory()
            Toast.makeText(this, R.string.history_cleared, Toast.LENGTH_SHORT).show()
        }
        binding.btnHelp.setOnClickListener { HelpDialog.show(this, firstRun = false) }
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.btnExit.setOnClickListener { showExitConfirmDialog() }
        binding.txtMyIp.setOnClickListener { copyMyIp() }
        binding.btnGrantAllFiles.setOnClickListener {
            if (!AllFilesAccess.openSettings(this)) {
                Toast.makeText(this, R.string.all_files_settings_missing, Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnRecentAll.setOnClickListener { openFilesCategory("recent") }

        // File manager first: quick access + category grid open FilesActivity directly.
        binding.btnFiles.setOnClickListener {
            startActivity(Intent(this, FilesActivity::class.java))
        }
        binding.btnFavorites.setOnClickListener {
            startActivity(
                Intent(this, FilesActivity::class.java)
                    .putExtra(FilesActivity.EXTRA_MODE, FilesActivity.MODE_FAVORITES)
            )
        }
        binding.btnTrash.setOnClickListener {
            startActivity(
                Intent(this, FilesActivity::class.java)
                    .putExtra(FilesActivity.EXTRA_MODE, FilesActivity.MODE_TRASH)
            )
        }
        binding.catImage.setOnClickListener { openFilesCategory("image") }
        binding.catVideo.setOnClickListener { openFilesCategory("video") }
        binding.catAudio.setOnClickListener { openFilesCategory("audio") }
        binding.catDocument.setOnClickListener { openFilesCategory("document") }
        binding.catDownload.setOnClickListener { openFilesCategory("download") }
        binding.catRecent.setOnClickListener { openFilesCategory("recent") }

        // Nearby share toggle: remembered, default OFF on a fresh launch.
        shareEnabled = AppPreferences.isSharingEnabled(this)
        binding.switchShare.isChecked = shareEnabled
        applyShareState(shareEnabled, persist = false, animate = false)
        binding.switchShare.setOnCheckedChangeListener { _, checked ->
            applyShareState(checked, persist = true, animate = true)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    discovery.peers.collect { peers ->
                        latestPeers = peers
                        renderPeerList(peers)
                    }
                }
                launch {
                    TransferForegroundService.pendingPair.collect { prompt ->
                        if (prompt != null && prompt.id != shownPromptId) {
                            // A queued prompt took over (the previous one timed out or was
                            // decided): close its dialog instead of stacking a second one.
                            pairDialog?.dismiss()
                            shownPromptId = prompt.id
                            pairDialog = showIncomingPairDialog(prompt)
                        } else if (prompt == null) {
                            pairDialog?.dismiss()
                            pairDialog = null
                            shownPromptId = -1L
                        }
                    }
                }
                launch {
                    TransferForegroundService.progress.collect { p ->
                        if (p != null) updateTransferProgressUi(p)
                    }
                }
            }
        }

        handleShareIntentOnce(intent)
        if (savedInstanceState == null && pendingShareUris.isEmpty() &&
            HelpDialog.shouldShowOnLaunch(this)
        ) {
            HelpDialog.show(this, firstRun = true)
        }

        // Silent in-app update check: at most once per 12h on launch, network errors ignored.
        if (savedInstanceState == null) {
            val version = UpdateCheck.installedVersion(this)
            lifecycleScope.launch(Dispatchers.IO) { UpdateDownload.clean(this@MainActivity, version) }
            val updatePrefs = getSharedPreferences(UpdateCheck.PREFS_NAME, MODE_PRIVATE)
            UpdateCheck.checkIfDue(updatePrefs, lifecycleScope, version, korean = wantsKorean()) { release ->
                UpdateCheck.told(updatePrefs, release)
                if (!isFinishing && !isDestroyed) UpdateSheet.show(this, release, updatePrefs)
            }
        } else {
            // Rotated while an update download was running (or right as it finished): the
            // download kept going in UpdateDownloadManager, so show its sheet again.
            val updatePrefs = getSharedPreferences(UpdateCheck.PREFS_NAME, MODE_PRIVATE)
            UpdateSheet.showIfActive(this, updatePrefs)
        }
    }

    // ---- Files-first home ----

    private fun openFilesCategory(category: String) {
        startActivity(
            Intent(this, FilesActivity::class.java)
                .putExtra(FilesActivity.EXTRA_CATEGORY, category)
        )
    }

    private fun renderStorage() {
        runCatching {
            val stat = StatFs(Environment.getDataDirectory().path)
            val total = stat.totalBytes
            val available = stat.availableBytes
            val used = total - available
            val pct = FileNames.usedPercent(used, total)
            binding.txtStorageSize.text = FileNames.formatSize(used)
            binding.txtStorageFree.text = getString(
                R.string.main_storage_free_format,
                FileNames.formatSize(total),
                FileNames.formatSize(available)
            )
            binding.txtStoragePercent.text = getString(R.string.main_storage_percent, pct)
            binding.barStorageSegments.setFallback(
                pct / 100f,
                ContextCompat.getColor(this, R.color.ws_accent)
            )
        }
    }

    // ---- Category counts (MediaStore, safely guarded) ----

    private fun refreshCategoryCounts() {
        lifecycleScope.launch {
            val counts = withContext(Dispatchers.IO) {
                runCatching { queryCategoryCounts() }.getOrNull()
            } ?: return@launch
            binding.txtCountImage.text = categoryCountLabel(counts["image"])
            binding.txtCountVideo.text = categoryCountLabel(counts["video"])
            binding.txtCountAudio.text = categoryCountLabel(counts["audio"])
            binding.txtCountDocument.text = categoryCountLabel(counts["document"])
            binding.txtCountDownload.text = categoryCountLabel(counts["download"])
            binding.txtCountRecent.text = categoryCountLabel(counts["recent"])
            renderBreakdown(counts)
        }
    }

    private fun categoryCountLabel(count: Int?): String =
        if (count == null) getString(R.string.main_category_count_none)
        else getString(R.string.main_category_count, count)

    private fun hasReadPermission(cat: String): Boolean {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            when (cat) {
                "image" -> listOf(Manifest.permission.READ_MEDIA_IMAGES)
                "video" -> listOf(Manifest.permission.READ_MEDIA_VIDEO)
                "audio" -> listOf(Manifest.permission.READ_MEDIA_AUDIO)
                else -> return true
            }
        } else {
            listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        return perms.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun queryCategoryCounts(): Map<String, Int?> {
        val out = mutableMapOf<String, Int?>()
        // Hidden dot-files stay out of every count unless 숨김 파일 표시 is on in Settings.
        val showHidden = AppPreferences.isShowHiddenFiles(this)
        val visibleOnly = hiddenFilter(showHidden)
        // MANAGE_EXTERNAL_STORAGE also unlocks the MediaStore media collections.
        val allAccess = AllFilesAccess.hasAllFilesAccess(this) && Build.VERSION.SDK_INT >= 30
        out["image"] = if (allAccess || hasReadPermission("image")) {
            runCatching { countMedia(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, visibleOnly, null) }.getOrNull()
        } else null
        out["video"] = if (allAccess || hasReadPermission("video")) {
            runCatching { countMedia(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, visibleOnly, null) }.getOrNull()
        } else null
        out["audio"] = if (allAccess || hasReadPermission("audio")) {
            runCatching { countMedia(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, visibleOnly, null) }.getOrNull()
        } else null

        if (allAccess) {
            // Real Download & Document counts from the filesystem (fast, capped scan)
            // instead of a dash — includes PDF/HWP/DOCX/ZIP that MediaStore hides.
            out["download"] = runCatching { LocalFiles.countDownloadFiles(showHidden = showHidden) }.getOrNull()
            out["document"] = runCatching { LocalFiles.countDocumentFiles(showHidden = showHidden) }.getOrNull()
            out["recent"] = runCatching { countRecentWithAccess(showHidden) }.getOrNull()
        } else {
            val filesAllowed = hasReadPermission("document")
            out["document"] = if (!filesAllowed) null else runCatching { countDocuments(showHidden) }.getOrNull()
            out["download"] = if (!filesAllowed) null else runCatching { countDownloads(showHidden) }.getOrNull()
            out["recent"] = if (!filesAllowed) null else runCatching { countRecent(showHidden) }.getOrNull()
        }

        // "Other" slice for the segmented bar = all files minus the four known categories.
        val mediaKnown = out["image"] != null && out["video"] != null && out["audio"] != null
        val known = listOf("image", "video", "audio", "document").sumOf { out[it] ?: 0 }
        val total = if (mediaKnown) {
            runCatching { countMedia(MediaStore.Files.getContentUri("external"), visibleOnly, null) }.getOrNull()
        } else null
        out["other"] = if (total != null) (total - known).coerceAtLeast(0) else null
        return out
    }

    /** SQL selection that leaves dot-files out unless [showHidden]; null means no filter needed. */
    private fun hiddenFilter(showHidden: Boolean): String? =
        if (showHidden) null else "${MediaStore.MediaColumns.DISPLAY_NAME} NOT LIKE '.%'"

    /** Joins two optional SQL selections with AND. */
    private fun andSelection(a: String?, b: String?): String? = when {
        a == null -> b
        b == null -> a
        else -> "($a) AND ($b)"
    }

    private fun countMedia(uri: Uri, selection: String?, args: Array<String>?): Int {
        contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), selection, args, null)
            ?.use { cursor -> return cursor.count }
        return 0
    }

    private fun countDocuments(showHidden: Boolean): Int? {
        val collection = MediaStore.Files.getContentUri("external")
        if (Build.VERSION.SDK_INT >= 30) {
            val n = countMedia(
                collection,
                andSelection("${MediaStore.Files.FileColumns.MEDIA_TYPE} = ?", hiddenFilter(showHidden)),
                arrayOf(MediaStore.Files.FileColumns.MEDIA_TYPE_DOCUMENT.toString())
            )
            // Android 13+ scoped storage may hide other apps' documents; show a quiet dash
            // instead of a misleading zero.
            return if (Build.VERSION.SDK_INT >= 33 && n == 0) null else n
        }
        var count = 0
        contentResolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE),
            null, null, null
        )?.use { cursor ->
            val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
            while (cursor.moveToNext()) {
                if (nameCol < 0) continue
                val name = cursor.getString(nameCol) ?: continue
                if (!showHidden && FileNames.isHiddenName(name)) continue
                val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                if (FileNames.categoryOf(name, mime) == "document") count++
            }
        }
        return count
    }

    private fun countDownloads(showHidden: Boolean): Int? {
        if (Build.VERSION.SDK_INT >= 29) {
            val n = countMedia(MediaStore.Downloads.EXTERNAL_CONTENT_URI, hiddenFilter(showHidden), null)
            return if (Build.VERSION.SDK_INT >= 33 && n == 0) null else n
        }
        return countMedia(
            MediaStore.Files.getContentUri("external"),
            andSelection("${MediaStore.MediaColumns.DATA} LIKE ?", hiddenFilter(showHidden)),
            arrayOf("%/Download/%")
        )
    }

    private fun countRecent(showHidden: Boolean): Int? {
        val cutoffSec = (System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000) / 1000L
        val n = countMedia(
            MediaStore.Files.getContentUri("external"),
            andSelection("${MediaStore.MediaColumns.DATE_MODIFIED} >= ?", hiddenFilter(showHidden)),
            arrayOf(cutoffSec.toString())
        )
        return if (Build.VERSION.SDK_INT >= 33 && n == 0) null else n
    }

    private fun countRecentWithAccess(showHidden: Boolean): Int {
        val cutoffMs = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000
        val media = countMedia(
            MediaStore.Files.getContentUri("external"),
            andSelection("${MediaStore.MediaColumns.DATE_MODIFIED} >= ?", hiddenFilter(showHidden)),
            arrayOf((cutoffMs / 1000L).toString())
        )
        val local = LocalFiles.countRecentFiles(cutoffMs, showHidden)
        return maxOf(media, local)
    }

    // ---- Wave 3: segmented breakdown, all-files banner, recent file preview ----

    private fun renderAllFilesBanner() {
        val show = Build.VERSION.SDK_INT >= 30 && !AllFilesAccess.hasAllFilesAccess(this)
        binding.cardAllFilesAccess.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun renderBreakdown(counts: Map<String, Int?>) {
        val segments = StorageBreakdown.segments(
            counts["image"], counts["video"], counts["audio"], counts["document"], counts["other"]
        )
        if (segments.isEmpty()) {
            binding.barStorageSegments.setSegments(emptyList())
            binding.txtBreakdownLegend.visibility = View.GONE
            return
        }
        binding.barStorageSegments.setSegments(
            segments.map { segment ->
                SegmentedStorageBar.Segment(breakdownColor(segment.key), segment.fraction)
            }
        )
        val legend = SpannableStringBuilder()
        segments.forEachIndexed { index, segment ->
            if (index > 0) legend.append("   ")
            val dotStart = legend.length
            legend.append("●")
            legend.setSpan(
                ForegroundColorSpan(breakdownColor(segment.key)),
                dotStart,
                legend.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            legend.append(" ")
            legend.append(breakdownLabel(segment.key))
            legend.append(" ")
            legend.append(segment.count.toString())
        }
        binding.txtBreakdownLegend.text = legend
        binding.txtBreakdownLegend.visibility = View.VISIBLE
    }

    private fun breakdownColor(key: String): Int {
        val res = when (key) {
            "image" -> R.color.ws_cat_image_fg
            "video" -> R.color.ws_cat_video_fg
            "audio" -> R.color.ws_cat_audio_fg
            "document" -> R.color.ws_cat_doc_fg
            else -> R.color.ws_text_muted
        }
        return ContextCompat.getColor(this, res)
    }

    private fun breakdownLabel(key: String): String = getString(
        when (key) {
            "image" -> R.string.files_cat_image
            "video" -> R.string.files_cat_video
            "audio" -> R.string.files_cat_audio
            "document" -> R.string.files_cat_document
            else -> R.string.main_breakdown_other
        }
    )

    private data class RecentFile(
        val name: String,
        val size: Long,
        val modified: Long,
        val mime: String?,
        val uri: Uri,
        val file: File?
    )

    private fun refreshRecentFiles() {
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                runCatching { loadRecentFiles() }.getOrNull()
            }.orEmpty()
            renderRecentFiles(items)
        }
    }

    private fun loadRecentFiles(): List<RecentFile> {
        val candidates = ArrayList<RecentFile>()
        val showHidden = AppPreferences.isShowHiddenFiles(this)
        runCatching {
            val collection = MediaStore.Files.getContentUri("external")
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.MIME_TYPE
            )
            contentResolver.query(
                collection, projection, null, null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val dateCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val mimeCol = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                while (cursor.moveToNext() && candidates.size < 30) {
                    val name = cursor.getString(nameCol) ?: continue
                    if (!showHidden && FileNames.isHiddenName(name)) continue
                    val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                    // MediaStore.DATE_MODIFIED is in seconds; normalize to millis (already-ms values pass through).
                    val rawDate = if (dateCol >= 0 && !cursor.isNull(dateCol)) cursor.getLong(dateCol) else 0L
                    val rawSize = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else -1L
                    candidates.add(
                        RecentFile(
                            name = name,
                            size = rawSize,
                            modified = FileMetadataFormat.normalizeEpoch(rawDate),
                            mime = mime,
                            uri = ContentUris.withAppendedId(collection, cursor.getLong(idCol)),
                            file = null
                        )
                    )
                }
            }
        }
        if (AllFilesAccess.hasAllFilesAccess(this)) {
            val local = runCatching {
                LocalFiles.scanRecent(showHidden, 0L, 400, 2)
            }.getOrNull().orEmpty()
            local.forEach { item ->
                val file = File(item.path)
                candidates.add(
                    RecentFile(
                        name = item.name,
                        size = item.size,
                        modified = item.modified,
                        mime = MimeTypeMap.getSingleton()
                            .getMimeTypeFromExtension(FileNames.extensionOf(item.name)),
                        uri = Uri.fromFile(file),
                        file = file
                    )
                )
            }
        }
        val seen = HashSet<String>()
        return candidates.sortedByDescending { it.modified }
            .filter { seen.add("${it.name}|${it.size}") }
            .take(3)
    }

    private fun renderRecentFiles(items: List<RecentFile>) {
        binding.recentFilesList.removeAllViews()
        binding.txtRecentFilesEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        items.forEach { item ->
            val row = ItemRecentFileBinding.inflate(layoutInflater, binding.recentFilesList, false)
            val category = FileNames.categoryOf(item.name, item.mime)
            row.txtRecentIcon.text = recentIcon(category, item.name)
            row.txtRecentIcon.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, recentBg(category)))
            row.txtRecentIcon.setTextColor(ContextCompat.getColor(this, recentFg(category)))
            row.txtRecentName.text = item.name
            row.txtRecentMeta.text =
                "${FileMetadataFormat.formatSize(item.size)} · ${friendlyTime(item.modified)}"
            row.root.contentDescription = item.name
            row.root.setOnClickListener { openRecentFile(item) }
            binding.recentFilesList.addView(row.root)
        }
    }

    private fun recentIcon(category: String, name: String): String = when (category) {
        "image" -> "🖼"
        "video" -> "🎬"
        "audio" -> "🎵"
        "document" -> if (FileNames.extensionOf(name) == "pdf") "📕" else "📄"
        "archive" -> "🗜"
        else -> if (FileNames.extensionOf(name) == "apk") "📦" else "📄"
    }

    private fun recentBg(category: String): Int = when (category) {
        "image" -> R.color.ws_cat_image_bg
        "video" -> R.color.ws_cat_video_bg
        "audio" -> R.color.ws_cat_audio_bg
        "document" -> R.color.ws_cat_doc_bg
        "archive" -> R.color.ws_cat_download_bg
        else -> R.color.ws_subtle
    }

    private fun recentFg(category: String): Int = when (category) {
        "image" -> R.color.ws_cat_image_fg
        "video" -> R.color.ws_cat_video_fg
        "audio" -> R.color.ws_cat_audio_fg
        "document" -> R.color.ws_cat_doc_fg
        "archive" -> R.color.ws_cat_download_fg
        else -> R.color.ws_text_secondary
    }

    private fun friendlyTime(millis: Long): String =
        FileMetadataFormat.formatModified(
            millis, System.currentTimeMillis(), getString(R.string.files_date_none)
        )

    private fun openRecentFile(item: RecentFile) {
        val uri = item.file?.let { file ->
            runCatching {
                FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            }.getOrNull()
        } ?: item.uri
        val mime = item.mime ?: contentResolver.getType(uri) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(intent) }.onFailure {
            Toast.makeText(this, R.string.files_no_app, Toast.LENGTH_SHORT).show()
        }
    }

    // ---- Nearby share toggle ----

    /** Glides the sharing panel open/closed with a light framework transition (no extra deps). */
    private fun animatePanelChange() {
        val parent = binding.panelSharing.parent as? ViewGroup ?: return
        val transition = AutoTransition().apply {
            duration = 240L
            interpolator = DecelerateInterpolator()
            addTarget(binding.panelSharing)
            addTarget(binding.shareOffHint)
        }
        TransitionManager.beginDelayedTransition(parent, transition)
    }

    private fun applyShareState(enabled: Boolean, persist: Boolean, animate: Boolean = true) {
        shareEnabled = enabled
        if (persist) AppPreferences.setSharingEnabled(this, enabled)
        if (animate) animatePanelChange()
        binding.panelSharing.visibility = if (enabled) View.VISIBLE else View.GONE
        binding.shareOffHint.visibility = if (enabled) View.GONE else View.VISIBLE
        binding.txtShareState.text = getString(
            if (enabled) R.string.main_share_state_on else R.string.main_share_state_off
        )
        if (enabled) {
            requestNotifPermissionIfNeeded()
            TransferForegroundService.start(this)
            scanning = discovery.start(lifecycleScope)
            scanFailed = !scanning
            updateScanStatus()
        } else {
            discovery.stop()
            scanning = false
            scanFailed = false
            latestPeers = emptyList()
            renderPeerList(emptyList())
            binding.progressTransfer.visibility = View.GONE
            updateScanStatus()
            if (!transferActive) TransferForegroundService.stop(this)
        }
    }

    private fun toggleScanning() {
        if (scanning) {
            discovery.stop()
            scanning = false
            scanFailed = false
        } else {
            scanning = discovery.start(lifecycleScope)
            scanFailed = !scanning
        }
        updateScanStatus()
    }

    private fun updateScanStatus() {
        updateScanPulse()
        if (!shareEnabled) return
        binding.txtScanStatus.text = when {
            scanning -> getString(R.string.share_scanning)
            scanFailed -> getString(R.string.share_scan_failed)
            else -> getString(R.string.share_scan_stopped)
        }
        binding.btnToggleScan.text = getString(if (scanning) R.string.scan_stop else R.string.scan_restart)
    }

    /** Gently pulses the live status dot while discovery is actively scanning. */
    private fun updateScanPulse() {
        dotAnimator?.cancel()
        dotAnimator = null
        val active = shareEnabled && scanning
        binding.viewScanDot.alpha = 1f
        binding.viewScanDot.setBackgroundResource(if (active) R.drawable.bg_dot_on else R.drawable.bg_dot_off)
        if (active) {
            dotAnimator = ObjectAnimator.ofFloat(binding.viewScanDot, View.ALPHA, 1f, 0.3f).apply {
                duration = 850L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
                start()
            }
        }
    }

    private fun copyMyIp() {
        val ip = myIpAddress ?: return
        copyToClipboard("WaveShare IP", ip)
        Toast.makeText(this, getString(R.string.ip_copied, ip), Toast.LENGTH_SHORT).show()
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    /** Tappable peer rows; empty state stays visible until a device appears. */
    private fun renderPeerList(peers: List<PeerDevice>) {
        binding.peerList.removeAllViews()
        val isEmpty = peers.isEmpty()
        binding.txtPeers.visibility = if (isEmpty) View.VISIBLE else View.GONE
        binding.imgPeersEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
        if (isEmpty) {
            lastPeerSignature = emptyList()
            binding.txtPeers.text =
                getString(R.string.peers_empty_title) + "\n" + getString(R.string.peers_empty_hint)
            return
        }
        val signature = peers.map { "${it.deviceId}@${it.ipAddress}" }
        val animateIn = signature != lastPeerSignature
        lastPeerSignature = signature
        val liftPx = 6f * resources.displayMetrics.density
        peers.forEachIndexed { index, peer ->
            val row = ItemPeerBinding.inflate(layoutInflater, binding.peerList, false)
            row.txtPeerName.text = peer.displayName
            row.txtPeerMeta.text = listOf(peer.model, peer.ipAddress)
                .filter { it.isNotBlank() }.distinct().joinToString(" · ")
            row.root.contentDescription = getString(R.string.peer_send_cd, peer.displayName)
            row.root.setOnClickListener { proceedToSendOrPick(peer) }
            if (animateIn) {
                row.root.alpha = 0f
                row.root.translationY = liftPx
                row.root.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setStartDelay((index * 36L).coerceAtMost(216L))
                    .setDuration(220L)
                    .start()
            }
            binding.peerList.addView(row.root)
        }
    }

    private fun updateTransferProgressUi(p: com.waveshare.app.transfer.TransferProgress) {
        transferActive = p.active
        val pct = TransferStatusFormat.percent(p.transferredBytes, p.totalBytes)
        binding.progressTransfer.visibility = if (p.active) View.VISIBLE else View.GONE
        binding.progressTransfer.progress = pct
        binding.txtScanStatus.text = if (p.active) {
            // Speed plus remaining time (ETA); units follow formatSize instead of a fixed MB/s.
            TransferStatusFormat.progressLine(
                p.statusText, p.transferredBytes, p.totalBytes, p.speedBytesPerSec
            )
        } else {
            p.statusText
        }
    }

    private fun showManualIpDialog() {
        val prefs = getSharedPreferences(TransferForegroundService.PREFS_NAME, MODE_PRIVATE)
        val input = EditText(this).apply {
            hint = getString(R.string.dialog_manual_ip_hint)
            setText(prefs.getString(KEY_LAST_PEER_IP, ""))
            setSingleLine()
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_manual_ip_title)
            .setMessage(getString(R.string.dialog_manual_ip_message))
            .setView(input)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.dialog_manual_ip_connect) { _, _ ->
                val raw = input.text.toString().trim()
                val parsed = NetworkUtils.parseHostPort(raw, UdpDiscoveryEngine.DEFAULT_TRANSFER_PORT)
                if (parsed == null) {
                    Toast.makeText(this, R.string.dialog_manual_ip_invalid, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                prefs.edit().putString(KEY_LAST_PEER_IP, raw).apply()
                val peer = PeerDevice(
                    deviceId = "manual-${parsed.host}",
                    displayName = getString(R.string.peer_manual_display_name, parsed.host),
                    model = parsed.host,
                    ipAddress = parsed.host,
                    transferPort = parsed.port,
                    lastSeenMs = System.currentTimeMillis()
                )
                proceedToSendOrPick(peer)
            }
            .show()
    }

    // ---- QR pairing (내 QR 보기 · QR 스캔 연결) ----

    /**
     * My own pairing QR: a centered Ocean modal with a large black-on-white QR (white quiet
     * zone included, so it scans in dark mode too), my device name, ip:port and a copy button.
     * Only offered while nearby sharing is on, since the QR points at the receiver on that port.
     */
    private fun showMyQrSheet() {
        if (!shareEnabled) {
            Toast.makeText(this, R.string.qr_share_off_hint, Toast.LENGTH_SHORT).show()
            return
        }
        refreshMyIpDisplay()
        val ip = myIpAddress
        if (ip.isNullOrBlank()) {
            Toast.makeText(this, R.string.qr_no_wifi_hint, Toast.LENGTH_SHORT).show()
            return
        }
        val port = UdpDiscoveryEngine.DEFAULT_TRANSFER_PORT
        val name = currentDeviceName()
        val address = formatHostPort(ip, port)
        val density = resources.displayMetrics.density
        val qrSizePx = (280f * density).toInt().coerceAtLeast(480)
        val bitmap = QrCodeBitmap.encode(QrPairingUri.encode(ip, port, name), qrSizePx)
        if (bitmap == null) {
            Toast.makeText(this, R.string.qr_generate_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val sheet = SheetMyQrBinding.inflate(layoutInflater)
        sheet.imgQr.setImageBitmap(bitmap)
        sheet.txtAddress.text = getString(R.string.qr_sheet_address_format, ip, port)
        sheet.txtName.text = name
        sheet.btnCopyAddress.setOnClickListener {
            copyToClipboard("WaveShare QR", address)
            Toast.makeText(this, getString(R.string.qr_address_copied, address), Toast.LENGTH_SHORT).show()
        }

        dismissMyQrDialog()
        val dialog = Dialog(this)
        myQrDialog = dialog
        sheet.btnCloseSheet.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener { if (myQrDialog === dialog) myQrDialog = null }
        dialog.setContentView(sheet.root)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setGravity(Gravity.CENTER)
        val baseBottomPadding = sheet.root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(sheet.root) { view, insets ->
            val barsBottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            view.updatePadding(bottom = baseBottomPadding + barsBottom)
            insets
        }
        dialog.setOnShowListener {
            val lp = dialog.window?.attributes
            if (lp != null) {
                val maxWidth = (420f * density).toInt()
                lp.width = minOf(resources.displayMetrics.widthPixels - (32f * density).toInt(), maxWidth)
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                dialog.window?.attributes = lp
            }
            sheet.root.requestApplyInsets()
        }
        dialog.show()
    }

    /** Asks for CAMERA only now, when the user chose to scan a QR code. */
    private fun requestQrScan() {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            launchQrScanner()
        } else {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun launchQrScanner() {
        runCatching { qrScannerLauncher.launch(QrScannerActivity.intent(this)) }.onFailure {
            Toast.makeText(this, R.string.qr_scanner_unavailable, Toast.LENGTH_SHORT).show()
            showManualIpDialog()
        }
    }

    /** Permission denied: point to the address flow (and to app settings when Android stops asking). */
    private fun showQrCameraDeniedDialog() {
        val canAskAgain = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.qr_camera_permission_title)
            .setMessage(R.string.qr_camera_permission_message)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.qr_manual_connect) { _, _ -> showManualIpDialog() }
        if (!canAskAgain) {
            builder.setNeutralButton(R.string.qr_open_app_settings) { _, _ ->
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
                runCatching { startActivity(intent) }
            }
        }
        builder.show()
    }

    private fun handleQrScanResult(raw: String) {
        when (val parsed = QrPairingUri.parse(raw, UdpDiscoveryEngine.DEFAULT_TRANSFER_PORT)) {
            is QrPairResult.Valid -> connectToPairingTarget(parsed.target)
            is QrPairResult.Invalid -> Toast.makeText(
                this,
                QrMessages.errorRes(parsed.reason),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /**
     * Hands the scanned endpoint to the same direct-connection flow a typed address uses. The
     * QR's device name is a label only: the keys, the 6-digit SAS check and the receiver's
     * accept/reject still come from the normal ECDH P-256 + HKDF + AES-256-GCM handshake.
     */
    private fun connectToPairingTarget(target: PairingTarget) {
        val label = target.deviceName?.takeIf { it.isNotBlank() }
            ?: getString(R.string.peer_manual_display_name, target.host)
        val endpoint = formatHostPort(target.host, target.port)
        val peer = PeerDevice(
            deviceId = "qr-${target.host}",
            displayName = label,
            model = target.host,
            ipAddress = target.host,
            transferPort = target.port,
            lastSeenMs = System.currentTimeMillis()
        )
        getSharedPreferences(TransferForegroundService.PREFS_NAME, MODE_PRIVATE).edit()
            .putString(KEY_LAST_PEER_IP, endpoint).apply()
        binding.txtScanStatus.text = getString(R.string.qr_connect_status, label, endpoint)
        proceedToSendOrPick(peer)
    }

    private fun formatHostPort(host: String, port: Int): String =
        if (host.contains(':')) "[$host]:$port" else "$host:$port"

    private fun proceedToSendOrPick(peer: PeerDevice) {
        if (pendingShareUris.isNotEmpty()) {
            val queued = pendingShareUris
            pendingShareUris = emptyList()
            sendUrisToPeer(peer, queued)
        } else {
            targetPeerForSend = peer
            sendFilePicker.launch(arrayOf("*/*"))
        }
    }

    private fun showPeerPickerDialog(peers: List<PeerDevice>) {
        val labels = peers.map { "${it.displayName} (${it.ipAddress})" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_pick_peer_title)
            .setItems(labels) { _, idx -> proceedToSendOrPick(peers[idx]) }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showIncomingPairDialog(prompt: PendingPairPrompt): Dialog {
        val req = prompt.request
        val mb = req.totalBytes / (1024.0 * 1024.0)
        val dangerNote = if (req.files.any { it.isDangerous }) {
            getString(R.string.dialog_pair_danger_note)
        } else ""
        val fileSummary = req.files.take(5).joinToString("\n") { "• ${it.name}" } +
            if (req.files.size > 5) getString(R.string.dialog_pair_more_files, req.files.size - 5) else ""
        val message = getString(
            R.string.dialog_pair_message,
            req.senderName,
            req.sasCode,
            req.files.size,
            String.format(Locale.US, "%.2f", mb),
            fileSummary,
            dangerNote
        )

        return MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_pair_title)
            .setMessage(message)
            .setCancelable(false)
            .setNegativeButton(R.string.dialog_pair_reject) { _, _ -> prompt.decision.complete(false) }
            .setPositiveButton(R.string.dialog_pair_accept) { _, _ -> prompt.decision.complete(true) }
            .show()
    }

    /**
     * Sender-side SAS gate (called on the sending IO thread, before PAIR_REQ): the user
     * compares the code with the one on the receiver's screen and confirms the receiver's
     * name, mirroring the receiver's accept dialog. No answer within the timeout cancels.
     */
    private fun confirmSendSas(peer: PeerDevice, receiverName: String, sas: String, fileCount: Int, totalBytes: Long): Boolean {
        val pending = PendingSendConfirm(
            receiverName = receiverName,
            ipAddress = peer.ipAddress,
            sas = sas,
            fileCount = fileCount,
            totalBytes = totalBytes,
            decision = CompletableDeferred()
        )
        pendingSendConfirm = pending
        // Show on whichever instance is current; onResume re-shows after rotation.
        mainHandler.post { currentInstance?.get()?.showPendingSendConfirm() }
        try {
            return runBlocking {
                withTimeoutOrNull(SEND_SAS_CONFIRM_TIMEOUT_MS) { pending.decision.await() } ?: false
            }
        } finally {
            if (pendingSendConfirm === pending) pendingSendConfirm = null
            mainHandler.post { currentInstance?.get()?.dismissSendConfirmDialog() }
        }
    }

    /** Shows the waiting sender SAS confirmation, if any, on this instance. */
    private fun showPendingSendConfirm() {
        val pending = pendingSendConfirm ?: return
        if (pending.decision.isCompleted) {
            if (pendingSendConfirm === pending) pendingSendConfirm = null
            return
        }
        if (isFinishing || isDestroyed || sendConfirmDialog?.isShowing == true) return
        val mb = pending.totalBytes / (1024.0 * 1024.0)
        fun decide(value: Boolean) {
            if (pendingSendConfirm === pending) pendingSendConfirm = null
            pending.decision.complete(value)
        }
        sendConfirmDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_send_sas_title)
            .setMessage(
                getString(
                    R.string.dialog_send_sas_message,
                    pending.receiverName,
                    pending.ipAddress,
                    pending.sas,
                    pending.fileCount,
                    String.format(Locale.US, "%.2f", mb)
                )
            )
            .setCancelable(false)
            .setNegativeButton(R.string.action_cancel) { _, _ -> decide(false) }
            .setPositiveButton(R.string.dialog_send_sas_confirm) { _, _ -> decide(true) }
            .show()
    }

    private fun dismissSendConfirmDialog() {
        sendConfirmDialog?.dismiss()
        sendConfirmDialog = null
    }

    private fun sendUrisToPeer(peer: PeerDevice, uris: List<Uri>) {
        binding.txtScanStatus.text = "파일 무결성(SHA-256) 계산 중…"
        // Process scope: rotating mid-send must not cancel the transfer (or its
        // SAS confirmation) with the activity.
        sendScope.launch(Dispatchers.IO) {
            val stagedFiles = mutableListOf<File>()
            var labelName = if (uris.size == 1) "공유 파일 1개" else "공유 파일 ${uris.size}개"
            var totalBytes = 0L
            var recorded = false
            // Last status line sendFiles published; on ok=false it says why (rejected, verify…).
            var finalStatus: String? = null
            try {
                val items = uris.map { uri ->
                    val (name, reportedSize) = queryDisplayNameAndSize(uri)
                    // Some providers omit OpenableColumns.SIZE; stage once to learn the real length.
                    val staged: File? = if (reportedSize > 0L) null else {
                        val tmp = File(cacheDir, "staged_${System.nanoTime()}.bin")
                        contentResolver.openInputStream(uri)?.use { input ->
                            tmp.outputStream().use { input.copyTo(it) }
                        } ?: error("파일을 열 수 없습니다: $name")
                        stagedFiles.add(tmp)
                        tmp
                    }
                    val size = staged?.length() ?: reportedSize
                    val sha = openStream(uri, staged)?.use {
                        TransferProtocol.computeSha256(it)
                    } ?: error("파일을 열 수 없습니다: $name")
                    val meta = FileItemMeta(
                        name = name,
                        size = size,
                        sha256 = sha,
                        mimeType = contentResolver.getType(uri) ?: "application/octet-stream"
                    )
                    meta to { openStream(uri, staged) ?: error("파일 스트림 오류") }
                }

                totalBytes = items.sumOf { it.first.size }
                labelName = if (items.size == 1) items[0].first.name else "${items[0].first.name} 외 ${items.size - 1}개"

                val ok = TransferProtocol.sendFiles(
                    host = peer.ipAddress,
                    port = peer.transferPort,
                    senderName = currentDeviceName(),
                    files = items,
                    chunkBytes = DeviceTier.recommendedChunkBytes(this@MainActivity),
                    onSasReady = { sas ->
                        launch(Dispatchers.Main) {
                            binding.txtScanStatus.text = "확인 숫자 비교 중 · 확인 코드: $sas"
                        }
                    },
                    onConfirmSas = { receiverName, sas ->
                        confirmSendSas(
                            peer = peer,
                            receiverName = receiverName,
                            sas = sas,
                            fileCount = items.size,
                            totalBytes = items.sumOf { it.first.size }
                        )
                    },
                    onProgress = { p ->
                        if (!p.active) finalStatus = p.statusText
                        launch(Dispatchers.Main) { updateTransferProgressUi(p) }
                    }
                )
                historyStore.add(
                    TransferRecord(
                        direction = "SEND",
                        fileName = labelName,
                        bytes = totalBytes,
                        peerName = peer.displayName,
                        timestampMs = System.currentTimeMillis(),
                        success = ok,
                        detail = if (ok) null else finalStatus
                    )
                )
                recorded = true
                withContext(Dispatchers.Main) {
                    renderHistory()
                    Toast.makeText(
                        applicationContext,
                        if (ok) "전송 완료!" else "전송이 중단되었거나 거절되었습니다.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (e: Exception) {
                // A send that threw (connection dropped, file unreadable, stream error) used to
                // publish no terminal event at all: progressTransfer stayed on screen and
                // transferActive stayed true forever, so sharing could not even be turned off.
                // Log it, keep a failure record, and emit the inactive event the UI waits for.
                Log.w(TAG, "Send to ${peer.displayName} (${peer.ipAddress}) failed", e)
                val message = "전송 오류: ${e.message ?: "알 수 없는 오류"}"
                if (!recorded) {
                    runCatching {
                        historyStore.add(
                            TransferRecord(
                                direction = "SEND",
                                fileName = labelName,
                                bytes = totalBytes,
                                peerName = peer.displayName,
                                timestampMs = System.currentTimeMillis(),
                                success = false,
                                detail = e.message ?: "알 수 없는 오류"
                            )
                        )
                    }
                }
                withContext(NonCancellable + Dispatchers.Main) {
                    renderHistory()
                    TransferForegroundService.publishSendEnded(message)
                    binding.txtScanStatus.text = message
                }
            } finally {
                stagedFiles.forEach { runCatching { it.delete() } }
            }
        }
    }

    private fun openStream(uri: Uri, staged: File?): InputStream? =
        if (staged != null) staged.inputStream() else contentResolver.openInputStream(uri)

    private fun queryDisplayNameAndSize(uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment ?: "file"
        var size = 0L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (nIdx >= 0 && !c.isNull(nIdx)) name = c.getString(nIdx)
                if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx)
            }
        }
        return name to size
    }

    private fun requestNotifPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // A fresh share arriving while the app runs is a new intent, not the consumed launch one.
        shareIntentHandled = false
        handleShareIntentOnce(intent)
    }

    override fun onStart() {
        super.onStart()
        getSharedPreferences(AppPreferences.PREFS_NAME, MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(prefsListener)
        // Settings may have turned background receiving on/off while we were in the back stack.
        syncSharingStateFromPrefs()
        if (shareEnabled) {
            scanning = discovery.start(lifecycleScope)
            scanFailed = !scanning
            updateScanStatus()
        }
    }

    override fun onResume() {
        super.onResume()
        currentInstance = WeakReference(this)
        // A sender SAS confirmation may be waiting across a rotation: show it again
        // on this instance instead of leaving the send to time out unseen.
        showPendingSendConfirm()
        refreshMyIpDisplay()
        renderStorage()
        renderAllFilesBanner()
        refreshCategoryCounts()
        refreshRecentFiles()
        renderHistory()
        refreshSavePathLabel()
        refreshIdentity()
    }

    /** Mirrors the sharing pref Settings may have changed; the switch listener applies it. */
    private fun syncSharingStateFromPrefs() {
        val enabled = AppPreferences.isSharingEnabled(this)
        if (binding.switchShare.isChecked != enabled) {
            binding.switchShare.isChecked = enabled
        }
    }

    /** "primary:Download/WaveShare" → "Download/WaveShare" for the home label. */
    private fun folderLabel(uri: Uri): String {
        val segment = uri.lastPathSegment ?: uri.toString()
        return segment.substringAfter(':', segment)
    }

    /** Reloads the save-folder label after the folder may have changed in Settings. */
    private fun refreshSavePathLabel() {
        val saved = getSharedPreferences(AppPreferences.PREFS_NAME, MODE_PRIVATE)
            .getString(TransferForegroundService.KEY_FOLDER_URI, null)
        if (saved == null) {
            selectedFolderUri = null
            binding.txtSavePath.text = getString(R.string.main_save_path_default)
            return
        }
        val uri = runCatching { Uri.parse(saved) }.getOrNull() ?: return
        selectedFolderUri = uri
        binding.txtSavePath.text = getString(R.string.main_save_path_format, folderLabel(uri))
    }

    /** Shows the name nearby devices see and, while sharing is on, announces a change right away. */
    private fun refreshIdentity() {
        binding.txtMyName.text = getString(R.string.main_my_name_format, currentDeviceName())
        if (shareEnabled) {
            discovery.requestAnnounce()
            TransferForegroundService.refreshNotification(this)
        }
    }

    /** What other devices see: the name set in Settings, else the device model. */
    private fun currentDeviceName(): String = AppPreferences.effectiveDisplayName(this)

    private fun renderHistory() {
        val records = historyStore.load()
        if (records.isEmpty()) {
            binding.txtHistory.text = getString(R.string.history_empty)
            return
        }
        val fmt = SimpleDateFormat("MM/dd HH:mm", Locale.getDefault())
        binding.txtHistory.text = records.take(HISTORY_ROWS).joinToString("\n") { r ->
            TransferHistoryFormat.line(r, fmt.format(Date(r.timestampMs)))
        }
    }

    private fun queueClipboardText() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val text = cm?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isBlank()) {
            Toast.makeText(this, "클립보드에 보낼 텍스트가 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val tmp = File(cacheDir, "clipboard_$stamp.txt")
        tmp.writeText(text, Charsets.UTF_8)
        pendingShareUris = listOf(Uri.fromFile(tmp))
        binding.txtScanStatus.text = "클립보드 텍스트 준비됨 (${text.length}자) · 보낼 기기를 선택하세요"
        if (latestPeers.isNotEmpty()) {
            showPeerPickerDialog(latestPeers)
        } else {
            showManualIpDialog()
        }
    }

    private fun showExitConfirmDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_exit_title)
            .setMessage(R.string.dialog_exit_message)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.dialog_exit_confirm) { _, _ ->
                discovery.stop()
                TransferForegroundService.stop(this)
                finishAffinity()
            }
            .show()
    }

    /** Korean release notes when the device language is Korean (the app's own copy is Korean). */
    private fun wantsKorean(): Boolean = Locale.getDefault().language == "ko"

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (pendingShareUris.isNotEmpty()) {
            outState.putParcelableArrayList(STATE_PENDING_URIS, ArrayList(pendingShareUris))
        }
        outState.putBoolean(STATE_SHARE_HANDLED, shareIntentHandled)
    }

    private fun refreshMyIpDisplay() {
        val myIp = NetworkUtils.localIpv4Address()
        myIpAddress = myIp
        binding.txtMyIp.text = if (myIp != null) {
            getString(R.string.my_ip_format, myIp)
        } else {
            getString(R.string.my_ip_unavailable)
        }
    }

    override fun onStop() {
        super.onStop()
        // The dialog belongs to this instance; the pending confirmation itself
        // survives and is re-shown by the next instance's onResume.
        dismissSendConfirmDialog()
        dismissMyQrDialog()
        if (currentInstance?.get() === this) currentInstance = null
        getSharedPreferences(AppPreferences.PREFS_NAME, MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(prefsListener)
        discovery.stop()
        scanning = false
        dotAnimator?.cancel()
        dotAnimator = null
        binding.viewScanDot.alpha = 1f
    }

    override fun onDestroy() {
        // A rotation while "내 QR 보기" is up would otherwise leak the dialog's window.
        dismissMyQrDialog()
        super.onDestroy()
    }

    private fun dismissMyQrDialog() {
        myQrDialog?.dismiss()
        myQrDialog = null
    }

    /**
     * Handles the launch/new share intent once. Rotation re-delivers the same intent to the
     * recreated activity (the queue itself is restored from the saved state), so without the
     * [shareIntentHandled] flag every rotation re-queued the same files, flipped nearby sharing
     * on and repeated its toast. Once consumed, the intent is replaced with an empty one too.
     */
    private fun handleShareIntentOnce(intent: Intent?) {
        if (shareIntentHandled) return
        if (handleShareIntent(intent)) {
            shareIntentHandled = true
            setIntent(Intent())
        }
    }

    /** Returns true when [intent] was a share of something (SEND / SEND_MULTIPLE). */
    private fun handleShareIntent(intent: Intent?): Boolean {
        val action = intent?.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return false
        // Arriving from Android's share sheet means the user wants to send right away:
        // flip nearby share on so the panel is expanded and discovery is running.
        if (!shareEnabled) {
            binding.switchShare.isChecked = true
        }
        when (action) {
            Intent.ACTION_SEND -> {
                val stream = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                when {
                    stream != null -> {
                        runCatching {
                            contentResolver.takePersistableUriPermission(stream, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        pendingShareUris = listOf(stream)
                        binding.txtScanStatus.text = "공유 파일 1개 대기 중 · 기기 선택 또는 IP 입력"
                        Toast.makeText(this, "공유 파일 1개 준비됨 — 보낼 기기를 선택하세요", Toast.LENGTH_SHORT).show()
                    }
                    !text.isNullOrBlank() -> {
                        val tmp = File(cacheDir, "shared_text_${System.currentTimeMillis()}.txt")
                        tmp.writeText(text, Charsets.UTF_8)
                        pendingShareUris = listOf(Uri.fromFile(tmp))
                        binding.txtScanStatus.text = "공유 텍스트 대기 중 (${text.length}자) · 기기 선택 또는 IP 입력"
                        Toast.makeText(this, "공유 텍스트가 파일로 큐에 추가됐습니다", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val streams = IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                if (!streams.isNullOrEmpty()) {
                    streams.forEach { uri ->
                        runCatching {
                            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                    }
                    pendingShareUris = streams
                    binding.txtScanStatus.text = "공유 파일 ${streams.size}개 대기 중 · 기기 선택 또는 IP 입력"
                    Toast.makeText(this, "다중 파일 ${streams.size}개 준비됨 — 보낼 기기를 선택하세요", Toast.LENGTH_SHORT).show()
                }
            }
        }
        return true
    }

    companion object {
        private const val KEY_LAST_PEER_IP = "last_peer_ip"
        private const val STATE_PENDING_URIS = "state_pending_uris"
        private const val STATE_SHARE_HANDLED = "state_share_handled"
        private const val TAG = "WaveShareMain"

        /** How many recent transfers the home card lists (was 8). */
        private const val HISTORY_ROWS = 20

        /** Sender SAS confirm wait; the receiver allows the same window for PAIR_REQ. */
        private const val SEND_SAS_CONFIRM_TIMEOUT_MS = 60_000L

        /** A sender SAS confirmation waiting for the user, across activity instances. */
        private class PendingSendConfirm(
            val receiverName: String,
            val ipAddress: String,
            val sas: String,
            val fileCount: Int,
            val totalBytes: Long,
            val decision: CompletableDeferred<Boolean>
        )

        @Volatile
        private var pendingSendConfirm: PendingSendConfirm? = null

        @Volatile
        private var currentInstance: WeakReference<MainActivity>? = null

        private val mainHandler = Handler(Looper.getMainLooper())

        /** Sends outlive the activity instance that started them (rotation). */
        private val sendScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
