package com.waveshare.app.ui.viewer

import com.waveshare.app.ui.ActionItem
import com.waveshare.app.ui.SystemBarInsets
import com.waveshare.app.ui.WaveSheet
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.davemorrissey.labs.subscaleview.ImageSource
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.waveshare.app.R
import com.waveshare.app.util.DeviceTier
import com.waveshare.app.viewer.EpubReader
import com.waveshare.app.viewer.ImageSampling
import com.waveshare.app.viewer.OfficeText
import com.waveshare.app.viewer.ViewerItem
import com.waveshare.app.viewer.ViewerKind
import com.waveshare.app.viewer.ViewerLauncher
import com.waveshare.app.viewer.ViewerSession
import com.waveshare.app.viewer.ViewerSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * EPUB and Office (docx / xlsx / pptx) text viewer: section navigation (EPUB spine chapters,
 * PPTX slides, XLSX sheets), table of contents, font size, theme, share/open.
 *
 * EPUB chapters that contain images render text and images in reading order inside one
 * scrollable column; a text-only chapter (and every Office document) keeps the single clean
 * TextView. Images are read from the EPUB only (no network), downsampled to the screen width
 * with a bounded memory budget, and open in a pinch-zoom dialog when tapped.
 */
class BookViewerActivity : AppCompatActivity() {

    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private lateinit var textView: TextView
    private lateinit var titleView: TextView
    private lateinit var sectionView: TextView
    private lateinit var progress: ProgressBar

    private var items: List<ViewerItem> = emptyList()
    private var index = 0

    private var sections: List<EpubReader.Section> = emptyList()
    private var section = 0
    private var sectionNav: ViewerChrome.NavButtons? = null
    private var bookTitle = ""
    private var loaded = false

    private var fontSize = 16f
    private var theme = 0

    /** Materialized document file of the current item, used to read EPUB image entries. */
    private var bookFile: File? = null

    /** Bumped on every render / destroy so late image loads cannot paint over a new section. */
    private var loadToken = 0L
    private val renderedBitmaps = mutableListOf<Bitmap>()
    private val bodyTextViews = mutableListOf<TextView>()
    private val captionViews = mutableListOf<TextView>()

    private var zoomDialog: AlertDialog? = null
    private var zoomBitmap: Bitmap? = null

    private val prefs by lazy { getSharedPreferences("viewer_text", MODE_PRIVATE) }

    private class ImageSlot(
        val block: EpubReader.Block.Image,
        val view: ImageView,
        val error: TextView
    )

    private class Parsed(
        val title: String,
        val sections: List<EpubReader.Section>,
        val file: File?
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fontSize = prefs.getFloat("font_size", 16f)
        theme = prefs.getInt("theme", 0)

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
        applyTheme()
        load()
    }

    override fun onPause() {
        super.onPause()
        prefs.edit().putFloat("font_size", fontSize).putInt("theme", theme).apply()
        // Don't overwrite a saved reading position with the initial 0 before parsing finishes.
        if (!loaded) return
        val item = items.getOrNull(index) ?: return
        prefs.edit().putInt("pos_" + item.uri + "|" + item.name, section).apply()
    }

    override fun onDestroy() {
        loadToken++
        zoomDialog?.dismiss()
        zoomDialog = null
        // onCreate can finish before the layout exists (empty viewer session).
        if (::content.isInitialized) {
            content.removeAllViews()
            bodyTextViews.clear()
            captionViews.clear()
        }
        recycleBitmaps()
        zoomBitmap?.recycle()
        zoomBitmap = null
        super.onDestroy()
    }

