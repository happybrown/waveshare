package com.waveshare.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.documentfile.provider.DocumentFile
import com.waveshare.app.discovery.UdpDiscoveryEngine
import com.waveshare.app.storage.CollisionPolicy
import com.waveshare.app.storage.StorageAdapter
import com.waveshare.app.transfer.IncomingPairRequest
import com.waveshare.app.transfer.PairPromptGate
import com.waveshare.app.transfer.PairPromptTiming
import com.waveshare.app.transfer.TransferProgress
import com.waveshare.app.transfer.TransferProtocol
import com.waveshare.app.transfer.TransferServer
import com.waveshare.app.ui.MainActivity
import com.waveshare.app.util.AppPreferences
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
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicLong

data class PendingPairPrompt(
    val id: Long,
    val request: IncomingPairRequest,
    val decision: CompletableDeferred<Boolean>,
    /** Completed when this prompt reaches the head of the queue and is shown. */
    val headSignal: CompletableDeferred<Unit> = CompletableDeferred()
) {
    /**
     * When it became head; the decision timer runs from here, not from arrival.
     * Outside the constructor so mutating it does not change equals/hashCode.
     */
    @Volatile var becameHeadAtMs: Long = 0L
}

/**
 * Foreground service keeping TCP receiver alive with WifiLock + WakeLock (API 22~35).
 * - Commits verified files into the user's persisted SAF tree URI (or Download/WaveShare fallback).
 * - Pair prompts time out 60s after reaching the head of the queue (total wait capped),
 *   so the accept loop never deadlocks and queued prompts are not starved.
 */
class TransferForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var server: TransferServer? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var storage: StorageAdapter

    // Prompt ids come from several handler threads at once; a plain counter could hand
    // two prompts the same id and confuse the dialog tracking in MainActivity.
    private val promptSeq = AtomicLong(1L)

    // Waiting pair prompts, shown one at a time (head first). A single StateFlow slot used
    // to be overwritten by the next sender, orphaning the first prompt until its timeout.
    private val promptQueue = ArrayDeque<PendingPairPrompt>()
    private val promptGate = PairPromptGate()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        storage = StorageAdapter(this)
        createChannel()
        startForeground(NOTIF_ID, buildNotification(waitingText(), 0, false))
        acquireLocks()
        startServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_REFRESH_NAME) {
            // Display name changed in Settings: refresh the idle line in the notification.
            val busy = _progress.value?.active == true || _pendingPair.value != null
            if (!busy) updateNotification(waitingText(), 0, false)
        }
        return START_STICKY
    }

    /** Idle notification line: the name other devices see + the listening port. */
    private fun waitingText(): String =
        "${AppPreferences.effectiveDisplayName(this)} · 수신 대기 중 (:${UdpDiscoveryEngine.DEFAULT_TRANSFER_PORT})"

    /** Notification line for the prompt currently shown (head of the queue only). */
    private fun showPairNotification(prompt: PendingPairPrompt) {
        val req = prompt.request
        updateNotification("${req.senderName} · 확인 코드 ${req.sasCode} (수락 대기)", 0, true)
    }

    private fun savedTreeUri(): Uri? {
        val raw = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(KEY_FOLDER_URI, null)
            ?: return null
        return runCatching { Uri.parse(raw) }.getOrNull()
    }

    private fun stagingDir(): File {
        // App-private staging directory supports atomic `.part` resume on all Android API 22~35.
        return File(cacheDir, "incoming_stage").apply { if (!exists()) mkdirs() }
    }

    private fun defaultDownloadDir(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "WaveShare")
            .apply { if (!exists()) mkdirs() }

    private fun startServer() {
        if (server != null) return
        val srv = TransferServer(
            port = UdpDiscoveryEngine.DEFAULT_TRANSFER_PORT,
            receiverNameProvider = {
                // What the sender sees as this device in the HELLO reply: custom name, else Build.MODEL.
                AppPreferences.effectiveDisplayName(this)
            },
            stagingDirProvider = { stagingDir() },
            onPairRequest = { req ->
                if (!storage.hasEnoughInternalSpace(req.totalBytes)) {
                    updateNotification("저장 공간 부족으로 자동 거절됨", 0, false)
                    return@TransferServer false
                }
                // One prompt per sender, a bounded queue, and a cooldown after a rejection:
                // a flooding peer is auto-rejected instead of stacking dialogs or evicting
                // another sender's waiting prompt.
                if (!promptGate.tryEnter(req.senderAddress, System.currentTimeMillis())) {
                    return@TransferServer false
                }
                val arrivedAtMs = System.currentTimeMillis()
                val prompt = PendingPairPrompt(
                    id = promptSeq.getAndIncrement(),
                    request = req,
                    decision = CompletableDeferred()
                )
                var accepted = false
                try {
                    val isHead = synchronized(promptQueue) {
                        promptQueue.addLast(prompt)
                        _pendingPair.value = promptQueue.firstOrNull()
                        (promptQueue.firstOrNull() === prompt).also { head ->
                            if (head) {
                                prompt.becameHeadAtMs = arrivedAtMs
                                prompt.headSignal.complete(Unit)
                            }
                        }
                    }
                    // Only the head prompt owns the notification: a queued request must not
                    // overwrite the SAS code the dialog is showing for the head.
                    if (isHead) showPairNotification(prompt)

                    // The decision timer starts at promotion to head, so a prompt queued
                    // behind another does not expire right after appearing. The total wait
                    // is capped (PairPromptTiming) because the sender gives up after 75s.
                    accepted = runBlocking {
                        val promoted = withTimeoutOrNull(
                            PairPromptTiming.queueWaitMs(arrivedAtMs, System.currentTimeMillis())
                        ) { prompt.headSignal.await(); true } ?: false
                        if (!promoted) {
                            false
                        } else {
                            val waitMs = PairPromptTiming.headWaitMs(arrivedAtMs, prompt.becameHeadAtMs)
                            if (waitMs <= 0L) {
                                false
                            } else {
                                withTimeoutOrNull(waitMs) { prompt.decision.await() } ?: false
                            }
                        }
                    }
                } finally {
                    // Whatever happened above, the queue entry and the gate slot are released
                    // and the next prompt is promoted (its timer and notification start now).
                    val newHead = synchronized(promptQueue) {
                        promptQueue.remove(prompt)
                        _pendingPair.value = promptQueue.firstOrNull()
                        promptQueue.firstOrNull()
                    }
                    if (newHead != null && !newHead.headSignal.isCompleted) {
                        newHead.becameHeadAtMs = System.currentTimeMillis()
                        newHead.headSignal.complete(Unit)
                        showPairNotification(newHead)
                    } else if (newHead == null && !accepted) {
                        updateNotification(waitingText(), 0, false)
                    }
                    promptGate.exit(req.senderAddress, accepted, System.currentTimeMillis())
                }
                accepted
            },
            onCommitFile = { stagedFile, safeName, mimeType ->
                val treeUri = savedTreeUri()
                val committedToSaf = treeUri != null && commitToSaf(treeUri, stagedFile, safeName, mimeType)
                if (!committedToSaf) {
                    // The chosen folder failed (permission revoked, provider error, ...):
                    // the file still lands in Download/WaveShare. Returned per file so the
                    // completion notice names the right file even under concurrent receives.
                    val dest = TransferProtocol.uniqueFile(defaultDownloadDir(), safeName)
                    if (!stagedFile.renameTo(dest)) {
                        try {
                            stagedFile.copyTo(dest, overwrite = true)
                            check(dest.length() == stagedFile.length()) { "Fallback copy truncated" }
                        } catch (e: Exception) {
                            // No partial file left behind; the verified .part stays staged so
                            // a retry can commit again without re-uploading.
                            runCatching { dest.delete() }
                            throw e
                        }
                        stagedFile.delete()
                    }
                }
                !committedToSaf && treeUri != null
            },
            onFileCommitted = { file, fellBack ->
                val notice = if (fellBack) {
                    "선택한 폴더에 저장하지 못해 Download/WaveShare에 저장 완료: ${file.name}"
                } else {
                    "저장 완료: ${file.name}"
                }
                updateNotification(notice, 100, false)
                runCatching {
                    com.waveshare.app.storage.TransferHistoryStore(applicationContext).add(
                        com.waveshare.app.storage.TransferRecord(
                            direction = "RECV",
                            fileName = file.name,
                            bytes = file.length(),
                            peerName = "LAN",
                            timestampMs = System.currentTimeMillis(),
                            success = true
                        )
                    )
                }
            },
            onProgress = { progress ->
                if (progress.active) refreshWakeLock()
                _progress.value = progress
                val pct = if (progress.totalBytes > 0) {
                    ((progress.transferredBytes * 100L) / progress.totalBytes).toInt().coerceIn(0, 100)
                } else 0
                updateNotification(progress.statusText, pct, progress.active)
                if (!progress.active && !AppPreferences.isSharingEnabled(this)) {
                    // Sharing was switched off mid-transfer: the transfer was allowed to
                    // finish, and the service now cleans itself up instead of lingering.
                    stopSelf()
                }
            },
            onError = { error ->
                // e.g. the transfer port is already bound: say so instead of looking ready.
                val text = "수신 포트를 열지 못했어요 (${UdpDiscoveryEngine.DEFAULT_TRANSFER_PORT}) · " +
                    "공유를 껐다 켜 보세요"
                _progress.value = TransferProgress(false, "RECV", "", 0, 0, 0, text)
                updateNotification(text, 0, false)
            }
        )
        server = srv
        scope.launch { srv.startLoop() }
    }

    private fun commitToSaf(treeUri: Uri, stagedFile: File, safeName: String, mimeType: String): Boolean {
        var created: DocumentFile? = null
        return try {
            val dir = DocumentFile.fromTreeUri(this, treeUri) ?: return false
            val targetName = storage.resolveTargetName(treeUri, safeName, CollisionPolicy.AUTO_RENAME)
                ?: return false
            val doc = dir.createFile(mimeType, targetName) ?: return false
            created = doc
            val out = contentResolver.openOutputStream(doc.uri, "w") ?: run {
                runCatching { doc.delete() }
                return false
            }
            var copied = 0L
            out.use { os ->
                FileInputStream(stagedFile).use { fis ->
                    copied = fis.copyTo(os, 64 * 1024)
                }
            }
            check(copied == stagedFile.length()) { "SAF copy truncated: $copied/${stagedFile.length()}" }
            stagedFile.delete()
            true
        } catch (e: Exception) {
            // A half-copied document must not stay behind looking like the received file;
            // the caller falls back to Download/WaveShare with the staged file intact.
            created?.let { runCatching { it.delete() } }
            false
        }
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
            acquire(WAKELOCK_TIMEOUT_MS)
        }
    }

    private fun refreshWakeLock() {
        wakeLock?.let { wl ->
            if (!wl.isHeld) wl.acquire(WAKELOCK_TIMEOUT_MS)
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

    private fun buildNotification(text: String, percent: Int, active: Boolean): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val contentPending = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("WaveShare")
            .setContentText(text)
            .setContentIntent(contentPending)
            .setOngoing(active)
            .setProgress(if (active) 100 else 0, if (active) percent else 0, false)
            .build()
    }

    private fun updateNotification(text: String, percent: Int, active: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text, percent, active))
    }

    override fun onDestroy() {
        // Every queued prompt is rejected, not just the one on screen, so no handler
        // thread waits out its 60s timeout after the service is gone.
        synchronized(promptQueue) {
            promptQueue.forEach {
                it.decision.complete(false)
                it.headSignal.complete(Unit)
            }
            promptQueue.clear()
        }
        _pendingPair.value = null
        server?.stop()
        server = null
        wifiLock?.takeIf { it.isHeld }?.release()
        wakeLock?.takeIf { it.isHeld }?.release()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val PREFS_NAME = "waveshare"
        const val KEY_FOLDER_URI = "folder_uri"
        const val KEY_DEVICE_ALIAS = "device_alias"
        const val KEY_BACKGROUND_ENABLED = "bg_enabled"

        private const val ACTION_REFRESH_NAME = "com.waveshare.app.action.REFRESH_NAME"
        private const val CHANNEL_ID = "waveshare_transfer"
        private const val NOTIF_ID = 1001
        private const val WAKELOCK_TIMEOUT_MS = 30 * 60 * 1000L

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

        fun stop(context: Context) {
            context.stopService(Intent(context, TransferForegroundService::class.java))
        }

        /**
         * Re-renders the idle notification with the current display name. Called when the
         * name is edited in Settings while sharing is on; safe to call only while sharing is on.
         */
        fun refreshNotification(context: Context) {
            val intent = Intent(context, TransferForegroundService::class.java)
                .setAction(ACTION_REFRESH_NAME)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
