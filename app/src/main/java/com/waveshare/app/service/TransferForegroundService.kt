package com.waveshare.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.waveshare.app.discovery.UdpDiscoveryEngine
import com.waveshare.app.transfer.IncomingPairRequest
import com.waveshare.app.transfer.TransferProgress
import com.waveshare.app.transfer.TransferServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File

data class PendingPairPrompt(
    val request: IncomingPairRequest,
    val decision: CompletableDeferred<Boolean>
)

/**
 * Foreground service keeping TCP receiver alive with WifiLock + WakeLock (API 22~35).
 */
class TransferForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var server: TransferServer? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIF_ID, buildNotification("수신 대기 중 (:${UdpDiscoveryEngine.DEFAULT_TRANSFER_PORT})", 0, false))
        acquireLocks()
        startServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    private fun startServer() {
        if (server != null) return
        val srv = TransferServer(
            port = UdpDiscoveryEngine.DEFAULT_TRANSFER_PORT,
            receiverNameProvider = { "${Build.MANUFACTURER} ${Build.MODEL}".trim() },
            targetDirProvider = {
                val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                File(base, "WaveShare")
            },
            onPairRequest = { req ->
                val deferred = CompletableDeferred<Boolean>()
                _pendingPair.value = PendingPairPrompt(req, deferred)
                val accepted = runBlocking { deferred.await() }
                _pendingPair.value = null
                accepted
            },
            onFileCommitted = { file ->
                updateNotification("저장 완료: ${file.name}", 100, false)
            },
            onProgress = { progress ->
                _progress.value = progress
                val pct = if (progress.totalBytes > 0) {
                    ((progress.transferredBytes * 100L) / progress.totalBytes).toInt().coerceIn(0, 100)
                } else 0
                updateNotification(progress.statusText, pct, progress.active)
            }
        )
        server = srv
        scope.launch { srv.startLoop() }
    }

    private fun acquireLocks() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wifi?.createWifiLock(mode, "waveshare:transfer")?.apply {
            setReferenceCounted(false)
            acquire()
        }
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "waveshare:cpu")?.apply {
            setReferenceCounted(false)
            acquire(30 * 60 * 1000L) // 30-min safety cap
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "WaveShare 파일 전송",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    private fun buildNotification(text: String, percent: Int, active: Boolean): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("WaveShare")
            .setContentText(text)
            .setOngoing(active)
            .setProgress(if (active) 100 else 0, if (active) percent else 0, false)
            .build()

    private fun updateNotification(text: String, percent: Int, active: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text, percent, active))
    }

    override fun onDestroy() {
        server?.stop()
        server = null
        wifiLock?.takeIf { it.isHeld }?.release()
        wakeLock?.takeIf { it.isHeld }?.release()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "waveshare_transfer"
        private const val NOTIF_ID = 1001

        private val _pendingPair = MutableStateFlow<PendingPairPrompt?>(null)
        val pendingPair: StateFlow<PendingPairPrompt?> = _pendingPair.asStateFlow()

        private val _progress = MutableStateFlow<TransferProgress?>(null)
        val progress: StateFlow<TransferProgress?> = _progress.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, TransferForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
