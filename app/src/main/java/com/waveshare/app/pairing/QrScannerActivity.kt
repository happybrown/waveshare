package com.waveshare.app.pairing

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.ImageFormat
import android.hardware.Camera
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.waveshare.app.R
import com.waveshare.app.databinding.ActivityQrScannerBinding
import com.waveshare.app.discovery.UdpDiscoveryEngine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Camera QR scanner for pairing ("QR 스캔 연결").
 *
 * Written directly on the framework [Camera] API (no zxing-android-embedded, whose minSdk is
 * 24) so the same code runs on the Galaxy Tab A6 7.0 (API 22) and Android 15: a SurfaceView
 * preview + NV21 preview buffers decoded on a background thread with
 * PlanarYUVLuminanceSource + HybridBinarizer + MultiFormatReader. Continuous autofocus,
 * torch toggle, in-place rotation (preview restarts with the new display orientation) and a
 * viewfinder overlay are all here.
 *
 * Only a WaveShare pairing payload ([QrPairingUri]) is returned: any other QR, or one that
 * fails validation, keeps the scanner open with a short hint instead of closing.
 */
class QrScannerActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        /** The scanned QR text (validated by [QrPairingUri]). */
        const val EXTRA_RESULT = "com.waveshare.app.extra.QR_SCAN_RESULT"

        private const val TAG = "QrScanner"
        private const val REJECT_COOLDOWN_MS = 1_800L
        private const val MESSAGE_SHOW_MS = 2_000L
        private const val TARGET_PREVIEW_AREA = 1280 * 720

        fun intent(context: Context): Intent = Intent(context, QrScannerActivity::class.java)
    }

    private lateinit var binding: ActivityQrScannerBinding

    /** Written on the main thread, read on the camera thread (preview start). */
    @Volatile
    private var surfaceHolder: SurfaceHolder? = null
    @Volatile
    private var surfaceReady = false
    @Volatile
    private var camera: Camera? = null
    private var cameraId = 0
    private var cameraInfo: Camera.CameraInfo? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var decodeThread: HandlerThread? = null
    private var decodeHandler: Handler? = null
    @Volatile
    private var previewing = false
    private var flashOn = false
    private var hasFlash = false
    /** Set on the camera thread, read on the main thread when sizing the preview surface. */
    @Volatile
    private var previewWidth = 0
    @Volatile
    private var previewHeight = 0
    /** True between onResume and onPause; the camera thread checks it before/after opening. */
    @Volatile
    private var resumed = false
    /** Two NV21 callback buffers reused across preview restarts; touched on the camera thread only. */
    private var previewBuffers: Array<ByteArray>? = null
    private var previewBufferSize = 0
    /** Bumped on every preview start (camera thread only) so a stale decode cannot re-queue an old buffer. */
    private var previewSession = 0

    private val decoding = AtomicBoolean(false)
    private val delivered = AtomicBoolean(false)
    @Volatile
    private var destroyed = false
    private val multiFormatReader = MultiFormatReader()
    private var lastRejectedText: String? = null
    private var lastRejectedAt = 0L

    private val hideMessageRunnable = Runnable {
        if (!destroyed && !isFinishing) binding.txtScannerMessage.visibility = View.GONE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(this, R.string.qr_scanner_permission_needed, Toast.LENGTH_LONG).show()
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }
        binding = ActivityQrScannerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsets()
        binding.btnClose.setOnClickListener {
            setResult(Activity.RESULT_CANCELED)
            finish()
        }
        binding.btnFlash.isEnabled = false
        binding.btnFlash.alpha = 0.35f
        binding.btnFlash.setOnClickListener { toggleFlash() }
        binding.surfacePreview.holder.addCallback(this)
        // Rotation with configChanges does not recreate the views: re-fit the preview when the root resizes.
        binding.root.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                adjustPreviewAspect()
            }
        }

        cameraId = findBackCameraId()
        cameraInfo = runCatching {
            Camera.CameraInfo().also { Camera.getCameraInfo(cameraId, it) }
        }.getOrNull()
        hasFlash = packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)
    }

    private fun applyInsets() {
        val baseTop = binding.topBar.paddingTop
        val baseBottom = binding.bottomBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topBar.updatePadding(top = baseTop + bars.top)
            binding.bottomBar.updatePadding(bottom = baseBottom + bars.bottom)
            insets
        }
    }

    private fun findBackCameraId(): Int {
        val count = runCatching { Camera.getNumberOfCameras() }.getOrDefault(0)
        val info = Camera.CameraInfo()
        for (id in 0 until count) {
            runCatching { Camera.getCameraInfo(id, info) }
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) return id
        }
        return 0
    }

    // ---- Lifecycle ----

    override fun onResume() {
        super.onResume()
        resumed = true
        startThreads()
        openCamera()
    }

    override fun onPause() {
        super.onPause()
        stopCamera()
    }

    override fun onDestroy() {
        destroyed = true
        stopCamera()
        if (::binding.isInitialized) binding.txtScannerMessage.removeCallbacks(hideMessageRunnable)
        quitThreads()
        super.onDestroy()
    }

    private fun startThreads() {
        if (cameraThread == null) {
            val ct = HandlerThread("qr-camera").also { it.start() }
            cameraThread = ct
            cameraHandler = Handler(ct.looper)
        }
        if (decodeThread == null) {
            val dt = HandlerThread("qr-decode").also { it.start() }
            decodeThread = dt
            decodeHandler = Handler(dt.looper)
        }
        decoding.set(false)
    }

    /**
     * Stops the camera without blocking the main thread. Every Camera call (open, preview,
     * release) runs on the one camera thread, and this always queues the release there in FIFO
     * order: a quick pause→resume cannot reopen the camera before the previous handle was
     * released, and no Camera is ever released from two threads at once.
     */
    private fun stopCamera() {
        resumed = false
        val handler = cameraHandler
        if (handler != null && handler.post { stopCameraOnThread() }) return
        // No live camera thread to hand the work to (only after quitThreads): release here.
        stopCameraOnThread()
    }

    /** Runs on the camera thread: the only place a Camera handle is ever released. */
    private fun stopCameraOnThread() {
        previewing = false
        val cam = camera ?: return
        camera = null
        releaseCamera(cam)
    }

    /** Ends the camera and decode threads; called once from onDestroy. */
    private fun quitThreads() {
        cameraHandler = null
        val ct = cameraThread
        cameraThread = null
        // quitSafely delivers messages already due (a queued release) before the looper ends.
        ct?.quitSafely()
        decodeHandler = null
        val dt = decodeThread
        decodeThread = null
        dt?.quitSafely()
        decoding.set(false)
    }

    // ---- Camera ----

    @SuppressLint("MissingPermission") // only launched after the CAMERA runtime grant; SecurityException is caught
    private fun openCamera() {
        val handler = cameraHandler ?: return
        handler.post {
            if (!resumed || camera != null) return@post
            try {
                val cam = Camera.open(cameraId)
                camera = cam
                configureCamera(cam)
                // onPause may have run while the camera was opening; it posted
                // stopCameraOnThread after this task, which releases this handle.
                if (!resumed) return@post
                if (surfaceReady) startPreview(cam)
            } catch (e: Exception) {
                Log.w(TAG, "Camera open failed", e)
                runOnUiThread {
                    if (!destroyed && !isFinishing) showCameraError()
                }
            }
        }
    }

    private fun configureCamera(cam: Camera) {
        val params = cam.parameters ?: return
        choosePreviewSize(params.supportedPreviewSizeList())?.let { size ->
            previewWidth = size.width
            previewHeight = size.height
            params.setPreviewSize(size.width, size.height)
        }
        params.previewFormat = ImageFormat.NV21

        val focusModes = params.supportedFocusModes
        val preferredFocus = listOf(
            Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE,
            Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO,
            Camera.Parameters.FOCUS_MODE_AUTO
        )
        preferredFocus.firstOrNull { focusModes?.contains(it) == true }?.let { params.focusMode = it }

        if (hasFlash) {
            params.flashMode = if (flashOn) {
                Camera.Parameters.FLASH_MODE_TORCH
            } else {
                Camera.Parameters.FLASH_MODE_OFF
            }
        }
        try {
            cam.setParameters(params)
        } catch (e: Exception) {
            // Some ROMs advertise a focus/flash mode they then reject; retry with a plain preview.
            Log.w(TAG, "Camera parameters rejected, retrying minimal", e)
            runCatching {
                val plain = cam.parameters
                if (previewWidth > 0 && previewHeight > 0) {
                    plain.setPreviewSize(previewWidth, previewHeight)
                }
                plain.previewFormat = ImageFormat.NV21
                runCatching { plain.flashMode = Camera.Parameters.FLASH_MODE_OFF }
                cam.setParameters(plain)
            }
        }
        updateDisplayOrientation(cam)
        // Some ROMs claim a camera flash feature the back camera cannot actually torch.
        val torchSupported = runCatching {
            cam.parameters.supportedFlashModes?.contains(Camera.Parameters.FLASH_MODE_TORCH) == true
        }.getOrDefault(false)
        if (!torchSupported) flashOn = false
        hasFlash = hasFlash && torchSupported
        runOnUiThread {
            if (destroyed || isFinishing) return@runOnUiThread
            adjustPreviewAspect()
            binding.btnFlash.isEnabled = hasFlash
            binding.btnFlash.alpha = if (hasFlash) 1f else 0.35f
            binding.btnFlash.setImageResource(if (flashOn) R.drawable.ic_flash_on else R.drawable.ic_flash_off)
            binding.btnFlash.contentDescription =
                getString(if (flashOn) R.string.qr_scanner_flash_off else R.string.qr_scanner_flash_on)
        }
    }

    @Suppress("DEPRECATION")
    private fun choosePreviewSize(sizes: List<Camera.Size>?): Camera.Size? {
        if (sizes.isNullOrEmpty()) return null
        return sizes
            .filter { it.width >= 640 && it.width <= 1920 && it.width >= it.height }
            .minByOrNull { size ->
                val area = size.width.toLong() * size.height
                val ratio = size.width.toFloat() / size.height
                val ratioPenalty = if (ratio in 1.33f..1.79f) 0L else 400_000L
                abs(area - TARGET_PREVIEW_AREA) + ratioPenalty
            }
            ?: sizes.minByOrNull { abs(it.width.toLong() * it.height - TARGET_PREVIEW_AREA) }
    }

    @Suppress("DEPRECATION")
    private fun Camera.Parameters.supportedPreviewSizeList(): List<Camera.Size>? =
        runCatching { supportedPreviewSizes }.getOrNull()

    @Suppress("DEPRECATION")
    private fun updateDisplayOrientation(cam: Camera) {
        val info = cameraInfo ?: return
        val rotation = runCatching { windowManager.defaultDisplay.rotation }
            .getOrDefault(Surface.ROTATION_0)
        val degrees = when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val orientation = if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
            (360 - ((info.orientation + degrees) % 360)) % 360
        } else {
            (info.orientation - degrees + 360) % 360
        }
        runCatching { cam.setDisplayOrientation(orientation) }
    }

    private fun startPreview(cam: Camera) {
        val holder = surfaceHolder ?: return
        if (!surfaceReady) return
        try {
            cam.setPreviewDisplay(holder)
            // Clear any buffer queue left over from the last preview session before handing the
            // reused buffers back, so rotation / surfaceChanged never piles up extra buffers.
            runCatching { cam.setPreviewCallbackWithBuffer(null) }
            val session = ++previewSession
            val width = previewWidth
            val height = previewHeight
            val bufferSize = width * height * ImageFormat.getBitsPerPixel(ImageFormat.NV21) / 8
            if (bufferSize > 0) {
                for (buffer in callbackBuffers(bufferSize)) cam.addCallbackBuffer(buffer)
            }
            cam.setPreviewCallbackWithBuffer { data, _ ->
                if (data == null) return@setPreviewCallbackWithBuffer
                if (delivered.get() || decoding.getAndSet(true)) {
                    // Still decoding the previous frame (or already done): hand this buffer straight back.
                    if (camera === cam) runCatching { cam.addCallbackBuffer(data) }
                    return@setPreviewCallbackWithBuffer
                }
                val decoder = decodeHandler
                if (decoder == null) {
                    decoding.set(false)
                    if (camera === cam) runCatching { cam.addCallbackBuffer(data) }
                    return@setPreviewCallbackWithBuffer
                }
                decoder.post {
                    try {
                        if (camera === cam) handleFrame(data, width, height)
                    } catch (e: Exception) {
                        Log.w(TAG, "Decode frame failed", e)
                    } finally {
                        decoding.set(false)
                        cameraHandler?.post {
                            // Only the preview session that handed out this buffer may take it
                            // back: after a restart that buffer is already queued again.
                            if (camera === cam && previewSession == session) {
                                runCatching { cam.addCallbackBuffer(data) }
                            }
                        }
                    }
                }
            }
            cam.startPreview()
            previewing = true
        } catch (e: Exception) {
            Log.w(TAG, "Preview start failed", e)
            runOnUiThread {
                if (!destroyed && !isFinishing) showCameraError()
            }
        }
    }

    /**
     * The two NV21 callback buffers, allocated once per preview size and reused on every
     * restart (rotation, surfaceChanged): a 1280x720 preview used to allocate ~1.8 MB x 2 on
     * each restart. Camera thread only.
     */
    private fun callbackBuffers(size: Int): Array<ByteArray> {
        val cached = previewBuffers
        if (cached != null && previewBufferSize == size) return cached
        return Array(2) { ByteArray(size) }.also {
            previewBuffers = it
            previewBufferSize = size
        }
    }

    private fun releaseCamera(cam: Camera) {
        runCatching { cam.setPreviewCallbackWithBuffer(null) }
        runCatching { cam.stopPreview() }
        runCatching { cam.release() }
    }

    private fun toggleFlash() {
        if (!hasFlash) return
        flashOn = !flashOn
        binding.btnFlash.setImageResource(if (flashOn) R.drawable.ic_flash_on else R.drawable.ic_flash_off)
        binding.btnFlash.contentDescription =
            getString(if (flashOn) R.string.qr_scanner_flash_off else R.string.qr_scanner_flash_on)
        cameraHandler?.post {
            val cam = camera ?: return@post
            runCatching {
                val params = cam.parameters
                params.flashMode = if (flashOn) {
                    Camera.Parameters.FLASH_MODE_TORCH
                } else {
                    Camera.Parameters.FLASH_MODE_OFF
                }
                cam.setParameters(params)
            }.onFailure { error ->
                Log.w(TAG, "Torch toggle failed", error)
                runOnUiThread {
                    if (destroyed || isFinishing) return@runOnUiThread
                    flashOn = false
                    binding.btnFlash.setImageResource(R.drawable.ic_flash_off)
                    binding.btnFlash.contentDescription = getString(R.string.qr_scanner_flash_on)
                    Toast.makeText(this@QrScannerActivity, R.string.qr_scanner_flash_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // ---- SurfaceHolder.Callback (main thread) ----

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceHolder = holder
        surfaceReady = true
        cameraHandler?.post {
            val cam = camera ?: return@post
            if (!previewing) startPreview(cam)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceHolder = holder
        surfaceReady = true
        runOnUiThread { if (!destroyed && !isFinishing) adjustPreviewAspect() }
        cameraHandler?.post {
            val cam = camera ?: return@post
            if (previewing) {
                previewing = false
                runCatching { cam.setPreviewCallbackWithBuffer(null) }
                runCatching { cam.stopPreview() }
            }
            startPreview(cam)
        }
    }

    /**
     * Sizes the preview SurfaceView to the camera's displayed aspect (centre-cropped to fill
     * the screen) so the preview is never stretched, in portrait or landscape.
     */
    @Suppress("DEPRECATION")
    private fun adjustPreviewAspect() {
        val width = previewWidth
        val height = previewHeight
        if (width <= 0 || height <= 0) return
        val root = binding.root
        val containerW = root.width
        val containerH = root.height
        if (containerW <= 0 || containerH <= 0) return
        val rotation = runCatching { windowManager.defaultDisplay.rotation }
            .getOrDefault(Surface.ROTATION_0)
        val portraitDisplay = rotation == Surface.ROTATION_0 || rotation == Surface.ROTATION_180
        val aspectW = (if (portraitDisplay) height else width).toFloat()
        val aspectH = (if (portraitDisplay) width else height).toFloat()
        if (aspectW <= 0f || aspectH <= 0f) return
        val scale = maxOf(containerW / aspectW, containerH / aspectH)
        val newW = (aspectW * scale).toInt()
        val newH = (aspectH * scale).toInt()
        val lp = binding.surfacePreview.layoutParams
        if (lp.width != newW || lp.height != newH) {
            lp.width = newW
            lp.height = newH
            binding.surfacePreview.layoutParams = lp
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        surfaceHolder = null
        cameraHandler?.post {
            val cam = camera ?: return@post
            previewing = false
            runCatching { cam.setPreviewCallbackWithBuffer(null) }
            runCatching { cam.stopPreview() }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        runOnUiThread { if (!destroyed && !isFinishing) adjustPreviewAspect() }
        cameraHandler?.post {
            val cam = camera ?: return@post
            updateDisplayOrientation(cam)
            if (previewing) {
                previewing = false
                runCatching { cam.setPreviewCallbackWithBuffer(null) }
                runCatching { cam.stopPreview() }
                startPreview(cam)
            }
        }
    }

    // ---- Decoding (decode thread) ----

    private fun handleFrame(data: ByteArray, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || delivered.get()) return
        val source = runCatching {
            PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false)
        }.getOrNull() ?: return
        val text = try {
            // One MultiFormatReader instance is shared across pause/resume sessions; serialize it.
            synchronized(multiFormatReader) {
                multiFormatReader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
            }
        } catch (e: Exception) {
            null
        } finally {
            synchronized(multiFormatReader) { multiFormatReader.reset() }
        } ?: return
        if (text.isBlank()) return

        when (val parsed = QrPairingUri.parse(text, UdpDiscoveryEngine.DEFAULT_TRANSFER_PORT)) {
            is QrPairResult.Valid -> deliver(text)
            is QrPairResult.Invalid -> onRejectedCode(text, parsed.reason)
        }
    }

    private fun deliver(text: String) {
        if (!delivered.compareAndSet(false, true)) return
        runOnUiThread {
            if (destroyed || isFinishing) return@runOnUiThread
            vibrateOnce()
            setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_RESULT, text))
            finish()
        }
    }

    private fun onRejectedCode(text: String, reason: QrReject) {
        val now = SystemClock.elapsedRealtime()
        if (text == lastRejectedText && now - lastRejectedAt < REJECT_COOLDOWN_MS) return
        lastRejectedText = text
        lastRejectedAt = now
        runOnUiThread {
            if (destroyed || isFinishing) return@runOnUiThread
            val message = binding.txtScannerMessage
            // Say why it was refused (needs an app update, bad port, not a pairing code, ...)
            // with the same wording the main screen's toast uses.
            message.text = getString(QrMessages.errorRes(reason))
            message.visibility = View.VISIBLE
            message.removeCallbacks(hideMessageRunnable)
            message.postDelayed(hideMessageRunnable, MESSAGE_SHOW_MS)
        }
    }

    private fun vibrateOnce() {
        val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
        if (!vibrator.hasVibrator()) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(60L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(60L)
            }
        }
    }

    private fun showCameraError() {
        Toast.makeText(this, R.string.qr_scanner_camera_error, Toast.LENGTH_LONG).show()
        setResult(Activity.RESULT_CANCELED)
        finish()
    }
}
