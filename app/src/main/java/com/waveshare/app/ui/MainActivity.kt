package com.waveshare.app.ui

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.waveshare.app.R
import com.waveshare.app.databinding.ActivityMainBinding
import com.waveshare.app.databinding.ItemPeerBinding
import com.waveshare.app.discovery.PeerDevice
import com.waveshare.app.discovery.UdpDiscoveryEngine
import com.waveshare.app.service.PendingPairPrompt
import com.waveshare.app.service.TransferForegroundService
import com.waveshare.app.storage.StorageAdapter
import com.waveshare.app.storage.TransferHistoryStore
import com.waveshare.app.storage.TransferRecord
import com.waveshare.app.transfer.FileItemMeta
import com.waveshare.app.transfer.TransferProtocol
import com.waveshare.app.util.DeviceTier
import com.waveshare.app.util.FileNames
import com.waveshare.app.util.NetworkUtils
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    private var scanning = false
    private var scanFailed = false
    private var shareEnabled = false
    private var transferActive = false
    private var shownPromptId: Long = -1L
    private var myIpAddress: String? = null
    private var dotAnimator: ObjectAnimator? = null
    private var lastPeerSignature: List<String> = emptyList()

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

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
            val label = uri.lastPathSegment ?: uri.toString()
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
        }

        renderHistory()

        getSharedPreferences(TransferForegroundService.PREFS_NAME, MODE_PRIVATE)
            .getString(TransferForegroundService.KEY_FOLDER_URI, null)
            ?.let { saved ->
                selectedFolderUri = Uri.parse(saved)
                val label = selectedFolderUri?.lastPathSegment ?: saved
                binding.txtSavePath.text = getString(R.string.main_save_path_format, label)
            }

        binding.btnPickFolder.setOnClickListener {
            try {
                folderPicker.launch(selectedFolderUri)
            } catch (_: Exception) {
                Toast.makeText(this, R.string.save_path_default, Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnToggleScan.setOnClickListener { toggleScanning() }
        binding.btnManualConnect.setOnClickListener { showManualIpDialog() }
        binding.btnSendClipboard.setOnClickListener { queueClipboardText() }
        binding.btnClearHistory.setOnClickListener {
            historyStore.clear()
            renderHistory()
            Toast.makeText(this, R.string.history_cleared, Toast.LENGTH_SHORT).show()
        }
        binding.btnHelp.setOnClickListener { showHelpDialog(firstRun = false) }
        binding.btnSettings.setOnClickListener { showSettingsDialog() }
        binding.btnExit.setOnClickListener { showExitConfirmDialog() }
        binding.txtMyIp.setOnClickListener { copyMyIp() }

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
        val prefs = getSharedPreferences(TransferForegroundService.PREFS_NAME, MODE_PRIVATE)
        shareEnabled = prefs.getBoolean(KEY_SHARE_ENABLED, false)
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
                            shownPromptId = prompt.id
                            showIncomingPairDialog(prompt)
                        } else if (prompt == null) {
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

        handleShareIntent(intent)
        if (savedInstanceState == null && pendingShareUris.isEmpty() &&
            !prefs.getBoolean(KEY_HELP_DISMISSED, false)
        ) {
            showHelpDialog(firstRun = true)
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
            binding.barStorageMain.progress = pct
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
        out["image"] = if (hasReadPermission("image")) {
            runCatching { countMedia(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, null, null) }.getOrNull()
        } else null
        out["video"] = if (hasReadPermission("video")) {
            runCatching { countMedia(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, null, null) }.getOrNull()
        } else null
        out["audio"] = if (hasReadPermission("audio")) {
            runCatching { countMedia(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, null, null) }.getOrNull()
        } else null

        val filesAllowed = hasReadPermission("document")
        out["document"] = if (!filesAllowed) null else runCatching { countDocuments() }.getOrNull()
        out["download"] = if (!filesAllowed) null else runCatching { countDownloads() }.getOrNull()
        out["recent"] = if (!filesAllowed) null else runCatching { countRecent() }.getOrNull()
        return out
    }

    private fun countMedia(uri: Uri, selection: String?, args: Array<String>?): Int {
        contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), selection, args, null)
            ?.use { cursor -> return cursor.count }
        return 0
    }

    private fun countDocuments(): Int? {
        val collection = MediaStore.Files.getContentUri("external")
        if (Build.VERSION.SDK_INT >= 30) {
            val n = countMedia(
                collection,
                "${MediaStore.Files.FileColumns.MEDIA_TYPE} = ?",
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
                val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                if (FileNames.categoryOf(name, mime) == "document") count++
            }
        }
        return count
    }

    private fun countDownloads(): Int? {
        if (Build.VERSION.SDK_INT >= 29) {
            val n = countMedia(MediaStore.Downloads.EXTERNAL_CONTENT_URI, null, null)
            return if (Build.VERSION.SDK_INT >= 33 && n == 0) null else n
        }
        return countMedia(
            MediaStore.Files.getContentUri("external"),
            "${MediaStore.MediaColumns.DATA} LIKE ?",
            arrayOf("%/Download/%")
        )
    }

    private fun countRecent(): Int? {
        val cutoffSec = (System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000) / 1000L
        val n = countMedia(
            MediaStore.Files.getContentUri("external"),
            "${MediaStore.MediaColumns.DATE_MODIFIED} >= ?",
            arrayOf(cutoffSec.toString())
        )
        return if (Build.VERSION.SDK_INT >= 33 && n == 0) null else n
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
        if (persist) {
            getSharedPreferences(TransferForegroundService.PREFS_NAME, MODE_PRIVATE)
                .edit().putBoolean(KEY_SHARE_ENABLED, enabled).apply()
        }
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

    /** First-run 3-step guide; reopenable anytime from the help button. */
    private fun showHelpDialog(firstRun: Boolean) {
        val prefs = getSharedPreferences(TransferForegroundService.PREFS_NAME, MODE_PRIVATE)
        val padding = (24 * resources.displayMetrics.density).toInt()
        val dontShow = CheckBox(this).apply {
            text = getString(R.string.help_dont_show_again)
            visibility = if (firstRun) View.VISIBLE else View.GONE
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
            addView(TextView(this@MainActivity).apply { text = getString(R.string.help_body) })
            addView(dontShow)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.help_title)
            .setView(content)
            .setPositiveButton(if (firstRun) R.string.help_start else R.string.help_close) { _, _ ->
                if (firstRun && dontShow.isChecked) {
                    prefs.edit().putBoolean(KEY_HELP_DISMISSED, true).apply()
                }
            }
            .show()
    }

    private fun copyMyIp() {
        val ip = myIpAddress ?: return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("WaveShare IP", ip))
        Toast.makeText(this, getString(R.string.ip_copied, ip), Toast.LENGTH_SHORT).show()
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
        val mbps = p.speedBytesPerSec / (1024f * 1024f)
        val pct = if (p.totalBytes > 0) {
            ((p.transferredBytes * 100L) / p.totalBytes).toInt().coerceIn(0, 100)
        } else 0
        binding.progressTransfer.visibility = if (p.active) View.VISIBLE else View.GONE
        binding.progressTransfer.progress = pct
        binding.txtScanStatus.text = if (p.active) {
            "${p.statusText} · $pct% (${String.format(Locale.US, "%.1f", mbps)} MB/s)"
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

    private fun showIncomingPairDialog(prompt: PendingPairPrompt) {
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

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_pair_title)
            .setMessage(message)
            .setCancelable(false)
            .setNegativeButton(R.string.dialog_pair_reject) { _, _ -> prompt.decision.complete(false) }
            .setPositiveButton(R.string.dialog_pair_accept) { _, _ -> prompt.decision.complete(true) }
            .show()
    }

    private fun sendUrisToPeer(peer: PeerDevice, uris: List<Uri>) {
        binding.txtScanStatus.text = "파일 무결성(SHA-256) 계산 중…"
        lifecycleScope.launch(Dispatchers.IO) {
            val stagedFiles = mutableListOf<File>()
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

                val ok = TransferProtocol.sendFiles(
                    host = peer.ipAddress,
                    port = peer.transferPort,
                    senderName = currentDeviceName(),
                    files = items,
                    chunkBytes = DeviceTier.recommendedChunkBytes(this@MainActivity),
                    onSasReady = { sas ->
                        launch(Dispatchers.Main) {
                            binding.txtScanStatus.text = "상대 수락 대기 · 확인 코드: $sas"
                        }
                    },
                    onProgress = { p ->
                        launch(Dispatchers.Main) { updateTransferProgressUi(p) }
                    }
                )
                val totalBytes = items.sumOf { it.first.size }
                val labelName = if (items.size == 1) items[0].first.name else "${items[0].first.name} 외 ${items.size - 1}개"
                historyStore.add(
                    TransferRecord(
                        direction = "SEND",
                        fileName = labelName,
                        bytes = totalBytes,
                        peerName = peer.displayName,
                        timestampMs = System.currentTimeMillis(),
                        success = ok
                    )
                )
                withContext(Dispatchers.Main) {
                    renderHistory()
                    Toast.makeText(
                        this@MainActivity,
                        if (ok) "전송 완료!" else "전송이 중단되었거나 거절되었습니다.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    binding.txtScanStatus.text = "전송 오류: ${e.message}"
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
        handleShareIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        if (shareEnabled) {
            scanning = discovery.start(lifecycleScope)
            scanFailed = !scanning
            updateScanStatus()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshMyIpDisplay()
        renderStorage()
        refreshCategoryCounts()
        renderHistory()
    }

    private fun currentDeviceName(): String {
        val custom = getSharedPreferences(TransferForegroundService.PREFS_NAME, MODE_PRIVATE)
            .getString(TransferForegroundService.KEY_DEVICE_ALIAS, null)?.trim()
        return if (!custom.isNullOrEmpty()) custom else "${Build.MANUFACTURER} ${Build.MODEL}".trim()
    }

    private fun renderHistory() {
        val records = historyStore.load()
        if (records.isEmpty()) {
            binding.txtHistory.text = getString(R.string.history_empty)
            return
        }
        val fmt = SimpleDateFormat("MM/dd HH:mm", Locale.getDefault())
        binding.txtHistory.text = records.take(8).joinToString("\n") { r ->
            val icon = if (r.direction == "SEND") "↑" else "↓"
            val status = if (r.success) "" else " (실패)"
            val sizeKb = r.bytes / 1024L
            val time = fmt.format(Date(r.timestampMs))
            "$icon ${r.fileName} · ${sizeKb}KB$status · $time"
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

    private fun showSettingsDialog() {
        val prefs = getSharedPreferences(TransferForegroundService.PREFS_NAME, MODE_PRIVATE)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val aliasInput = EditText(this).apply {
            hint = getString(R.string.dialog_settings_alias_hint)
            setText(prefs.getString(TransferForegroundService.KEY_DEVICE_ALIAS, ""))
            setSingleLine()
        }
        container.addView(aliasInput)

        val versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrDefault("0.8.0")

        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dialog_settings_title, versionName))
            .setView(container)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val alias = aliasInput.text.toString().trim()
                prefs.edit()
                    .putString(TransferForegroundService.KEY_DEVICE_ALIAS, alias)
                    .apply()
                Toast.makeText(this, R.string.toast_settings_saved, Toast.LENGTH_SHORT).show()
            }
            .show()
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (pendingShareUris.isNotEmpty()) {
            outState.putParcelableArrayList(STATE_PENDING_URIS, ArrayList(pendingShareUris))
        }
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
        discovery.stop()
        scanning = false
        dotAnimator?.cancel()
        dotAnimator = null
        binding.viewScanDot.alpha = 1f
    }

    private fun handleShareIntent(intent: Intent?) {
        val action = intent?.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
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
    }

    companion object {
        private const val KEY_LAST_PEER_IP = "last_peer_ip"
        private const val KEY_HELP_DISMISSED = "help_dismissed"
        private const val KEY_SHARE_ENABLED = "share_enabled"
        private const val STATE_PENDING_URIS = "state_pending_uris"
    }
}
