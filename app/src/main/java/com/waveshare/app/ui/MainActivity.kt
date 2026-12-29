package com.waveshare.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.waveshare.app.databinding.ActivityMainBinding
import com.waveshare.app.discovery.PeerDevice
import com.waveshare.app.discovery.UdpDiscoveryEngine
import com.waveshare.app.service.PendingPairPrompt
import com.waveshare.app.service.TransferForegroundService
import com.waveshare.app.storage.StorageAdapter
import com.waveshare.app.transfer.FileItemMeta
import com.waveshare.app.transfer.TransferProtocol
import com.waveshare.app.util.DeviceTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var discovery: UdpDiscoveryEngine
    private lateinit var storage: StorageAdapter
    private var selectedFolderUri: Uri? = null
    private var targetPeerForSend: PeerDevice? = null
    private var latestPeers: List<PeerDevice> = emptyList()
    private var scanning = true
    private var shownPromptId: Long = -1L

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
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        storage = StorageAdapter(this)
        discovery = UdpDiscoveryEngine(
            context = this,
            deviceNameProvider = { "${Build.MANUFACTURER} ${Build.MODEL}".trim() }
        )

        val tierLabel = if (DeviceTier.isLowRamTier(this)) "경량 모드 (Low-RAM)" else "표준 모드"
        val chunkKb = DeviceTier.recommendedChunkBytes(this) / 1024
        binding.txtDeviceBadge.text =
            "API ${Build.VERSION.SDK_INT} · $tierLabel · 청크 ${chunkKb}KB"

        requestNotifPermissionIfNeeded()
        TransferForegroundService.start(this)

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
                discovery.start(lifecycleScope); scanning = true
                binding.txtScanStatus.text = "주변 기기 탐색 중 (UDP :${UdpDiscoveryEngine.DEFAULT_DISCOVERY_PORT})"
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    discovery.peers.collect { peers ->
                        latestPeers = peers
                        if (peers.isEmpty()) {
                            binding.txtPeers.text = "발견된 주변 기기 없음\n(같은 Wi-Fi 연결 확인)"
                            binding.btnToggleScan.text = if (scanning) "탐색 중지" else "주변 기기 다시 찾기"
                        } else {
                            binding.txtPeers.text = peers.joinToString("\n") {
                                "• ${it.displayName} (${it.ipAddress}:${it.transferPort})"
                            }
                            binding.btnToggleScan.text = "기기 선택해서 파일 보내기 (${peers.size}대)"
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
                        if (p != null) {
                            val mbps = p.speedBytesPerSec / (1024f * 1024f)
                            binding.txtScanStatus.text = if (p.active) {
                                "${p.statusText} (${String.format("%.1f", mbps)} MB/s)"
                            } else p.statusText
                        }
                    }
                }
            }
        }

        handleShareIntent(intent)
    }

    private fun showPeerPickerDialog(peers: List<PeerDevice>) {
        val labels = peers.map { "${it.displayName} (${it.ipAddress})" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("보낼 기기 선택")
            .setItems(labels) { _, idx ->
                targetPeerForSend = peers[idx]
                sendFilePicker.launch(arrayOf("*/*"))
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun showIncomingPairDialog(prompt: PendingPairPrompt) {
        val req = prompt.request
        val mb = req.totalBytes / (1024.0 * 1024.0)
        val dangerNote = if (req.files.any { it.isDangerous }) {
            "\n\n⚠️ 주의: 실행 파일(.apk 등)이 포함되어 있습니다."
        } else ""
        val fileSummary = req.files.take(5).joinToString("\n") { "• ${it.name}" } +
            if (req.files.size > 5) "\n• 외 ${req.files.size - 5}개" else ""
        val message = "보낸 기기: ${req.senderName}\n" +
            "확인 코드(SAS): ${req.sasCode}\n" +
            "총 ${req.files.size}개 (${String.format("%.2f", mb)} MB)\n\n" +
            fileSummary + dangerNote

        MaterialAlertDialogBuilder(this)
            .setTitle("파일 수신 요청")
            .setMessage(message)
            .setCancelable(false)
            .setNegativeButton("거절") { _, _ -> prompt.decision.complete(false) }
            .setPositiveButton("수락 및 저장") { _, _ -> prompt.decision.complete(true) }
            .show()
    }

    private fun sendUrisToPeer(peer: PeerDevice, uris: List<Uri>) {
        binding.txtScanStatus.text = "파일 무결성(SHA-256) 계산 중…"
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val items = uris.map { uri ->
                    val (name, size) = queryDisplayNameAndSize(uri)
                    val sha = contentResolver.openInputStream(uri)?.use {
                        TransferProtocol.computeSha256(it)
                    } ?: error("파일을 열 수 없습니다: $name")
                    val meta = FileItemMeta(
                        name = name,
                        size = size,
                        sha256 = sha,
                        mimeType = contentResolver.getType(uri) ?: "application/octet-stream"
                    )
                    meta to { contentResolver.openInputStream(uri) ?: error("파일 스트림 오류") }
                }

                val ok = TransferProtocol.sendFiles(
                    host = peer.ipAddress,
                    port = peer.transferPort,
                    senderName = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                    files = items,
                    chunkBytes = DeviceTier.recommendedChunkBytes(this@MainActivity),
                    onSasReady = { sas ->
                        launch(Dispatchers.Main) {
                            binding.txtScanStatus.text = "상대 수락 대기 · 확인 코드: $sas"
                        }
                    },
                    onProgress = { p ->
                        launch(Dispatchers.Main) {
                            val mbps = p.speedBytesPerSec / (1024f * 1024f)
                            binding.txtScanStatus.text = if (p.active) {
                                "${p.statusText} (${String.format("%.1f", mbps)} MB/s)"
                            } else p.statusText
                        }
                    }
                )
                withContext(Dispatchers.Main) {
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
            }
        }
    }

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
        if (scanning) discovery.start(lifecycleScope)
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
                    stream != null -> Toast.makeText(this, "공유 파일 준비됨", Toast.LENGTH_SHORT).show()
                    !text.isNullOrBlank() ->
                        Toast.makeText(this, "공유 텍스트 준비됨 (${text.length}자)", Toast.LENGTH_SHORT).show()
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val streams = IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                Toast.makeText(this, "다중 파일 ${streams?.size ?: 0}개 공유 수신 대기", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
