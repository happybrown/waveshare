package com.waveshare.app.ui.viewer

import com.waveshare.app.ui.ActionItem
import com.waveshare.app.ui.SystemBarInsets
import com.waveshare.app.ui.WaveSheet
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.PointF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import coil.load
import coil.request.Disposable
import coil.request.ImageRequest
import com.caverock.androidsvg.SVG
import com.davemorrissey.labs.subscaleview.ImageSource
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.waveshare.app.R
import com.waveshare.app.util.DeviceTier
import com.waveshare.app.util.FileNames
import com.waveshare.app.viewer.ImageSampling
import com.waveshare.app.viewer.SafeRead
import com.waveshare.app.viewer.ViewerCoil
import com.waveshare.app.viewer.ViewerItem
import com.waveshare.app.viewer.ViewerKind
import com.waveshare.app.viewer.ViewerLauncher
import com.waveshare.app.viewer.ViewerSession
import com.waveshare.app.viewer.ViewerSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Full-screen image viewer: swipe between the folder's images, pinch/double-tap zoom,
 * GIF/SVG support, slideshow, EXIF info, rotate/flip/resize/compress copies, side-by-side
 * compare, wallpaper and share. API 22 (Galaxy Tab A6) safe: BitmapFactory + ExifInterface
 * instead of ImageDecoder, Coil's Movie-based GIF decoder on old APIs.
 */
class ImageViewerActivity : AppCompatActivity() {

    private lateinit var pager: ViewPager2
    private lateinit var topBar: LinearLayout
    private lateinit var bottomContainer: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var counterView: TextView
    private lateinit var infoView: TextView
    private lateinit var strip: LinearLayout
    private lateinit var stripScroll: HorizontalScrollView

    private var items: List<ViewerItem> = emptyList()
    private var index = 0
    private var barsVisible = true
    private var slideshow = false
    private val handler = Handler(Looper.getMainLooper())
    private var slideRunnable: Runnable? = null

    /**
     * The finished edit waiting for the save picker, as a cache file rather than an
     * in-memory bitmap: rotating (or the process dying) while the system picker is
     * open recreates this activity, and a bitmap field would be lost, leaving the
     * picker-created document empty. The path rides in savedInstanceState.
     */
    private var pendingEditFile: File? = null
    private var editInProgress = false
    private lateinit var editProgress: ProgressBar

    private val prefs by lazy { getSharedPreferences("viewer", MODE_PRIVATE) }
    private var slideshowMs = 5000L

