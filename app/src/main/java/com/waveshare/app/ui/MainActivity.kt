package com.waveshare.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.waveshare.app.R
import com.waveshare.app.databinding.ItemPeerBinding
import com.waveshare.app.databinding.ActivityMainBinding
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
import com.waveshare.app.util.NetworkUtils
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var discovery: UdpDiscoveryEngine
    private lateinit var storage: StorageAdapter
    private lateinit var historyStore: TransferHistoryStore
    private var selectedFolderUri: Uri? = null
    private var targetPeerForSend: PeerDevice? = null
    private var latestPeers: List<PeerDevice> = emptyList()
    private var pendingShareUris: List<Uri> = emptyList()
    private var scanning = true
    private var shownPromptId: Long = -1L
    private var myIpAddress: String? = null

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
            binding.txtSavePath.text = "저장 위치: ${uri.lastPathSegment ?: uri}" +
                if (persisted) "" else " (권한 유지 실패)"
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
        // Dynamic color on Android 12+; safely no-ops on older devices (minSdk 22).
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        storage = StorageAdapter(this)
        historyStore = TransferHistoryStore(this)
        discovery = UdpDiscoveryEngine(
            context = this,
            deviceNameProvider = { currentDeviceName() }
        )

        val tierLabel = if (DeviceTier.isLowRamTier(this)) "경량 모드 (Low-RAM)" else "표준 모드"
        val chunkKb = DeviceTier.recommendedChunkBytes(this) / 1024
        binding.txtDeviceBadge.text =
            "API ${Build.VERSION.SDK_INT} · $tierLabel · 청크 ${chunkKb}KB"
        refreshMyIpDisplay()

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

        requestNotifPermissionIfNeeded()
        val bgEnabled = getSharedPreferences(TransferForegroundService.PREFS_NAME, MODE_PRIVATE)
            .getBoolean(TransferForegroundService.KEY_BACKGROUND_ENABLED, true)
        if (bgEnabled) {
            TransferForegroundService.start(this)
        }
        renderHistory()

        getSharedPreferences(TransferForegroundService.PREFS_NAME, MODE_PRIVATE)
            .getString(TransferForegroundService.KEY_FOLDER_URI, null)
            ?.let { saved ->
                selectedFolderUri = Uri.parse(saved)
                binding.txtSavePath.text = "저장 위치: ${selectedFolderUri?.lastPathSegment ?: saved}"
            }

        binding.btnPickFolder.setOnClickListener {
            try {
                folderPicker.launch(selectedFolderUri)
            } catch (_: Exception) {
                Toast.makeText(this, "이 기기에서는 기본 Download/WaveShare 폴더로 저장됩니다.", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnToggleScan.setOnClickListener {
            if (latestPeers.isNotEmpty()) {
                showPeerPickerDialog(latestPeers)
            } else if (scanning) {
                discovery.stop(); scanning = false
                binding.txtScanStatus.text = "탐색 중지됨"
            } else {
                scanning = discovery.start(lifecycleScope)
                binding.txtScanStatus.text = if (scanning) {
                    "주변 기기 탐색 중 (UDP :${UdpDiscoveryEngine.DEFAULT_DISCOVERY_PORT})"
                } else {
                    "탐색 시작 실패 (포트 사용 중) · IP 직접 연결을 이용해 주세요"
                }
            }
        }

        binding.btnManualConnect.setOnClickListener { showManualIpDialog() }
        binding.btnSendClipboard.setOnClickListener { queueClipboardText() }
        binding.btnClearHistory.setOnClickListener {
            historyStore.clear()
            renderHistory()
            Toast.makeText(this, R.string.history_cleared, Toast.LENGTH_SHORT).show()
        }
        binding.btnHelp.setOnClickListener { showHelpDialog(firstRun = false) }
        binding.btnFiles.setOnClickListener { startActivity(Intent(this, FilesActivity::class.java)) }
        binding.txtMyIp.setOnClickListener { copyMyIp() }
        binding.btnSettings.setOnClickListener { showSettingsDialog() }
        binding.btnExit.setOnClickListener { showExitConfirmDialog() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    discovery.peers.collect { peers ->
                        latestPeers = peers
                        renderPeerList(peers)
                        binding.btnToggleScan.text = when {
                            peers.isNotEmpty() -> getString(R.string.scan_pick_peer, peers.size)
                            scanning -> getString(R.string.scan_stop)
                            else -> getString(R.string.scan_restart)
                        }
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
        val prefs = getSharedPreferences(TransferForegroundService.PREFS_NAME, MODE_PRIVATE)
        if (savedInstanceState == null && pendingShareUris.isEmpty() &&
            !prefs.getBoolean(KEY_HELP_DISMISSED, false)
        ) {
            showHelpDialog(firstRun = true)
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
        binding.txtPeers.visibility = if (peers.isEmpty()) View.VISIBLE else View.GONE
        if (peers.isEmpty()) {
            binding.txtPeers.text =
                getString(R.string.peers_empty_title) + "\n" + getString(R.string.peers_empty_hint)
            return
        }
        peers.forEach { peer ->
            val row = ItemPeerBinding.inflate(layoutInflater, binding.peerList, false)
            row.txtPeerName.text = peer.displayName
            row.txtPeerMeta.text = listOf(peer.model, peer.ipAddress)
                .filter { it.isNotBlank() }.distinct().joinToString(" · ")
            row.root.contentDescription = getString(R.string.peer_send_cd, peer.displayName)
            row.root.setOnClickListener { proceedToSendOrPick(peer) }
            binding.peerList.addView(row.root)
        }
    }

    private fun updateTransferProgressUi(p: com.waveshare.app.transfer.TransferProgress) {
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
            .setMessage(getString(R.string.dialog_manual_ip_message, UdpDiscoveryEngine.DEFAULT_TRANSFER_PORT))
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
        if (scanning && !discovery.start(lifecycleScope)) {
            scanning = false
            binding.txtScanStatus.text = "탐색 시작 실패 (포트 사용 중) · IP 직접 연결을 이용해 주세요"
        }
    }

    override fun onResume() {
        super.onResume()
        refreshMyIpDisplay()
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
        val bgSwitch = Switch(this).apply {
            text = getString(R.string.dialog_settings_background)
            isChecked = prefs.getBoolean(TransferForegroundService.KEY_BACKGROUND_ENABLED, true)
            setPadding(0, 28, 0, 12)
        }
        container.addView(aliasInput)
        container.addView(bgSwitch)

        val versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrDefault("0.4.0-m4")

        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dialog_settings_title, versionName))
            .setView(container)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val alias = aliasInput.text.toString().trim()
                val bgOn = bgSwitch.isChecked
                prefs.edit()
                    .putString(TransferForegroundService.KEY_DEVICE_ALIAS, alias)
                    .putBoolean(TransferForegroundService.KEY_BACKGROUND_ENABLED, bgOn)
                    .apply()
                if (bgOn) {
                    TransferForegroundService.start(this)
                } else {
                    TransferForegroundService.stop(this)
                }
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
            getString(R.string.my_ip_format, myIp, UdpDiscoveryEngine.DEFAULT_TRANSFER_PORT)
        } else {
            getString(R.string.my_ip_unavailable)
        }
    }

    override fun onStop() {
        super.onStop()
        discovery.stop()
    }

    private fun handleShareIntent(intent: Intent?) {
        when (intent?.action) {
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
        private const val STATE_PENDING_URIS = "state_pending_uris"
    }
}
