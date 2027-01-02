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
import android.util.Log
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
import com.waveshare.app.transfer.StorageReservation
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
    /** When the CPU wake lock was last (re)acquired; 0 while released during idle. */
    private val wakeLockRenewedAtMs = AtomicLong(0L)
    private lateinit var storage: StorageAdapter

    // Prompt ids come from several handler threads at once; a plain counter could hand
    // two prompts the same id and confuse the dialog tracking in MainActivity.
    private val promptSeq = AtomicLong(1L)

    // Waiting pair prompts, shown one at a time (head first). A single StateFlow slot used
    // to be overwritten by the next sender, orphaning the first prompt until its timeout.
    private val promptQueue = ArrayDeque<PendingPairPrompt>()
    private val promptGate = PairPromptGate()

    // Bytes reserved by receive sessions still running, so concurrent sessions
    // cannot each pass the free-space check against the same free bytes.
    private val storageReservation = StorageReservation()

    // Notification/StateFlow updates are throttled: progress arrives per chunk
    // and reposting the notification that often floods the system UI on fast
    // links. Terminal events are never throttled.
    @Volatile private var lastProgressUiAtMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        storage = StorageAdapter(this)
        createChannel()
        startForeground(NOTIF_ID, buildNotification(waitingText(), 0, false))
        acquireLocks()
        startServer()
        scope.launch {
            // Releases used to stage resumable `.part` files in cacheDir, which the OS may
            // evict at any moment. Those leftovers cannot be resumed from filesDir; drop them.
            runCatching { File(cacheDir, STAGING_DIR_NAME).deleteRecursively() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_REFRESH_NAME) {
            // Display name changed in Settings: refresh the idle line in the notification.
            val busy = _progress.value?.active == true || _pendingPair.value != null
            if (!busy) updateNotification(waitingText(), 0, false)
        }
        return START_STICKY
    }

    /**
     * Android 15+ (API 35): a background `dataSync` foreground service gets only 6 hours per
     * 24 hours. When that budget is spent the system calls this on the main thread and the
     * service must stop within seconds — otherwise the process is killed with
     * `RemoteServiceException` (and starting the service again is blocked for the rest of the
     * day). Stop immediately, reject waiting prompts, and leave a normal notification that
     * tells the user how to turn sharing back on.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service timed out (startId=$startId, fgsType=$fgsType): stopping sharing")
        rejectWaitingPrompts()
        _progress.value = null
        // The service is gone, so the switch must not keep claiming "공유 켜짐": turning the pref
        // off makes the UI show OFF (its pref listener applies it) and lets the user turn sharing
        // back on from the foreground, which resets the system's 6-hour budget.
        AppPreferences.setSharingEnabled(this, false)
        postTimeoutNotice()
        stopSelf(startId)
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
        // App-private files dir, NOT cacheDir: the OS may evict cache at any time, which used to
        // wipe resumable `.part` files. filesDir survives until the app is uninstalled / cleared,
        // so an interrupted receive can resume after a reboot or an app swipe-away.
        return File(filesDir, STAGING_DIR_NAME).apply { if (!exists()) mkdirs() }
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
                // A sender is knocking: make sure the CPU stays awake for the prompt/handshake.
                refreshWakeLock()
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
            onReserveStorage = { totalBytes ->
                val required = StorageAdapter.requiredSpaceForReceive(totalBytes)
                val ok = storageReservation.tryReserve(storage.availableInternalBytes(), required)
                if (!ok) updateNotification("저장 공간 부족으로 자동 거절됨", 0, false)
                ok
            },
            onReleaseStorage = { totalBytes ->
                storageReservation.release(StorageAdapter.requiredSpaceForReceive(totalBytes))
            },
            onCommitFile = { stagedFile, safeName, mimeType ->
              // Serialize commits: SAF target-name resolution is check-then-act, so
              // two sessions finishing the same name together could pick one
              // destination and overwrite each other. Commits are short (a copy at
              // most); receiving itself stays parallel.
              synchronized(COMMIT_LOCK) {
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
              }
            },
            onFileCommitted = { file, fellBack, peerName ->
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
                            // The name the sender sent in the handshake (cleaned/capped);
                            // "LAN" used to be hard-coded here.
                            peerName = peerName.ifBlank { "주변 기기" },
                            timestampMs = System.currentTimeMillis(),
                            success = true
                        )
                    )
                }
            },
            onProgress = { progress -> handleProgress(progress) },
            onSessionError = { error ->
                // handleProgress() has already surfaced the terminal message to the user when
                // the last session died; this keeps the cause in logcat for diagnosis.
                Log.w(TAG, "Receive session failed", error)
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

    /**
     * Progress events arrive from session threads (several can run at once).
     * - active: renew the wake lock, show the live progress.
     * - terminal (inactive): clear the shared state ONLY when no other receive session is
     *   still active. Before, one finished session cleared `_progress` (and stopped the
     *   service when sharing was off) even while another session was still receiving.
     */
    private fun handleProgress(progress: TransferProgress) {
        if (progress.active) {
            refreshWakeLock()
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastProgressUiAtMs < PROGRESS_UI_THROTTLE_MS) return
            lastProgressUiAtMs = nowMs
            _progress.value = progress
            val pct = if (progress.totalBytes > 0) {
                ((progress.transferredBytes * 100L) / progress.totalBytes).toInt().coerceIn(0, 100)
            } else 0
            updateNotification(progress.statusText, pct, true)
            return
        }
        if ((server?.activeSessionCount ?: 0) > 0) return
        _progress.value = progress
        updateNotification(progress.statusText, 0, false)
        releaseWakeLock()
        if (!AppPreferences.isSharingEnabled(this)) {
            // Sharing was switched off mid-transfer: the transfer was allowed to
            // finish, and the service now cleans itself up instead of lingering.
            stopSelf()
        }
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
        wakeLockRenewedAtMs.set(System.currentTimeMillis())
    }

    /**
     * Keeps the CPU awake during a transfer. The timeout used to be set once at acquire time,
     * so any transfer longer than 30 minutes lost the wake lock mid-flight (screen off → CPU
     * sleep → 30s IO timeout). Now the timeout is renewed whenever the current grant is older
     * than [WAKELOCK_RENEW_INTERVAL_MS], or re-acquired when it was released during idle.
     */
    private fun refreshWakeLock() {
        val wl = wakeLock ?: return
        val now = System.currentTimeMillis()
        val last = wakeLockRenewedAtMs.get()
        if (wl.isHeld && last > 0L && now - last < WAKELOCK_RENEW_INTERVAL_MS) return
        runCatching {
            if (wl.isHeld) wl.release()
            wl.acquire(WAKELOCK_TIMEOUT_MS)
            wakeLockRenewedAtMs.set(now)
        }
    }

    /** No receive session is running: let the CPU sleep instead of holding a wake lock. */
    private fun releaseWakeLock() {
        val wl = wakeLock ?: return
        runCatching { if (wl.isHeld) wl.release() }
        wakeLockRenewedAtMs.set(0L)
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

    /**
     * Shown when the system ended the foreground service (Android 15 dataSync 6-hour limit).
     * A separate notification id is used because stopping the service removes its own
     * foreground notification.
     */
    private fun postTimeoutNotice() {
        runCatching {
            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            val contentPending = PendingIntent.getActivity(this, 0, openIntent, piFlags)
            val message = "백그라운드 수신은 한 번에 6시간까지만 켜 둘 수 있어요. " +
                "'주변 공유'를 다시 켜면 이어서 받을 수 있어요."
            val notice = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("WaveShare 주변 공유가 잠시 꺼졌어요")
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setContentIntent(contentPending)
                .setAutoCancel(true)
                .build()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.notify(NOTIF_TIMEOUT_ID, notice)
        }
    }

    /** Rejects every waiting prompt (and the one on screen) so no handler waits out its 60s. */
    private fun rejectWaitingPrompts() {
        synchronized(promptQueue) {
            promptQueue.forEach {
                it.decision.complete(false)
                it.headSignal.complete(Unit)
            }
            promptQueue.clear()
        }
        _pendingPair.value = null
    }

    override fun onDestroy() {
        // Every queued prompt is rejected, not just the one on screen, so no handler
        // thread waits out its 60s timeout after the service is gone.
        rejectWaitingPrompts()
        // The service is gone: an "active" progress left in the shared StateFlow would show up
        // as a stuck "수신 중" bar the next time the app collects it.
        _progress.value = null
        server?.stop()
        server = null
        wifiLock?.takeIf { it.isHeld }?.release()
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLockRenewedAtMs.set(0L)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        /** Serializes final commits across concurrent receive sessions. */
        private val COMMIT_LOCK = Any()

        const val PREFS_NAME = "waveshare"
        const val KEY_FOLDER_URI = "folder_uri"
        const val KEY_DEVICE_ALIAS = "device_alias"
        const val KEY_BACKGROUND_ENABLED = "bg_enabled"

        private const val PROGRESS_UI_THROTTLE_MS = 250L
        private const val ACTION_REFRESH_NAME = "com.waveshare.app.action.REFRESH_NAME"
        private const val CHANNEL_ID = "waveshare_transfer"
        private const val NOTIF_ID = 1001
        private const val NOTIF_TIMEOUT_ID = 1002
        private const val TAG = "WaveShareService"
        private const val STAGING_DIR_NAME = "incoming_stage"
        private const val WAKELOCK_TIMEOUT_MS = 30 * 60 * 1000L
        private const val WAKELOCK_RENEW_INTERVAL_MS = 10 * 60 * 1000L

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
         * A send from the home screen ended without a terminal progress event (it threw:
         * connection dropped, file unreadable). Publishing an inactive event is what tells the
         * home screen to hide its progress bar and clear its "transfer active" flag, which
         * otherwise stayed stuck on (and blocked turning sharing off). A receive in progress
         * owns the shared slot and is never overwritten.
         */
        fun publishSendEnded(statusText: String) {
            if (_progress.value?.active == true) return
            _progress.value = TransferProgress(false, "SEND", "", 0, 0, 0, statusText)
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