    // Separate launchers per format so a PNG/WebP source keeps its transparency instead
    // of being flattened to JPEG; everything else saves as JPEG as before.
    private val saveJpegLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("image/jpeg")
    ) { uri -> onSaveTargetChosen(uri) }

    private val savePngLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("image/png")
    ) { uri -> onSaveTargetChosen(uri) }

    private fun onSaveTargetChosen(uri: Uri?) {
        val file = pendingEditFile
        pendingEditFile = null
        if (uri == null) {
            // Picker cancelled: no document was created, just drop the prepared edit.
            file?.delete()
            return
        }
        if (file == null || !file.exists()) {
            // The picker already created the document; remove it instead of leaving
            // an empty file behind when the prepared edit is gone.
            deleteCreatedDocument(uri)
            toast(getString(R.string.viewer_save_failed))
            return
        }
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        file.inputStream().use { input -> input.copyTo(out) }
                        true
                    } ?: false
                }.getOrDefault(false)
            }
            file.delete()
            if (!ok) deleteCreatedDocument(uri)
            toast(if (ok) getString(R.string.viewer_saved) else getString(R.string.viewer_save_failed))
        }
    }

    private fun deleteCreatedDocument(uri: Uri) {
        runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        slideshowMs = prefs.getLong(KEY_SLIDE_MS, 5000L)
        // Restore an edit prepared before recreation (rotation / process death while
        // the save picker was open); stale prepared edits from earlier sessions go.
        pendingEditFile = savedInstanceState?.getString(KEY_PENDING_EDIT)
            ?.let { File(it) }?.takeIf { it.exists() }
        runCatching {
            cacheDir.listFiles { f -> f.name.startsWith(PENDING_EDIT_PREFIX) }
                ?.filter { it.absolutePath != pendingEditFile?.absolutePath }
                ?.forEach { it.delete() }
        }

        val token = intent.getLongExtra(ViewerLauncher.EXTRA_TOKEN, -1L)
        val startIndex = intent.getIntExtra(ViewerLauncher.EXTRA_INDEX, 0)
        val fromSession = ViewerSession.itemsFor(token)
        items = fromSession.ifEmpty { listOf(itemFromIntent()) }
        if (items.isEmpty()) {
            finish()
            return
        }
        index = startIndex.coerceIn(0, items.lastIndex)

        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        setContentView(buildRoot().also { SystemBarInsets.apply(it) })

        pager.adapter = ImagePagerAdapter()
        pager.setCurrentItem(index, false)
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                index = position
                updateChrome()
                highlightStrip(position)
                if (slideshow) scheduleSlide()
            }
        })

        buildStrip()
        updateChrome()
    }

    override fun onPause() {
        super.onPause()
        if (slideshow) stopSlideshow()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingEditFile?.let { outState.putString(KEY_PENDING_EDIT, it.absolutePath) }
    }

    override fun onDestroy() {
        // Rotation keeps the prepared edit for the recreated activity; finishing drops it.
        if (isFinishing) pendingEditFile?.delete()
        stopSlideshow()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---- layout ----

    private fun buildRoot(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        pager = ViewPager2(this).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
            offscreenPageLimit = 1
        }
        root.addView(pager)

        val top = ViewerChrome.topBar(this, "", scrim = true) { finish() }
        topBar = top.view
        topBar.layoutParams = FrameLayout.LayoutParams(MATCH, WRAP).apply { gravity = Gravity.TOP }
        titleView = top.title
        counterView = top.addPill()
        root.addView(topBar)

        bottomContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_viewer_scrim_bottom)
            layoutParams = FrameLayout.LayoutParams(MATCH, WRAP).apply { gravity = Gravity.BOTTOM }
        }
        stripScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(MATCH, dp(58))
        }
        strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        stripScroll.addView(strip)
        bottomContainer.addView(stripScroll)

        infoView = TextView(this).apply {
            setTextColor(0xFFC7CFD9.toInt())
            textSize = 12f
            setPadding(dp(12), 0, dp(12), dp(2))
        }
        bottomContainer.addView(infoView)

        val bottom = ViewerChrome.bottomBar(this, transparent = true)
        bottomBar = bottom.view
        bottom.text(getString(R.string.viewer_share)) { shareCurrent() }
        bottom.text(getString(R.string.viewer_edit)) { showEditMenu() }
        bottom.text(getString(R.string.viewer_info)) { showInfo() }
        bottom.text(getString(R.string.viewer_more)) { showMoreMenu() }
        bottomContainer.addView(bottomBar)
        root.addView(bottomContainer)

        // Decoding/transforming a large photo takes a moment; without feedback the
        // edit tap looks like it did nothing until the save picker appears.
        editProgress = ProgressBar(this).apply {
            layoutParams = FrameLayout.LayoutParams(WRAP, WRAP).apply { gravity = Gravity.CENTER }
            contentDescription = getString(R.string.viewer_edit_preparing)
            visibility = View.GONE
        }
        root.addView(editProgress)

        return root
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ---- pager ----

    private inner class ImagePagerAdapter : RecyclerView.Adapter<ImagePagerAdapter.Holder>() {

        inner class Holder(
            val root: FrameLayout,
            val ssiv: SubsamplingScaleImageView,
            val img: ImageView,
            val progress: ProgressBar,
            val error: TextView
        ) : RecyclerView.ViewHolder(root) {
            /** Bumped on every bind; async loads apply their result only if it still matches. */
            var bindToken: Long = 0L
            var gifRequest: Disposable? = null
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val root = FrameLayout(ctx)
            root.layoutParams = ViewGroup.LayoutParams(MATCH, MATCH)

            val ssiv = SubsamplingScaleImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
                setBackgroundColor(Color.BLACK)
                setDoubleTapZoomScale(2f)
                setMinimumScaleType(SubsamplingScaleImageView.SCALE_TYPE_CENTER_INSIDE)
            }
            val img = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
                scaleType = ImageView.ScaleType.FIT_CENTER
                visibility = View.GONE
            }
            val progress = ProgressBar(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(WRAP, WRAP).apply { gravity = Gravity.CENTER }
            }
            val error = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                textSize = 14f
                layoutParams = FrameLayout.LayoutParams(WRAP, WRAP).apply {
                    gravity = Gravity.CENTER
                    marginStart = dp(24)
                    marginEnd = dp(24)
                }
                visibility = View.GONE
            }
            root.addView(ssiv)
            root.addView(img)
            root.addView(progress)
            root.addView(error)
            return Holder(root, ssiv, img, progress, error)
        }

        override fun getItemCount(): Int = items.size

        override fun onViewRecycled(holder: Holder) {
            holder.bindToken++
            holder.gifRequest?.dispose()
            holder.gifRequest = null
            holder.ssiv.recycle()
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            val token = ++holder.bindToken
            // Cancel any GIF load from the previous item so it cannot paint over this one.
            holder.gifRequest?.dispose()
            holder.gifRequest = null
            holder.ssiv.visibility = View.GONE
            holder.ssiv.recycle()
            holder.img.visibility = View.GONE
            holder.error.visibility = View.GONE
            holder.progress.visibility = View.VISIBLE

            val gd = GestureDetector(
                this@ImageViewerActivity,
                object : GestureDetector.SimpleOnGestureListener() {
                    override fun onDown(e: MotionEvent): Boolean {
                        if (slideshow) stopSlideshow()
                        return true
                    }

                    override fun onDoubleTap(e: MotionEvent): Boolean {
                        if (!holder.ssiv.isReady) return true
                        if (holder.ssiv.scale < holder.ssiv.minScale * 1.6f) {
                            val target = minOf(holder.ssiv.maxScale, holder.ssiv.minScale * 2f)
                            holder.ssiv.animateScaleAndCenter(target, PointF(e.x, e.y))
                                ?.withDuration(200)?.start()
                        } else {
                            holder.ssiv.animateScale(holder.ssiv.minScale)?.withDuration(200)?.start()
                        }
                        return true
                    }

                    override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                        toggleBars()
                        return true
                    }
                }
            )
            holder.ssiv.setOnTouchListener { _, ev ->
                gd.onTouchEvent(ev)
                false
            }
            holder.img.setOnTouchListener { _, ev ->
                gd.onTouchEvent(ev)
                false
            }
            holder.ssiv.setOnImageEventListener(object : SubsamplingScaleImageView.DefaultOnImageEventListener() {
                override fun onReady() {
                    if (holder.bindToken == token) holder.progress.visibility = View.GONE
                }

                override fun onImageLoadError(e: Exception) {
                    // A recycled holder may already show another item; ignore stale errors.
                    if (holder.bindToken == token) showError(holder, item)
                }
            })

            lifecycleScope.launch {
                val ext = ViewerKind.extensionOf(item.name)
                val file = withContext(Dispatchers.IO) { ViewerSource.resolveLocal(this@ImageViewerActivity, item) }
                if (holder.bindToken != token) return@launch
                when {
                    ext == "gif" -> {
                        holder.img.visibility = View.VISIBLE
                        val data: Any = file ?: item.uri
                        // Enqueue on the viewer's own loader (GIF decoder, low-RAM budgets)
                        // explicitly instead of relying on the Coil singleton.
                        holder.gifRequest = ViewerCoil.get(this@ImageViewerActivity).enqueue(
                            ImageRequest.Builder(this@ImageViewerActivity)
                                .data(data)
                                .target(holder.img)
                                .listener(
                                    onSuccess = { _, _ ->
                                        if (holder.bindToken == token) {
                                            holder.progress.visibility = View.GONE
                                        }
                                    },
                                    onError = { _, _ ->
                                        if (holder.bindToken == token) showError(holder, item)
                                    }
                                )
                                .build()
                        )
                    }

                    ext == "svg" -> {
                        val bmp = withContext(Dispatchers.IO) { renderSvg(item, file) }
                        if (holder.bindToken != token) {
                            bmp?.recycle()
                            return@launch
                        }
                        if (bmp != null) {
                            holder.ssiv.visibility = View.VISIBLE
                            holder.ssiv.setImage(ImageSource.bitmap(bmp))
                            holder.progress.visibility = View.GONE
                        } else {
                            showError(holder, item)
                        }
                    }

                    else -> {
                        val ori = withContext(Dispatchers.IO) { readExifOrientation(item, file) }
                        if (holder.bindToken != token) return@launch
                        holder.ssiv.visibility = View.VISIBLE
                        holder.ssiv.setOrientation(ssivOrientation(ori))
                        val source = if (file != null) ImageSource.uri(Uri.fromFile(file)) else ImageSource.uri(item.uri)
                        holder.ssiv.setImage(source)
                    }
                }
            }
        }
    }

    private fun showError(holder: ImagePagerAdapter.Holder, item: ViewerItem) {
        holder.progress.visibility = View.GONE
        holder.ssiv.visibility = View.GONE
        holder.img.visibility = View.GONE
        holder.error.visibility = View.VISIBLE
        holder.error.text = getString(R.string.viewer_image_error)
        holder.error.setOnClickListener { openWith(item) }
    }

    // ---- loading helpers ----

    private fun itemFromIntent(): ViewerItem {
        val uri = intent.getStringExtra(ViewerLauncher.EXTRA_URI)?.let { Uri.parse(it) } ?: Uri.EMPTY
        return ViewerItem(
            uri = uri,
            name = intent.getStringExtra(ViewerLauncher.EXTRA_NAME) ?: "",
            mime = intent.getStringExtra(ViewerLauncher.EXTRA_MIME),
            size = intent.getLongExtra(ViewerLauncher.EXTRA_SIZE, 0L),
            modified = intent.getLongExtra(ViewerLauncher.EXTRA_MODIFIED, 0L),
            zipEntry = intent.getStringExtra(ViewerLauncher.EXTRA_ZIP_ENTRY),
            archiveUri = intent.getStringExtra(ViewerLauncher.EXTRA_ARCHIVE_URI)?.let { Uri.parse(it) },
            filePath = intent.getStringExtra(ViewerLauncher.EXTRA_FILE_PATH)
        )
    }

    private fun openItemStream(item: ViewerItem): InputStream? {
        if (item.isZipEntry) {
            val f = ViewerSource.resolveLocal(this, item) ?: return null
            return runCatching { f.inputStream() }.getOrNull()
        }
        // A recorded file path can be stale or unreadable (moved file, revoked
        // all-files access) while the content URI still opens; fall back to it
        // instead of failing the edit outright.
        item.localFile?.takeIf { it.exists() && it.canRead() }?.let { f ->
            runCatching { f.inputStream() }.getOrNull()?.let { return it }
        }
        return runCatching { contentResolver.openInputStream(item.uri) }.getOrNull()
    }

    private fun renderSvg(item: ViewerItem, file: File?): Bitmap? = runCatching {
        // SVG is XML: reject anything over the per-entry cap instead of reading it all into memory.
        val read = if (file != null) {
            file.inputStream().use { SafeRead.readTextLimited(it, MAX_SVG_BYTES) }
        } else {
            contentResolver.openInputStream(item.uri)?.use { SafeRead.readTextLimited(it, MAX_SVG_BYTES) }
        } ?: return null
        if (read.truncated) return null
        val svg = SVG.getFromString(read.text)
        val w = svg.documentWidth.takeIf { it > 0f } ?: 1024f
        val h = svg.documentHeight.takeIf { it > 0f } ?: 1024f
        val scale = minOf(1f, 2048f / maxOf(w, h))
        val bw = (w * scale).toInt().coerceAtLeast(1)
        val bh = (h * scale).toInt().coerceAtLeast(1)
        svg.setDocumentWidth(bw.toFloat())
        svg.setDocumentHeight(bh.toFloat())
        val pic = svg.renderToPicture(bw, bh)
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawPicture(pic)
        bmp
    }.getOrNull()

    private fun readExifOrientation(item: ViewerItem, file: File?): Int = runCatching {
        val stream: InputStream? = when {
            file != null -> file.inputStream()
            else -> contentResolver.openInputStream(item.uri)
        }
        stream?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    private fun ssivOrientation(ori: Int): Int = when (ori) {
        ExifInterface.ORIENTATION_ROTATE_90 -> SubsamplingScaleImageView.ORIENTATION_90
        ExifInterface.ORIENTATION_ROTATE_180 -> SubsamplingScaleImageView.ORIENTATION_180
        ExifInterface.ORIENTATION_ROTATE_270 -> SubsamplingScaleImageView.ORIENTATION_270
        else -> SubsamplingScaleImageView.ORIENTATION_0
    }

    // ---- chrome ----

    private fun updateChrome() {
        val item = items.getOrNull(index) ?: return
        titleView.text = item.name
        counterView.text = "${index + 1} / ${items.size}"
        val size = if (item.size > 0) FileNames.formatSize(item.size) else ""
        val date = if (item.modified > 0) {
            SimpleDateFormat("yyyy-MM-dd", Locale.KOREA).format(Date(item.modified))
        } else {
            ""
        }
        infoView.text = listOf(size, date).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    private fun toggleBars() {
        barsVisible = !barsVisible
        val v = if (barsVisible) View.VISIBLE else View.GONE
        topBar.visibility = v
        bottomContainer.visibility = v
    }

    private fun buildStrip() {
        strip.removeAllViews()
        if (items.size > 300) return
        ViewerCoil.get(this)
        items.forEachIndexed { i, item ->
            val iv = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(6) }
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(0xFF222222.toInt())
                setOnClickListener { pager.setCurrentItem(i, true) }
            }
            if (!item.isZipEntry) {
                iv.load(
                    ImageRequest.Builder(this)
                        .data(item.uri)
                        .size(96)
                        .build()
                )
            }
            strip.addView(iv)
        }
        highlightStrip(index)
    }

    private fun highlightStrip(pos: Int) {
        for (i in 0 until strip.childCount) {
            strip.getChildAt(i).alpha = if (i == pos) 1f else 0.45f
        }
        val child = strip.getChildAt(pos) ?: return
        stripScroll.post {
            stripScroll.smoothScrollTo(child.left - (stripScroll.width - child.width) / 2, 0)
        }
    }

    // ---- slideshow ----

    private fun toggleSlideshow() {
        if (slideshow) stopSlideshow() else startSlideshow()
    }

    private fun startSlideshow() {
        if (items.size < 2) {
            toast(getString(R.string.viewer_slideshow_single))
            return
        }
        slideshow = true
        scheduleSlide()
        toast(getString(R.string.viewer_slideshow_started))
    }

    private fun stopSlideshow() {
        slideshow = false
        slideRunnable?.let { handler.removeCallbacks(it) }
        slideRunnable = null
    }

    private fun scheduleSlide() {
        slideRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            if (!slideshow) return@Runnable
            pager.setCurrentItem((index + 1) % items.size, true)
        }
        slideRunnable = r
        handler.postDelayed(r, slideshowMs)
    }

    // ---- menus ----

    private fun showMoreMenu() {
        WaveSheet.show(
            activity = this,
            items = listOf(
                ActionItem(
                    getString(if (slideshow) R.string.viewer_slideshow_stop else R.string.viewer_slideshow_start),
                    if (slideshow) R.drawable.ic_pause_filled else R.drawable.ic_play_filled,
                ) { toggleSlideshow() },
                ActionItem(getString(R.string.viewer_exif), R.drawable.ic_info_circle) { showExif() },
                ActionItem(getString(R.string.viewer_compare), R.drawable.ic_compare) { showCompare() },
                ActionItem(getString(R.string.viewer_wallpaper), R.drawable.ic_wallpaper) { setWallpaper() },
                ActionItem(getString(R.string.viewer_open_with), R.drawable.ic_open_in_new) { openWithCurrent() },
            ),
            title = getString(R.string.viewer_more),
            darkMode = true,
        )
    }

    private fun showEditMenu() {
        WaveSheet.show(
            activity = this,
            items = listOf(
                ActionItem(getString(R.string.viewer_edit_rotate_right), R.drawable.ic_rotate_right) {
                    applyEdit { rotate(it, 90f) }
                },
                ActionItem(getString(R.string.viewer_edit_rotate_left), R.drawable.ic_rotate_left) {
                    applyEdit { rotate(it, -90f) }
                },
                ActionItem(getString(R.string.viewer_edit_flip_h), R.drawable.ic_flip) {
                    applyEdit { flip(it, -1f, 1f) }
                },
                ActionItem(getString(R.string.viewer_edit_flip_v), R.drawable.ic_flip) {
                    applyEdit { flip(it, 1f, -1f) }
                },
                ActionItem(getString(R.string.viewer_edit_resize_2048), R.drawable.ic_cat_image) {
                    applyEdit(resizeTo = 2048) { it }
                },
                ActionItem(getString(R.string.viewer_edit_resize_1080), R.drawable.ic_cat_image) {
                    applyEdit(resizeTo = 1080) { it }
                },
                // "용량 줄이기" must actually shrink the file, so it always saves JPEG
                // (a PNG copy would ignore the quality and stay large).
                ActionItem(getString(R.string.viewer_edit_compress), R.drawable.ic_save) {
                    applyEdit(quality = 80, forceJpeg = true) { it }
                },
            ),
            title = getString(R.string.viewer_edit),
            darkMode = true,
        )
    }

    // ---- edits ----

    /**
     * [resizeTo] set: the copy's longest side is scaled to exactly that many pixels.
     * Otherwise (rotate/flip/compress) the decode cap is generous so the copy is not
     * silently shrunk; the memory budget in [decodeForEdit] still bounds the bitmap.
     */
    private fun applyEdit(
        resizeTo: Int? = null,
        quality: Int = 90,
        forceJpeg: Boolean = false,
        transform: (Bitmap) -> Bitmap
    ) {
        val item = items.getOrNull(index) ?: return
        // One edit at a time: a second tap while decoding must not queue a second
        // save picker behind the first.
        if (editInProgress) return
        editInProgress = true
        editProgress.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val bmp = withContext(Dispatchers.IO) { decodeForEdit(item, resizeTo ?: 4096) }
                if (bmp == null) {
                    toast(getString(R.string.viewer_edit_failed))
                    return@launch
                }
                val transformed = withContext(Dispatchers.IO) {
                    runCatching { transform(bmp) }.getOrNull()
                }
                if (transformed == null) {
                    bmp.recycle()
                    toast(getString(R.string.viewer_edit_failed))
                    return@launch
                }
                val out = if (resizeTo != null) {
                    val scaled = withContext(Dispatchers.IO) {
                        runCatching { scaleExact(transformed, resizeTo) }.getOrNull()
                    }
                    if (scaled == null) {
                        transformed.recycle()
                        toast(getString(R.string.viewer_edit_failed))
                        return@launch
                    }
                    scaled
                } else {
                    transformed
                }
                // JPEG has no alpha: composite transparency onto white instead of the
                // black background a raw flatten would produce.
                val finalOut = if (forceJpeg && out.hasAlpha()) {
                    // Flattening allocates a second full-size bitmap; on OOM keep the
                    // original (dark transparency) rather than crashing the edit.
                    withContext(Dispatchers.IO) {
                        runCatching { flattenOnWhite(out) }.getOrNull()
                    } ?: out
                } else {
                    out
                }
                val ext = ViewerKind.extensionOf(item.name)
                val keepPng = !forceJpeg && (ext == "png" || ext == "webp" || ext == "svg")
                val format = if (keepPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                // Persist the finished edit before opening the picker so recreation
                // (rotation, process death behind the picker) cannot lose it.
                val prepared = withContext(Dispatchers.IO) {
                    runCatching {
                        val file = File(
                            cacheDir,
                            PENDING_EDIT_PREFIX + System.currentTimeMillis() +
                                if (keepPng) ".png" else ".jpg"
                        )
                        val written = file.outputStream().use { stream ->
                            finalOut.compress(format, quality, stream)
                        }
                        if (written && file.length() > 0L) file else {
                            file.delete()
                            null
                        }
                    }.getOrNull()
                }
                finalOut.recycle()
                if (prepared == null) {
                    toast(getString(R.string.viewer_edit_failed))
                    return@launch
                }
                // A previous edit that never got saved must not leak its file.
                pendingEditFile?.delete()
                pendingEditFile = prepared
                val base = item.name.substringBeforeLast('.', item.name)
                val suffix = when {
                    resizeTo == 1080 -> "-1080"
                    resizeTo == 2048 -> "-2048"
                    quality == 80 && !keepPng -> "-80"
                    else -> "-edit"
                }
                val fileName = "$base$suffix." + if (keepPng) "png" else "jpg"
                runCatching {
                    if (keepPng) savePngLauncher.launch(fileName) else saveJpegLauncher.launch(fileName)
                }.onFailure {
                    if (pendingEditFile === prepared) pendingEditFile = null
                    prepared.delete()
                    toast(getString(R.string.viewer_edit_failed))
                }
            } finally {
                editInProgress = false
                editProgress.visibility = View.GONE
            }
        }
    }

    /** Scales [src] so its longest side is exactly [maxDim] (never upscales). */
    /** Composites [src] onto a white background, recycling [src]. */
    private fun flattenOnWhite(src: Bitmap): Bitmap {
        val flat = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(flat)
        canvas.drawColor(android.graphics.Color.WHITE)
        canvas.drawBitmap(src, 0f, 0f, null)
        src.recycle()
        return flat
    }

    private fun scaleExact(src: Bitmap, maxDim: Int): Bitmap {
        val (w, h) = ImageSampling.scaledSize(src.width, src.height, maxDim)
        if (w == src.width && h == src.height) return src
        val out = Bitmap.createScaledBitmap(src, w, h, true)
        if (out !== src) src.recycle()
        return out
    }

    private fun rotate(src: Bitmap, degrees: Float): Bitmap {
        val m = Matrix().apply { postRotate(degrees) }
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        if (out !== src) src.recycle()
        return out
    }

    private fun flip(src: Bitmap, sx: Float, sy: Float): Bitmap {
        val m = Matrix().apply { postScale(sx, sy) }
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        if (out !== src) src.recycle()
        return out
    }

    private fun decodeForEdit(item: ViewerItem, maxDim: Int): Bitmap? = runCatching {
        // SVG is displayed through AndroidSVG, not BitmapFactory; edit the same
        // rendering instead of failing every SVG edit.
        if (ViewerKind.extensionOf(item.name) == "svg") {
            val rendered = renderSvg(item, ViewerSource.resolveLocal(this, item))
                ?: return@runCatching null
            return@runCatching if (maxOf(rendered.width, rendered.height) > maxDim) {
                scaleExact(rendered, maxDim)
            } else {
                rendered
            }
        }
        val budget = if (DeviceTier.isLowRamTier(this)) 12L * 1024 * 1024 else 32L * 1024 * 1024
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openItemStream(item)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            // HEIF/AVIF/animated WebP and friends: BitmapFactory cannot read them on
            // every device even though the viewer displays them.
            return@runCatching decodeWithImageDecoder(item, maxDim, budget)
        }
        val sample = ImageSampling.chooseSample(bounds.outWidth, bounds.outHeight, maxDim, budget)
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = openItemStream(item)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: return@runCatching decodeWithImageDecoder(item, maxDim, budget)
        applyExif(bmp, readExifOrientation(item, ViewerSource.resolveLocal(this, item)))
    }.getOrNull()

    /**
     * API 28+ fallback decoder for formats BitmapFactory rejects (HEIF, AVIF, ...).
     *
     * No [applyExif] here, unlike the BitmapFactory path: ImageDecoder already
     * returns display-oriented pixels -- it applies the EXIF orientation for
     * JPEG/WebP and the container irot/imir transform for HEIF/AVIF (whose EXIF
     * Orientation tag, when present, merely repeats that same rotation).
     * Applying the EXIF tag again would rotate portrait photos twice.
     */
    private fun decodeWithImageDecoder(item: ViewerItem, maxDim: Int, budget: Long): Bitmap? {
        if (Build.VERSION.SDK_INT < 28) return null
        return runCatching {
            val local = ViewerSource.resolveLocal(this, item)
                ?.takeIf { it.exists() && it.canRead() }
            val source = if (local != null) {
                ImageDecoder.createSource(local)
            } else if (!item.isZipEntry) {
                ImageDecoder.createSource(contentResolver, item.uri)
            } else {
                return@runCatching null
            }
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val sample = ImageSampling.chooseSample(
                    info.size.width, info.size.height, maxDim, budget
                )
                if (sample > 1) decoder.setTargetSampleSize(sample)
            }
        }.getOrNull()
    }

    private fun applyExif(src: Bitmap, ori: Int): Bitmap {
        val m = Matrix()
        when (ori) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                m.postRotate(90f); m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                m.postRotate(270f); m.postScale(-1f, 1f)
            }
            else -> return src
        }
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        if (out !== src) src.recycle()
        return out
    }

    // ---- dialogs ----

    private fun showInfo() {
        val item = items.getOrNull(index) ?: return
        lifecycleScope.launch {
            val dims = withContext(Dispatchers.IO) {
                runCatching {
                    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    openItemStream(item)?.use { BitmapFactory.decodeStream(it, null, o) }
                    if (o.outWidth > 0) "${o.outWidth} × ${o.outHeight}" else null
                }.getOrNull()
            }
            val lines = mutableListOf(
                "${getString(R.string.viewer_info_name)}: ${item.name}",
                "${getString(R.string.viewer_info_size)}: ${if (item.size > 0) FileNames.formatSize(item.size) else "-"}",
                "${getString(R.string.viewer_info_dimensions)}: ${dims ?: "-"}",
                "${getString(R.string.viewer_info_mime)}: ${item.mime ?: "-"}"
            )
            if (item.modified > 0) {
                lines += "${getString(R.string.viewer_info_modified)}: " +
                    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.KOREA).format(Date(item.modified))
            }
            if (item.isZipEntry) lines += "ZIP: ${item.zipEntry}"
            MaterialAlertDialogBuilder(this@ImageViewerActivity)
                .setTitle(R.string.viewer_info)
                .setMessage(lines.joinToString("\n"))
                .setPositiveButton(R.string.qr_scanner_close, null)
                .show()
        }
    }

    private fun showExif() {
        val item = items.getOrNull(index) ?: return
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) { buildExifText(item) }
            MaterialAlertDialogBuilder(this@ImageViewerActivity)
                .setTitle(R.string.viewer_exif)
                .setMessage(text)
                .setPositiveButton(R.string.qr_scanner_close, null)
                .show()
        }
    }

    private fun buildExifText(item: ViewerItem): String {
        val sb = StringBuilder()
        runCatching {
            val exif = openItemStream(item)?.use { ExifInterface(it) } ?: return@runCatching
            fun add(label: String, v: String?) {
                if (!v.isNullOrBlank()) sb.append(label).append(": ").append(v).append('\n')
            }
            add(getString(R.string.viewer_exif_make), exif.getAttribute(ExifInterface.TAG_MAKE))
            add(getString(R.string.viewer_exif_model), exif.getAttribute(ExifInterface.TAG_MODEL))
            add(
                getString(R.string.viewer_exif_date),
                exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                    ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
            )
            add(getString(R.string.viewer_exif_aperture), exif.getAttribute(ExifInterface.TAG_F_NUMBER))
            add(getString(R.string.viewer_exif_shutter), exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME))
            add(
                getString(R.string.viewer_exif_iso),
                exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)
                    ?: exif.getAttribute(ExifInterface.TAG_ISO_SPEED)
            )
            add(getString(R.string.viewer_exif_focal), exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH))
            val w = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
            val h = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
            if (w > 0 && h > 0) add(getString(R.string.viewer_exif_size), "$w × $h")
            val latLong = exif.latLong
            if (latLong != null) {
                add(
                    getString(R.string.viewer_exif_gps),
                    String.format(Locale.US, "%.5f, %.5f", latLong[0], latLong[1])
                )
            }
        }
        if (sb.isEmpty()) sb.append(getString(R.string.viewer_exif_none))
        return sb.toString().trim()
    }

    private fun showCompare() {
        val current = items.getOrNull(index) ?: return
        val others = items.filterIndexed { i, _ -> i != index }
        if (others.isEmpty()) {
            toast(getString(R.string.viewer_compare_none))
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.viewer_compare_pick)
            .setItems(others.map { it.name }.toTypedArray()) { _, which ->
                showCompareWith(current, others[which])
            }
            .show()
    }

    private fun showCompareWith(a: ViewerItem, b: ViewerItem) {
        ViewerCoil.get(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        listOf(a, b).forEach { item ->
            val iv = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(280), 1f).apply { marginEnd = dp(4) }
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(0xFF111111.toInt())
            }
            if (!item.isZipEntry) {
                iv.load(ImageRequest.Builder(this).data(item.uri).build())
            }
            container.addView(iv)
        }
        MaterialAlertDialogBuilder(this)
            .setView(container)
            .setPositiveButton(R.string.qr_scanner_close, null)
            .show()
    }

    private fun setWallpaper() {
        val item = items.getOrNull(index) ?: return
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) { decodeForEdit(item, 2048) }
            if (bmp == null) {
                toast(getString(R.string.viewer_edit_failed))
                return@launch
            }
            val ok = runCatching {
                val wm = android.app.WallpaperManager.getInstance(this@ImageViewerActivity)
                wm.setBitmap(bmp)
                true
            }.getOrDefault(false)
            toast(if (ok) getString(R.string.viewer_wallpaper_set) else getString(R.string.viewer_wallpaper_failed))
        }
    }

    // ---- share / open ----

    private fun shareUriFor(item: ViewerItem): Uri? = ViewerSource.shareUri(this, item)

    private fun shareCurrent() {
        val item = items.getOrNull(index) ?: return
        val uri = shareUriFor(item)
        if (uri == null) {
            toast(getString(R.string.viewer_share_failed))
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = item.mime ?: "image/*"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(intent, getString(R.string.viewer_share))) }
            .onFailure { toast(getString(R.string.viewer_open_failed)) }
    }

    private fun openWith(item: ViewerItem) {
        val uri = shareUriFor(item)
        if (uri == null) {
            toast(getString(R.string.viewer_open_failed))
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, item.mime ?: "image/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(intent, getString(R.string.viewer_open_with))) }
            .onFailure { toast(getString(R.string.viewer_open_failed)) }
    }

    private fun openWithCurrent() {
        items.getOrNull(index)?.let { openWith(it) }
    }

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        private const val KEY_SLIDE_MS = "slide_ms"
        private const val KEY_PENDING_EDIT = "pending_edit_file"
        private const val PENDING_EDIT_PREFIX = "edit-pending-"
        private const val MAX_SVG_BYTES = 2 * 1024 * 1024
    }
}
