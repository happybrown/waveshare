package com.waveshare.app.ui.viewer

import com.waveshare.app.ui.SystemBarInsets
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.waveshare.app.R
import com.waveshare.app.viewer.EpubReader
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
 */
class BookViewerActivity : AppCompatActivity() {

    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var textView: TextView
    private lateinit var titleView: TextView
    private lateinit var sectionView: TextView
    private lateinit var progress: ProgressBar

    private var items: List<ViewerItem> = emptyList()
    private var index = 0

    private var sections: List<EpubReader.Section> = emptyList()
    private var section = 0
    private var bookTitle = ""
    private var loaded = false

    private var fontSize = 16f
    private var theme = 0

    private val prefs by lazy { getSharedPreferences("viewer_text", MODE_PRIVATE) }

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

    private fun buildRoot(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF1A1A1A.toInt())
            setPadding(dp(4), dp(4), dp(8), dp(4))
        }
        topBar.addView(barButton("←", 22f) { finish() })
        titleView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        topBar.addView(titleView, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(4) })
        sectionView = TextView(this).apply {
            setTextColor(0xFFB0B0B0.toInt())
            textSize = 12f
        }
        topBar.addView(sectionView)
        root.addView(topBar)

        progress = ProgressBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(WRAP, WRAP).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(24)
            }
        }
        root.addView(progress)

        scroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(MATCH, 0, 1f) }
        textView = TextView(this).apply {
            setPadding(dp(14), dp(14), dp(14), dp(28))
            textSize = fontSize
            setLineSpacing(0f, 1.3f)
        }
        scroll.addView(textView)
        root.addView(scroll)

        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF1A1A1A.toInt())
        }
        bottomBar.addView(barButton("◀") { changeSection(-1) })
        bottomBar.addView(barButton("▶") { changeSection(1) })
        bottomBar.addView(barButton(getString(R.string.viewer_toc)) { showToc() })
        bottomBar.addView(barButton(getString(R.string.viewer_view)) { showViewMenu() })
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

    private fun applyTheme() {
        val bg: Int
        val fg: Int
        when (theme) {
            1 -> { bg = 0xFF121212.toInt(); fg = 0xFFE5E5E5.toInt() }
            2 -> { bg = 0xFFF7EFD9.toInt(); fg = 0xFF3B2F1E.toInt() }
            3 -> { bg = Color.BLACK; fg = 0xFFE0E0E0.toInt() }
            else -> { bg = Color.WHITE; fg = 0xFF0F172A.toInt() }
        }
        scroll.setBackgroundColor(bg)
        textView.setBackgroundColor(bg)
        textView.setTextColor(fg)
        textView.textSize = fontSize
        textView.typeface = Typeface.DEFAULT
    }

    private fun load() {
        val item = items.getOrNull(index) ?: return
        titleView.text = item.name
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { parseItem(item) }
            progress.visibility = View.GONE
            if (res == null || res.second.isEmpty()) {
                textView.text = getString(R.string.viewer_open_failed)
                return@launch
            }
            bookTitle = res.first
            sections = res.second
            titleView.text = bookTitle.ifEmpty { item.name }
            val saved = prefs.getInt("pos_" + item.uri + "|" + item.name, 0)
            section = saved.coerceIn(0, sections.lastIndex)
            loaded = true
            render()
        }
    }

    private fun parseItem(item: ViewerItem): Pair<String, List<EpubReader.Section>>? {
        val file = ViewerSource.materialize(this, item) ?: return null
        val ext = ViewerKind.extensionOf(item.name)
        return if (ext == "epub") {
            val book = EpubReader.parse(file) ?: return null
            book.title to book.sections
        } else {
            val text = OfficeText.extract(item.name, file) ?: return null
            item.name to listOf(EpubReader.Section(item.name, text))
        }
    }

    private fun render() {
        val s = sections.getOrNull(section) ?: return
        sectionView.text = "${section + 1} / ${sections.size}"
        textView.text = s.text
        scroll.scrollTo(0, 0)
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
        val popup = PopupMenu(this, bottomBar)
        popup.menu.add(0, 1, 0, getString(R.string.viewer_font_bigger))
        popup.menu.add(0, 2, 1, getString(R.string.viewer_font_smaller))
        popup.menu.add(0, 3, 2, getString(R.string.viewer_theme_next))
        popup.setOnMenuItemClickListener { mi ->
            when (mi.itemId) {
                1 -> { fontSize = (fontSize + 2f).coerceAtMost(28f); applyTheme() }
                2 -> { fontSize = (fontSize - 2f).coerceAtLeast(10f); applyTheme() }
                3 -> { theme = (theme + 1) % 4; applyTheme() }
            }
            true
        }
        popup.show()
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
    }
}
