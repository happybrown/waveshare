package com.waveshare.app.ui.viewer

import com.waveshare.app.ui.SystemBarInsets
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.davemorrissey.labs.subscaleview.ImageSource
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.waveshare.app.R
import com.waveshare.app.viewer.ViewerItem
import com.waveshare.app.viewer.ViewerLauncher
import com.waveshare.app.viewer.ViewerSession
import com.waveshare.app.viewer.ViewerSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * PDF viewer built on the framework PdfRenderer (zero-dependency page bitmaps) with pinch zoom,
 * page jump, and text search via PdfBox-Android. Password-protected PDFs are handed off to
 * another app.
 */
class PdfViewerActivity : AppCompatActivity() {

    private lateinit var pager: ViewPager2
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var pageView: TextView
    private lateinit var progress: ProgressBar

    private var items: List<ViewerItem> = emptyList()
    private var index = 0

    private var file: File? = null
    private var renderer: PdfRenderer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var pageCount = 0
    private var page = 0
    private var errorText: String? = null

    /** Serializes PdfRenderer use (render / close) across the UI and IO threads. */
    private val renderLock = Any()

    @Volatile
    private var closed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching { PDFBoxResourceLoader.init(applicationContext) }

        val token = intent.getLongExtra(ViewerLauncher.EXTRA_TOKEN, -1L)
        val startIndex = intent.getIntExtra(ViewerLauncher.EXTRA_INDEX, 0)
        items = ViewerSession.itemsFor(token).ifEmpty { listOf(itemFromIntent()) }
        if (items.isEmpty()) {
            finish()
            return
        }
        index = startIndex.coerceIn(0, items.lastIndex)

        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        setContentView(buildRoot().also { SystemBarInsets.apply(it) })
        openDocument()
    }

    override fun onDestroy() {
        synchronized(renderLock) {
            closed = true
            runCatching { renderer?.close() }
            renderer = null
            runCatching { pfd?.close() }
            pfd = null
        }
        super.onDestroy()
    }

    private fun buildRoot(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF111111.toInt()) }

        pager = ViewPager2(this).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
            offscreenPageLimit = 1
        }
        root.addView(pager)

        progress = ProgressBar(this).apply {
            layoutParams = FrameLayout.LayoutParams(WRAP, WRAP).apply { gravity = Gravity.CENTER }
        }
        root.addView(progress)

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x99000000.toInt())
            setPadding(dp(4), dp(4), dp(8), dp(4))
            layoutParams = FrameLayout.LayoutParams(MATCH, WRAP).apply { gravity = Gravity.TOP }
        }
        topBar.addView(barButton("←", 22f) { finish() })
        titleView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        topBar.addView(titleView, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(4) })
        pageView = TextView(this).apply {
            setTextColor(0xFFB0B0B0.toInt())
            textSize = 12f
        }
        topBar.addView(pageView)
        root.addView(topBar)

        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x99000000.toInt())
            layoutParams = FrameLayout.LayoutParams(MATCH, WRAP).apply { gravity = Gravity.BOTTOM }
        }
        bottomBar.addView(barButton("◀") { goTo(page - 1) })
        bottomBar.addView(barButton("▶") { goTo(page + 1) })
        bottomBar.addView(barButton(getString(R.string.viewer_pdf_goto)) { showGoto() })
        bottomBar.addView(barButton(getString(R.string.viewer_find)) { showSearch() })
        bottomBar.addView(barButton(getString(R.string.viewer_more)) { showMoreMenu() })
        root.addView(bottomBar)

        return root
    }

    private fun barButton(label: String, size: Float = 14f, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = size
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { onClick() }
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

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

    private fun openDocument() {
        val item = items.getOrNull(index) ?: return
        titleView.text = item.name
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val opened = withContext(Dispatchers.IO) { openPdf(item) }
            progress.visibility = View.GONE
            if (closed) {
                if (opened is PdfResult.Ok) closeQuietly(opened.renderer, opened.pfd)
                return@launch
            }
            when (opened) {
                is PdfResult.Ok -> {
                    file = opened.file
                    renderer = opened.renderer
                    pfd = opened.pfd
                    pageCount = opened.pageCount
                    pager.adapter = PdfPagerAdapter()
                    pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                        override fun onPageSelected(position: Int) {
                            page = position
                            pageView.text = "${position + 1} / $pageCount"
                        }
                    })
                    pageView.text = "1 / $pageCount"
                }
                is PdfResult.Error -> showError(opened.message)
                PdfResult.Password -> showError(getString(R.string.viewer_pdf_password))
            }
        }
    }

    private sealed class PdfResult {
        data class Ok(
            val file: File,
            val renderer: PdfRenderer,
            val pfd: ParcelFileDescriptor,
            val pageCount: Int
        ) : PdfResult()
        data class Error(val message: String) : PdfResult()
        object Password : PdfResult()
    }

    private fun closeQuietly(r: PdfRenderer?, d: ParcelFileDescriptor?) {
        runCatching { r?.close() }
        runCatching { d?.close() }
    }

    private fun openPdf(item: ViewerItem): PdfResult {
        val f = ViewerSource.materialize(this, item) ?: return PdfResult.Error(getString(R.string.viewer_open_failed))
        return runCatching {
            val descriptor = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
            val r = try {
                PdfRenderer(descriptor)
            } catch (t: Throwable) {
                runCatching { descriptor.close() }
                throw t
            }
            if (r.pageCount <= 0) {
                closeQuietly(r, descriptor)
                PdfResult.Error(getString(R.string.viewer_pdf_empty))
            } else if (closed) {
                closeQuietly(r, descriptor)
                PdfResult.Error(getString(R.string.viewer_open_failed))
            } else {
                PdfResult.Ok(f, r, descriptor, r.pageCount)
            }
        }.getOrElse { e ->
            if (e is SecurityException) PdfResult.Password
            else PdfResult.Error(getString(R.string.viewer_pdf_error))
        }
    }

    private fun showError(message: String) {
        errorText = message
        progress.visibility = View.GONE
        MaterialAlertDialogBuilder(this)
            .setMessage(message)
            .setPositiveButton(R.string.viewer_open_with) { _, _ -> openWithCurrent() }
            .setNegativeButton(R.string.qr_scanner_close, null)
            .show()
    }

    private fun renderPage(index: Int): Bitmap? {
        return synchronized(renderLock) {
            if (closed) return@synchronized null
            val r = renderer ?: return@synchronized null
            runCatching {
                val p = r.openPage(index)
                try {
                    val scale = 1240f / p.width.coerceAtLeast(1)
                    val w = (p.width * scale).toInt().coerceIn(200, 2000)
                    val h = (p.height * scale).toInt().coerceIn(200, 2800)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(Color.WHITE)
                    p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bmp
                } finally {
                    p.close()
                }
            }.getOrNull()
        }
    }

    private inner class PdfPagerAdapter : RecyclerView.Adapter<PdfPagerAdapter.Holder>() {

        inner class Holder(
            val root: FrameLayout,
            val ssiv: SubsamplingScaleImageView,
            val bar: ProgressBar
        ) : RecyclerView.ViewHolder(root) {
            /** Bumped on every bind so a late render from a recycled holder is discarded. */
            var bindToken: Long = 0L
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val root = FrameLayout(ctx)
            root.layoutParams = ViewGroup.LayoutParams(MATCH, MATCH)
            val ssiv = SubsamplingScaleImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
                setBackgroundColor(0xFF111111.toInt())
                setMinimumScaleType(SubsamplingScaleImageView.SCALE_TYPE_CENTER_INSIDE)
                setDoubleTapZoomScale(2f)
            }
            val bar = ProgressBar(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(WRAP, WRAP).apply { gravity = Gravity.CENTER }
            }
            root.addView(ssiv)
            root.addView(bar)
            return Holder(root, ssiv, bar)
        }

        override fun getItemCount(): Int = pageCount

        override fun onViewRecycled(holder: Holder) {
            holder.bindToken++
            holder.ssiv.recycle()
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val token = ++holder.bindToken
            holder.ssiv.recycle()
            holder.bar.visibility = View.VISIBLE
            lifecycleScope.launch {
                val bmp = withContext(Dispatchers.IO) { renderPage(position) }
                if (holder.bindToken != token) {
                    bmp?.recycle()
                    return@launch
                }
                holder.bar.visibility = View.GONE
                if (bmp != null) {
                    holder.ssiv.setImage(ImageSource.bitmap(bmp))
                }
            }
        }
    }

    private fun goTo(target: Int) {
        if (pageCount <= 0) return
        val p = target.coerceIn(0, pageCount - 1)
        if (p != page) pager.setCurrentItem(p, true)
    }

    private fun showGoto() {
        val input = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.viewer_pdf_goto_title, pageCount))
            .setView(input)
            .setPositiveButton(R.string.viewer_ok) { _, _ ->
                val p = input.text.toString().toIntOrNull() ?: return@setPositiveButton
                goTo(p - 1)
            }
            .setNegativeButton(R.string.qr_scanner_close, null)
            .show()
    }

    private fun showSearch() {
        val input = EditText(this).apply { hint = getString(R.string.viewer_find_hint) }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.viewer_find)
            .setView(input)
            .setPositiveButton(R.string.viewer_find) { _, _ ->
                val q = input.text.toString().trim()
                if (q.isEmpty()) return@setPositiveButton
                search(q)
            }
            .setNegativeButton(R.string.qr_scanner_close, null)
            .show()
    }

    private fun search(q: String) {
        val f = file ?: return
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                runCatching {
                    PDDocument.load(f).use { doc ->
                        val stripper = PDFTextStripper()
                        var hit = -1
                        val from = page + 1
                        for (p in from..doc.numberOfPages) {
                            stripper.startPage = p
                            stripper.endPage = p
                            if (stripper.getText(doc).contains(q, ignoreCase = true)) {
                                hit = p
                                break
                            }
                        }
                        if (hit < 0) {
                            for (p in 1 until from) {
                                stripper.startPage = p
                                stripper.endPage = p
                                if (stripper.getText(doc).contains(q, ignoreCase = true)) {
                                    hit = p
                                    break
                                }
                            }
                        }
                        hit
                    }
                }.getOrNull()
            }
            progress.visibility = View.GONE
            if (found == null) {
                toast(getString(R.string.viewer_pdf_search_failed))
            } else if (found < 0) {
                toast(getString(R.string.viewer_find_none))
            } else {
                goTo(found - 1)
                toast(getString(R.string.viewer_find_found, found))
            }
        }
    }

    private fun showMoreMenu() {
        val popup = PopupMenu(this, bottomBar)
        popup.menu.add(0, 1, 0, getString(R.string.viewer_share))
        popup.menu.add(0, 2, 1, getString(R.string.viewer_open_with))
        popup.setOnMenuItemClickListener { mi ->
            when (mi.itemId) {
                1 -> shareCurrent()
                2 -> openWithCurrent()
            }
            true
        }
        popup.show()
    }

    private fun shareUriFor(item: ViewerItem): Uri? =
        ViewerSource.shareUri(this, item, localFile = file ?: item.localFile)

    private fun shareCurrent() {
        val item = items.getOrNull(index) ?: return
        val uri = shareUriFor(item)
        if (uri == null) {
            toast(getString(R.string.viewer_share_failed))
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(intent, getString(R.string.viewer_share))) }
            .onFailure { toast(getString(R.string.viewer_open_failed)) }
    }

    private fun openWithCurrent() {
        val item = items.getOrNull(index) ?: return
        val uri = shareUriFor(item)
        if (uri == null) {
            toast(getString(R.string.viewer_open_failed))
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/pdf")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(intent, getString(R.string.viewer_open_with))) }
            .onFailure { toast(getString(R.string.viewer_open_failed)) }
    }

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
