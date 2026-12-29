package com.waveshare.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.waveshare.app.databinding.ActivityMainBinding
import com.waveshare.app.discovery.UdpDiscoveryEngine
import com.waveshare.app.storage.StorageAdapter
import com.waveshare.app.util.DeviceTier
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var discovery: UdpDiscoveryEngine
    private lateinit var storage: StorageAdapter
    private var selectedFolderUri: Uri? = null
    private var scanning = true

    private val folderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            val persisted = runCatching { storage.persistTreePermission(uri) }.isSuccess
            selectedFolderUri = uri
            if (persisted) {
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString(KEY_FOLDER_URI, uri.toString()).apply()
            }
            binding.txtSavePath.text = "저장 위치: ${uri.lastPathSegment ?: uri}" +
                if (persisted) "" else " (권한 유지 실패)"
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

        binding.btnPickFolder.setOnClickListener {
            try {
                folderPicker.launch(selectedFolderUri)
            } catch (_: Exception) {
                Toast.makeText(this, "이 기기에서는 기본 Download/WaveShare 폴더로 저장됩니다.", Toast.LENGTH_SHORT).show()
            }
        }

        getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_FOLDER_URI, null)
            ?.let { saved ->
                selectedFolderUri = Uri.parse(saved)
                binding.txtSavePath.text = "저장 위치: ${selectedFolderUri?.lastPathSegment ?: saved}"
            }

        binding.btnToggleScan.setOnClickListener {
            if (scanning) {
                discovery.stop(); scanning = false
                binding.txtScanStatus.text = "탐색 중지됨"
            } else {
                discovery.start(lifecycleScope); scanning = true
                binding.txtScanStatus.text = "주변 기기 탐색 중 (UDP :${UdpDiscoveryEngine.DEFAULT_DISCOVERY_PORT})"
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
            discovery.peers.collect { peers ->
                if (peers.isEmpty()) {
                    binding.txtPeers.text = "발견된 주변 기기 없음\n(같은 Wi-Fi 연결 확인)"
                } else {
                    binding.txtPeers.text = peers.joinToString("\n") {
                        "• ${it.displayName} (${it.ipAddress}:${it.transferPort})"
                    }
                }
            }
            }
        }

        handleShareIntent(intent)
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
                val stream = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                when {
                    stream != null -> Toast.makeText(this, "공유 파일 준비됨", Toast.LENGTH_SHORT).show()
                    !text.isNullOrBlank() ->
                        Toast.makeText(this, "공유 텍스트 준비됨 (${text.length}자)", Toast.LENGTH_SHORT).show()
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val streams = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                Toast.makeText(this, "다중 파일 ${streams?.size ?: 0}개 공유 수신 대기", Toast.LENGTH_SHORT).show()
            }
        }
    }
}

private const val PREFS = "waveshare"
private const val KEY_FOLDER_URI = "folder_uri"