    private fun buildRoot(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val top = ViewerChrome.topBar(this, "") { finish() }
        topBar = top.view
        titleView = top.title
        sectionView = top.addPill()
        root.addView(topBar)

        progress = ProgressBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(WRAP, WRAP).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(24)
            }
        }
        root.addView(progress)

        scroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(MATCH, 0, 1f) }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(28))
        }
        textView = TextView(this).apply {
            textSize = fontSize
            setLineSpacing(0f, 1.3f)
        }
        content.addView(textView, LinearLayout.LayoutParams(MATCH, WRAP))
        scroll.addView(content)
        root.addView(scroll)

        val bottom = ViewerChrome.bottomBar(this)
        bottomBar = bottom.view
        val prev = bottom.icon(R.drawable.ic_chevron_left, getString(R.string.viewer_prev_section)) { changeSection(-1) }
        val next = bottom.icon(R.drawable.ic_chevron_right, getString(R.string.viewer_next_section)) { changeSection(1) }
        sectionNav = ViewerChrome.NavButtons(prev, next)
        sectionNav?.update(false, false)
        bottom.text(getString(R.string.viewer_toc)) { showToc() }
        bottom.text(getString(R.string.viewer_view)) { showViewMenu() }
        bottom.text(getString(R.string.viewer_more)) { showMoreMenu() }
        root.addView(bottomBar)

        return root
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

    private fun themeColors(): Triple<Int, Int, Int> = when (theme) {
        1 -> Triple(0xFF121212.toInt(), 0xFFE5E5E5.toInt(), 0xFF9CA3AF.toInt())
        2 -> Triple(0xFFF7EFD9.toInt(), 0xFF3B2F1E.toInt(), 0xFF7C6A4D.toInt())
        3 -> Triple(Color.BLACK, 0xFFE0E0E0.toInt(), 0xFF9A9A9A.toInt())
        else -> Triple(Color.WHITE, 0xFF0F172A.toInt(), 0xFF64748B.toInt())
    }

    private fun applyTheme() {
        val (bg, fg, muted) = themeColors()
        scroll.setBackgroundColor(bg)
        content.setBackgroundColor(bg)
        styleBodyText(textView, fg)
        bodyTextViews.forEach { styleBodyText(it, fg) }
        captionViews.forEach {
            it.setTextColor(muted)
            it.textSize = (fontSize - 4f).coerceAtLeast(10f)
        }
    }

    private fun styleBodyText(tv: TextView, fg: Int) {
        tv.setBackgroundColor(Color.TRANSPARENT)
        tv.setTextColor(fg)
        tv.textSize = fontSize
        tv.typeface = Typeface.DEFAULT
    }

    private fun load() {
        val item = items.getOrNull(index) ?: return
        titleView.text = item.name
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { parseItem(item) }
            progress.visibility = View.GONE
            if (res == null || res.sections.isEmpty()) {
                loadToken++
                bookFile = null
                content.removeAllViews()
                bodyTextViews.clear()
                captionViews.clear()
                recycleBitmaps()
                textView.text = getString(R.string.viewer_open_failed)
                content.addView(textView, LinearLayout.LayoutParams(MATCH, WRAP))
                applyTheme()
                return@launch
            }
            bookTitle = res.title
            bookFile = res.file
            sections = res.sections
            titleView.text = bookTitle.ifEmpty { item.name }
            val saved = prefs.getInt("pos_" + item.uri + "|" + item.name, 0)
            section = saved.coerceIn(0, sections.lastIndex)
            loaded = true
            render()
        }
    }

    private fun parseItem(item: ViewerItem): Parsed? {
        val file = ViewerSource.materialize(this, item) ?: return null
        val ext = ViewerKind.extensionOf(item.name)
        return if (ext == "epub") {
            val book = EpubReader.parse(file) ?: return null
            Parsed(book.title, book.sections, file)
        } else {
            val text = OfficeText.extract(item.name, file) ?: return null
            Parsed(item.name, listOf(EpubReader.Section(item.name, text)), file)
        }
    }

    private fun recycleBitmaps() {
        for (b in renderedBitmaps) {
            if (!b.isRecycled) b.recycle()
        }
        renderedBitmaps.clear()
    }

    private fun render() {
        val s = sections.getOrNull(section) ?: return
        sectionView.text = "${section + 1} / ${sections.size}"
        sectionNav?.update(section > 0, section < sections.lastIndex)
        val token = ++loadToken
        // Detach the old views before recycling their bitmaps so nothing draws a freed bitmap.
        content.removeAllViews()
        bodyTextViews.clear()
        captionViews.clear()
        recycleBitmaps()

        val hasImages = s.blocks.any { it is EpubReader.Block.Image }
        if (!hasImages) {
            textView.text = s.text
            content.addView(textView, LinearLayout.LayoutParams(MATCH, WRAP))
            applyTheme()
            scroll.scrollTo(0, 0)
            return
        }

        val slots = ArrayList<ImageSlot>()
        for (b in s.blocks) {
            when (b) {
                is EpubReader.Block.Text -> {
                    val tv = TextView(this).apply {
                        text = b.value
                        setLineSpacing(0f, 1.3f)
                    }
                    bodyTextViews.add(tv)
                    content.addView(tv, LinearLayout.LayoutParams(MATCH, WRAP))
                }

                is EpubReader.Block.Image -> {
                    val iv = ImageView(this).apply {
                        adjustViewBounds = true
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        minimumHeight = dp(96)
                        contentDescription = getString(R.string.viewer_epub_image_zoom)
                    }
                    content.addView(
                        iv,
                        LinearLayout.LayoutParams(MATCH, WRAP).apply {
                            topMargin = dp(6)
                            bottomMargin = dp(6)
                        }
                    )
                    if (b.alt.isNotBlank()) {
                        val caption = TextView(this).apply {
                            text = b.alt
                            gravity = Gravity.CENTER
                            setLineSpacing(0f, 1.2f)
                            setPadding(dp(4), 0, dp(4), dp(8))
                        }
                        captionViews.add(caption)
                        content.addView(caption, LinearLayout.LayoutParams(MATCH, WRAP))
                    }
                    val error = TextView(this).apply {
                        text = getString(R.string.viewer_epub_image_unavailable)
                        gravity = Gravity.CENTER
                        setPadding(dp(4), dp(12), dp(4), dp(12))
                        visibility = View.GONE
                    }
                    captionViews.add(error)
                    content.addView(error, LinearLayout.LayoutParams(MATCH, WRAP))
                    slots.add(ImageSlot(b, iv, error))
                }
            }
        }
        applyTheme()
        scroll.scrollTo(0, 0)
        loadChapterImages(token, slots)
    }

    /**
     * Reads and decodes every image of the current chapter off the main thread, within a
     * per-chapter memory budget, then attaches the bitmaps only if this render is still the
     * latest one ([loadToken]) and the activity is alive.
     */
    private fun loadChapterImages(token: Long, slots: List<ImageSlot>) {
        val file = bookFile ?: return
        if (slots.isEmpty()) return
        val paths = slots.map { it.block.entryPath }.distinct()
        val lowRam = DeviceTier.isLowRamTier(this)
        val maxDim = if (lowRam) 1080 else 1440
        val chapterBudget = if (lowRam) 8L * 1024 * 1024 else 24L * 1024 * 1024
        lifecycleScope.launch {
            val decoded = withContext(Dispatchers.IO) {
                val result = HashMap<String, Bitmap>()
                var remaining = chapterBudget
                // Total decompressed-bytes budget for the chapter, counting images
                // that fail to decode too: 64 entries of 8MB that all fail used to
                // decompress ~512MB for nothing.
                var decompressedLeft = if (lowRam) 32L * 1024 * 1024 else 64L * 1024 * 1024
                // One image at a time: bytes are released after each decode instead of
                // holding every entry of the chapter in memory at once.
                for (p in paths) {
                    if (remaining < MIN_IMAGE_BUDGET || decompressedLeft <= 0L) break
                    val cap = minOf(EpubReader.MAX_IMAGE_BYTES.toLong(), decompressedLeft).toInt()
                    val bytes = EpubReader.readImageBytes(file, p, cap)
                        ?: continue
                    decompressedLeft -= bytes.size.toLong()
                    val budget = remaining.coerceAtMost(MAX_IMAGE_BUDGET)
                    val bmp = decodeImage(bytes, maxDim, budget) ?: continue
                    result[p] = bmp
                    remaining -= bmp.byteCount.toLong()
                }
                result
            }
            if (token != loadToken || isFinishing || isDestroyed) {
                decoded.values.forEach { if (!it.isRecycled) it.recycle() }
                return@launch
            }
            for (slot in slots) {
                val bmp = decoded[slot.block.entryPath]
                if (bmp == null) {
                    slot.view.minimumHeight = 0
                    slot.view.visibility = View.GONE
                    slot.error.visibility = View.VISIBLE
                    continue
                }
                renderedBitmaps.add(bmp)
                slot.view.minimumHeight = 0
                slot.view.setImageBitmap(bmp)
                slot.view.setOnClickListener { openZoom(slot.block) }
            }
        }
    }

    /** Decodes [bytes] with power-of-two subsampling bounded by [maxDim] and a pixel budget. */
    private fun decodeImage(bytes: ByteArray, maxDim: Int, budgetBytes: Long): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = ImageSampling.chooseSample(bounds.outWidth, bounds.outHeight, maxDim, budgetBytes)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }.getOrNull()
    }

    /** Opens a higher-resolution copy of the tapped image in a pinch-zoom dialog. */
    private fun openZoom(block: EpubReader.Block.Image) {
        val file = bookFile ?: return
        val token = loadToken
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                val bytes = EpubReader.readImageBytes(file, block.entryPath, EpubReader.MAX_IMAGE_BYTES)
                    ?: return@withContext null
                decodeImage(bytes, ZOOM_MAX_DIM, ZOOM_BUDGET)
            }
            if (isFinishing || isDestroyed || token != loadToken) {
                bmp?.recycle()
                return@launch
            }
            if (bmp == null) {
                toast(getString(R.string.viewer_epub_image_unavailable))
                return@launch
            }
            showZoomDialog(bmp, block.alt)
        }
    }

    private fun showZoomDialog(bmp: Bitmap, alt: String) {
        // Dismissing the previous dialog recycles its own bitmap via the dismiss listener.
        zoomDialog?.dismiss()
        zoomDialog = null
        zoomBitmap = bmp

        val zoomView = SubsamplingScaleImageView(this).apply {
            setBackgroundColor(Color.BLACK)
            setMinimumScaleType(SubsamplingScaleImageView.SCALE_TYPE_CENTER_INSIDE)
            setDoubleTapZoomScale(2f)
            setImage(ImageSource.bitmap(bmp))
        }
        val height = (resources.displayMetrics.heightPixels * 0.68f).toInt().coerceAtLeast(dp(240))
        val container = FrameLayout(this).apply {
            setPadding(dp(8), dp(8), dp(8), dp(8))
            addView(zoomView, FrameLayout.LayoutParams(MATCH, height))
        }
        val builder = MaterialAlertDialogBuilder(this)
            .setView(container)
            .setPositiveButton(R.string.qr_scanner_close, null)
        if (alt.isNotBlank()) builder.setTitle(alt)
        val dialog = builder.create()
        dialog.setOnDismissListener {
            zoomView.recycle()
            if (zoomBitmap === bmp) zoomBitmap = null
            if (!bmp.isRecycled) bmp.recycle()
            if (zoomDialog === dialog) zoomDialog = null
        }
        zoomDialog = dialog
        dialog.show()
    }

    private fun changeSection(delta: Int) {
        // Sections are empty while parsing or after a failed parse; ◀/▶ must not crash then.
        if (sections.isEmpty()) return
        val next = (section + delta).coerceIn(0, sections.lastIndex)
        if (next == section) return
        section = next
        render()
    }

    private fun showToc() {
        if (sections.isEmpty()) return
        val labels = sections.mapIndexed { i, s -> "${i + 1}. ${s.title}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.viewer_toc)
            .setItems(labels) { _, which ->
                section = which
                render()
            }
            .show()
    }

    private fun showViewMenu() {
        WaveSheet.show(
            activity = this,
            items = listOf(
                ActionItem(getString(R.string.viewer_font_bigger), R.drawable.ic_format_size) {
                    fontSize = (fontSize + 2f).coerceAtMost(28f)
                    applyTheme()
                },
                ActionItem(getString(R.string.viewer_font_smaller), R.drawable.ic_format_size) {
                    fontSize = (fontSize - 2f).coerceAtLeast(10f)
                    applyTheme()
                },
                ActionItem(getString(R.string.viewer_theme_next), R.drawable.ic_theme) {
                    theme = (theme + 1) % 4
                    applyTheme()
                },
            ),
            title = getString(R.string.viewer_view),
            darkMode = true,
        )
    }

    private fun showMoreMenu() {
        WaveSheet.show(
            activity = this,
            items = listOf(
                ActionItem(getString(R.string.viewer_share), R.drawable.ic_share) { shareCurrent() },
                ActionItem(getString(R.string.viewer_open_with), R.drawable.ic_open_in_new) { openWithCurrent() },
            ),
            title = getString(R.string.viewer_more),
            darkMode = true,
        )
    }

    private fun shareUriFor(item: ViewerItem): Uri? = ViewerSource.shareUri(this, item)

    private fun shareCurrent() {
        val item = items.getOrNull(index) ?: return
        val uri = shareUriFor(item)
        if (uri == null) {
            toast(getString(R.string.viewer_share_failed))
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = item.mime ?: "application/octet-stream"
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
            setDataAndType(uri, item.mime ?: "application/octet-stream")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(intent, getString(R.string.viewer_open_with))) }
            .onFailure { toast(getString(R.string.viewer_open_failed)) }
    }

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        /** Longest side an inline illustration is decoded to (phone/Tab A6 friendly). */
        private const val ZOOM_MAX_DIM = 2560
        private const val ZOOM_BUDGET = 24L * 1024 * 1024
        private const val MIN_IMAGE_BUDGET = 2L * 1024 * 1024
        private const val MAX_IMAGE_BUDGET = 12L * 1024 * 1024
    }
}
