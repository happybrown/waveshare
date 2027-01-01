package com.waveshare.app.ui.viewer

import com.waveshare.app.ui.ActionItem
import com.waveshare.app.ui.SystemBarInsets
import com.waveshare.app.ui.WaveSheet
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.print.PrintManager
import android.speech.tts.TextToSpeech
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.text.HtmlCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.waveshare.app.R
import com.waveshare.app.util.FileNames
import com.waveshare.app.viewer.TextChunker
import com.waveshare.app.viewer.ViewerItem
import com.waveshare.app.viewer.ViewerKind
import com.waveshare.app.viewer.ViewerLauncher
import com.waveshare.app.viewer.ViewerSession
import com.waveshare.app.viewer.ViewerSource
import io.noties.markwon.Markwon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.Locale

/**
 * Text viewer: encoding switch (auto / manual), paging over big files, find with highlight,
 * font size/typeface, four themes, line numbers, Markdown/HTML/JSON/CSV modes, TTS, auto
 * scroll, resume position, bookmarks, stats, copy, print and share.
 */
class TextViewerActivity : AppCompatActivity() {

    private lateinit var root: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var textView: TextView
    private lateinit var titleView: TextView
    private lateinit var pageView: TextView
    private lateinit var progress: ProgressBar

    private var items: List<ViewerItem> = emptyList()
    private var index = 0

    private var rawBytes: ByteArray? = null
    private var loaded = false
    private var truncated = false
    private var charsetName: String? = null
    private var text = ""
    private var page = 0
    private var pageCount = 1
    private var pageNav: ViewerChrome.NavButtons? = null
    private var query = ""

    private var fontSize = 16f
    private var mono = false
    private var serif = false
    private var theme = 0
    private var showLineNumbers = false
    private var renderMarkdown = false
    private var renderHtml = false
    private var prettyJson = false

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speaking = false

    private var autoScroll = false
    private val handler = Handler(Looper.getMainLooper())
    private var autoRunnable: Runnable? = null

    private val prefs by lazy { getSharedPreferences("viewer_text", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loadPrefs()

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

        tts = TextToSpeech(this) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) runCatching { tts?.language = Locale.KOREAN }
        }

        load()
    }

    override fun onPause() {
        super.onPause()
        stopAutoScroll()
        if (speaking) {
            tts?.stop()
            speaking = false
        }
        savePosition()
    }

    override fun onDestroy() {
        stopAutoScroll()
        tts?.shutdown()
        tts = null
        super.onDestroy()
    }

    // ---- prefs ----

    private fun loadPrefs() {
        fontSize = prefs.getFloat("font_size", 16f)
        mono = prefs.getBoolean("mono", false)
        serif = prefs.getBoolean("serif", false)
        theme = prefs.getInt("theme", 0)
        showLineNumbers = prefs.getBoolean("line_numbers", false)
    }

    private fun savePrefs() {
        prefs.edit()
            .putFloat("font_size", fontSize)
            .putBoolean("mono", mono)
            .putBoolean("serif", serif)
            .putInt("theme", theme)
            .putBoolean("line_numbers", showLineNumbers)
            .apply()
    }

    // ---- layout ----

    private fun buildRoot(): View {
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val top = ViewerChrome.topBar(this, "") { finish() }
        topBar = top.view
        titleView = top.title
        pageView = top.addPill()
        root.addView(topBar)

        progress = ProgressBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(WRAP, WRAP).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(24)
            }
        }
        root.addView(progress)

        scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH, 0, 1f)
            isFillViewport = true
            setOnTouchListener { _, e ->
                if (e.action == android.view.MotionEvent.ACTION_DOWN && autoScroll) stopAutoScroll()
                false
            }
        }
        textView = TextView(this).apply {
            setPadding(dp(12), dp(12), dp(12), dp(24))
            setTextIsSelectable(true)
            textSize = fontSize
            setLineSpacing(0f, 1.25f)
        }
        scroll.addView(textView)
        root.addView(scroll)

        val bottom = ViewerChrome.bottomBar(this)
        bottomBar = bottom.view
        val prev = bottom.icon(R.drawable.ic_chevron_left, getString(R.string.viewer_prev_page)) { changePage(-1) }
        val next = bottom.icon(R.drawable.ic_chevron_right, getString(R.string.viewer_next_page)) { changePage(1) }
        pageNav = ViewerChrome.NavButtons(prev, next)
        pageNav?.update(false, false)
        bottom.text(getString(R.string.viewer_find)) { showFind() }
        bottom.text(getString(R.string.viewer_view)) { showViewMenu() }
        bottom.text(getString(R.string.viewer_more)) { showMoreMenu() }
        root.addView(bottomBar)

        return root
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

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
        textView.typeface = when {
            mono -> Typeface.MONOSPACE
            serif -> Typeface.SERIF
            else -> Typeface.DEFAULT
        }
        textView.setLineSpacing(0f, 1.25f)
    }

    // ---- loading ----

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
        item.localFile?.let { f -> return runCatching { f.inputStream() }.getOrNull() }
        if (item.isZipEntry) {
            val f = ViewerSource.resolveLocal(this, item) ?: return null
            return runCatching { f.inputStream() }.getOrNull()
        }
        return runCatching { contentResolver.openInputStream(item.uri) }.getOrNull()
    }

    private fun readBytes(item: ViewerItem): Pair<ByteArray, Boolean>? {
        val stream = openItemStream(item) ?: return null
        return runCatching {
            stream.use { s ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                var total = 0
                var cut = false
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) break
                    val allow = TextChunker.MAX_BYTES - total
                    if (allow <= 0) {
                        cut = true
                        break
                    }
                    if (n > allow) {
                        out.write(buf, 0, allow)
                        total += allow
                        cut = true
                        break
                    }
                    out.write(buf, 0, n)
                    total += n
                }
                out.toByteArray() to cut
            }
        }.getOrNull()
    }

    private fun applyFormatDefaults(item: ViewerItem) {
        val ext = ViewerKind.extensionOf(item.name)
        renderMarkdown = ext == "md"
        renderHtml = ext == "html" || ext == "htm"
        prettyJson = ext == "json"
    }

    private fun load() {
        val item = items.getOrNull(index) ?: return
        applyFormatDefaults(item)
        titleView.text = item.name
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { readBytes(item) }
            progress.visibility = View.GONE
            if (res == null) {
                textView.text = getString(R.string.viewer_open_failed)
                return@launch
            }
            rawBytes = res.first
            truncated = res.second
            decodeAndRender()
            restorePosition(item)
            loaded = true
        }
    }

    private fun decodeAndRender() {
        val bytes = rawBytes ?: return
        val d = TextChunker.decodeWith(bytes, charsetName, truncated)
        text = d.text
        pageCount = TextChunker.pageCount(text.length)
        if (page >= pageCount) page = pageCount - 1
        renderPage()
    }

    private fun renderPage() {
        pageView.text = "${page + 1} / $pageCount"
        pageNav?.update(page > 0, page < pageCount - 1)
        scroll.scrollTo(0, 0)

        val pageText = TextChunker.page(text, page)
        val plain = query.isNotEmpty() || showLineNumbers
        when {
            !plain && renderHtml -> {
                textView.text = HtmlCompat.fromHtml(pageText, HtmlCompat.FROM_HTML_MODE_LEGACY)
            }
            !plain && renderMarkdown -> {
                Markwon.create(this).setMarkdown(textView, pageText)
            }
            !plain && prettyJson -> {
                textView.text = prettyJsonOrRaw(pageText)
            }
            else -> {
                val body = if (showLineNumbers) {
                    TextChunker.lineNumbers(pageText, page * TextChunker.PAGE_CHARS)
                } else {
                    pageText
                }
                textView.text = highlight(body, query)
            }
        }
        if (truncated && page == pageCount - 1) {
            pageView.text = "${page + 1} / $pageCount · ${getString(R.string.viewer_text_truncated)}"
        }
    }

    private fun highlight(src: String, q: String): CharSequence {
        if (q.isEmpty()) return src
        val sp = SpannableString(src)
        var i = src.indexOf(q, ignoreCase = true)
        var guard = 0
        while (i >= 0 && guard < 300) {
            sp.setSpan(
                BackgroundColorSpan(0xFFFFEB3B.toInt()),
                i,
                i + q.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            i = src.indexOf(q, i + q.length, ignoreCase = true)
            guard++
        }
        return sp
    }

    private fun prettyJsonOrRaw(src: String): String = runCatching {
        val t = src.trim()
        when {
            t.startsWith("{") -> org.json.JSONObject(t).toString(2)
            t.startsWith("[") -> org.json.JSONArray(t).toString(2)
            else -> src
        }
    }.getOrDefault(src)

    // ---- position / bookmarks ----

    private fun posKey(item: ViewerItem): String = "pos_" + item.uri + "|" + item.name

    private fun savePosition() {
        // Don't overwrite a saved reading position with the initial 0 before loading finishes.
        if (!loaded) return
        val item = items.getOrNull(index) ?: return
        prefs.edit().putInt(posKey(item), page).apply()
    }

    private fun restorePosition(item: ViewerItem) {
        val saved = prefs.getInt(posKey(item), 0)
        if (saved > 0 && saved < pageCount) {
            page = saved
            renderPage()
        }
    }

    private fun addBookmark() {
        val item = items.getOrNull(index) ?: return
        val entry = "${item.name}|${page}"
        val set = prefs.getStringSet("bookmarks", emptySet())?.toMutableSet() ?: mutableSetOf()
        set.add(entry)
        prefs.edit().putStringSet("bookmarks", set).apply()
        toast(getString(R.string.viewer_bookmark_added))
    }

    private fun showBookmarks() {
        val set = prefs.getStringSet("bookmarks", emptySet())?.sorted().orEmpty()
        if (set.isEmpty()) {
            toast(getString(R.string.viewer_bookmark_none))
            return
        }
        val labels = set.map { it.replace("|", " · ") + "p" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.viewer_bookmarks)
            .setItems(labels) { _, which ->
                val parts = set[which].split("|")
                val targetName = parts.getOrNull(0)
                val targetPage = parts.getOrNull(1)?.toIntOrNull() ?: 0
                if (targetName == items.getOrNull(index)?.name) {
                    page = targetPage.coerceIn(0, pageCount - 1)
                    renderPage()
                } else {
                    toast(getString(R.string.viewer_bookmark_other_file))
                }
            }
            .show()
    }

    // ---- page nav / find ----

    private fun changePage(delta: Int) {
        val next = (page + delta).coerceIn(0, pageCount - 1)
        if (next == page) return
        page = next
        renderPage()
        savePosition()
    }

    private fun showFind() {
        val input = EditText(this).apply {
            hint = getString(R.string.viewer_find_hint)
            setText(query)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.viewer_find)
            .setView(input)
            .setPositiveButton(R.string.viewer_find) { _, _ ->
                val q = input.text.toString()
                if (q.isEmpty()) return@setPositiveButton
                val pos = text.indexOf(q, ignoreCase = true)
                if (pos < 0) {
                    toast(getString(R.string.viewer_find_none))
                    return@setPositiveButton
                }
                query = q
                page = TextChunker.pageOf(pos)
                renderPage()
                toast(getString(R.string.viewer_find_found, page + 1))
            }
            .setNeutralButton(R.string.viewer_find_clear) { _, _ ->
                query = ""
                renderPage()
            }
            .setNegativeButton(R.string.qr_scanner_close, null)
            .show()
    }

    private fun showGotoPage() {
        val input = EditText(this).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.viewer_goto_page, pageCount))
            .setView(input)
            .setPositiveButton(R.string.viewer_ok) { _, _ ->
                val p = input.text.toString().toIntOrNull() ?: return@setPositiveButton
                page = (p - 1).coerceIn(0, pageCount - 1)
                renderPage()
            }
            .setNegativeButton(R.string.qr_scanner_close, null)
            .show()
    }

    // ---- menus ----

    private fun showViewMenu() {
        val item = items.getOrNull(index)
        val ext = item?.let { ViewerKind.extensionOf(it.name) } ?: ""
        val items = mutableListOf(
            ActionItem(getString(R.string.viewer_font_bigger), R.drawable.ic_format_size) {
                fontSize = (fontSize + 2f).coerceAtMost(28f)
                applyTheme()
                savePrefs()
            },
            ActionItem(getString(R.string.viewer_font_smaller), R.drawable.ic_format_size) {
                fontSize = (fontSize - 2f).coerceAtLeast(10f)
                applyTheme()
                savePrefs()
            },
            ActionItem(getString(if (mono) R.string.viewer_font_mono_off else R.string.viewer_font_mono), R.drawable.ic_format_size) {
                mono = !mono
                serif = false
                applyTheme()
                savePrefs()
            },
            ActionItem(getString(if (serif) R.string.viewer_font_serif_off else R.string.viewer_font_serif), R.drawable.ic_format_size) {
                serif = !serif
                mono = false
                applyTheme()
                savePrefs()
            },
            ActionItem(getString(R.string.viewer_theme_next), R.drawable.ic_theme) {
                theme = (theme + 1) % 4
                applyTheme()
                savePrefs()
            },
            ActionItem(getString(if (showLineNumbers) R.string.viewer_line_numbers_off else R.string.viewer_line_numbers), R.drawable.ic_list) {
                showLineNumbers = !showLineNumbers
                savePrefs()
                renderPage()
            },
            ActionItem(getString(R.string.viewer_encoding), R.drawable.ic_cat_doc) { showEncodingDialog() },
            ActionItem(getString(R.string.viewer_goto_page_short), R.drawable.ic_chevron_right) { showGotoPage() },
            ActionItem(
                getString(if (speaking) R.string.viewer_tts_stop else R.string.viewer_tts_start),
                if (speaking) R.drawable.ic_pause_filled else R.drawable.ic_play_filled,
            ) { toggleTts() },
            ActionItem(
                getString(if (autoScroll) R.string.viewer_autoscroll_stop else R.string.viewer_autoscroll_start),
                if (autoScroll) R.drawable.ic_pause_filled else R.drawable.ic_arrow_downward,
            ) { toggleAutoScroll() },
            ActionItem(getString(R.string.viewer_bookmark_add), R.drawable.ic_bookmark) { addBookmark() },
            ActionItem(getString(R.string.viewer_bookmarks), R.drawable.ic_bookmark) { showBookmarks() },
            ActionItem(getString(R.string.viewer_stats), R.drawable.ic_info_circle) { showStats() },
        )
        if (ext == "csv" || ext == "tsv") {
            items += ActionItem(getString(R.string.viewer_csv_table), R.drawable.ic_grid) { showCsvTable() }
        }
        if (ext == "md") {
            items += ActionItem(
                getString(if (renderMarkdown) R.string.viewer_markdown_off else R.string.viewer_markdown_on),
                R.drawable.ic_cat_doc,
            ) {
                renderMarkdown = !renderMarkdown
                renderPage()
            }
        }
        if (ext == "html" || ext == "htm") {
            items += ActionItem(
                getString(if (renderHtml) R.string.viewer_html_off else R.string.viewer_html_on),
                R.drawable.ic_cat_doc,
            ) {
                renderHtml = !renderHtml
                renderPage()
            }
        }
        if (ext == "json") {
            items += ActionItem(
                getString(if (prettyJson) R.string.viewer_json_off else R.string.viewer_json_on),
                R.drawable.ic_cat_doc,
            ) {
                prettyJson = !prettyJson
                renderPage()
            }
        }
        WaveSheet.show(
            activity = this,
            items = items,
            title = getString(R.string.viewer_view),
            darkMode = true,
        )
    }

    private fun showMoreMenu() {
        WaveSheet.show(
            activity = this,
            items = listOf(
                ActionItem(getString(R.string.viewer_copy_all), R.drawable.ic_copy) { copyAll() },
                ActionItem(getString(R.string.viewer_share), R.drawable.ic_share) { shareCurrent() },
                ActionItem(getString(R.string.viewer_open_with), R.drawable.ic_open_in_new) { openWithCurrent() },
                ActionItem(getString(R.string.viewer_print), R.drawable.ic_print) { printPage() },
            ),
            title = getString(R.string.viewer_more),
            darkMode = true,
        )
    }

    private fun showEncodingDialog() {
        val options = listOf(getString(R.string.viewer_encoding_auto)) + TextChunker.CHARSETS
        val current = if (charsetName == null) 0 else TextChunker.CHARSETS.indexOf(charsetName) + 1
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.viewer_encoding)
            .setSingleChoiceItems(options.toTypedArray(), current.coerceAtLeast(0)) { d, which ->
                charsetName = if (which == 0) null else TextChunker.CHARSETS[which - 1]
                d.dismiss()
                page = 0
                decodeAndRender()
            }
            .setNegativeButton(R.string.qr_scanner_close, null)
            .show()
    }

    private fun showStats() {
        val item = items.getOrNull(index) ?: return
        val st = TextChunker.stats(text)
        val lines = listOf(
            "${getString(R.string.viewer_info_name)}: ${item.name}",
            "${getString(R.string.viewer_info_size)}: ${FileNames.formatSize(item.size.coerceAtLeast(0))}",
            "${getString(R.string.viewer_stats_chars)}: ${st.chars}",
            "${getString(R.string.viewer_stats_words)}: ${st.words}",
            "${getString(R.string.viewer_stats_lines)}: ${st.lines}",
            "${getString(R.string.viewer_encoding)}: ${charsetName ?: "auto"}",
            "${getString(R.string.viewer_stats_pages)}: $pageCount"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.viewer_stats)
            .setMessage(lines.joinToString("\n"))
            .setPositiveButton(R.string.qr_scanner_close, null)
            .show()
    }

    // ---- CSV table ----

    private fun showCsvTable() {
        val src = TextChunker.page(text, page)
        val ext = items.getOrNull(index)?.let { ViewerKind.extensionOf(it.name) } ?: ""
        val sep = if (ext == "tsv") '\t' else ','
        val rows = src.lines().filter { it.isNotEmpty() }.take(200).map { it.split(sep).take(12) }
        if (rows.isEmpty()) {
            toast(getString(R.string.viewer_open_failed))
            return
        }
        val cols = rows.maxOf { it.size }
        val table = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rows.forEachIndexed { r, cells ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until cols) {
                val cell = TextView(this).apply {
                    text = cells.getOrElse(c) { "" }
                    textSize = 13f
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    maxWidth = dp(220)
                    setBackgroundColor(if (r == 0) 0xFFE8EEF7.toInt() else Color.TRANSPARENT)
                    setTextColor(0xFF0F172A.toInt())
                }
                row.addView(cell)
            }
            table.addView(row)
        }
        val hScroll = HorizontalScrollView(this).apply { addView(table) }
        val vScroll = ScrollView(this).apply { addView(hScroll) }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.viewer_csv_table)
            .setView(vScroll)
            .setPositiveButton(R.string.qr_scanner_close, null)
            .show()
    }

    // ---- TTS ----

    private fun toggleTts() {
        if (speaking) {
            tts?.stop()
            speaking = false
            return
        }
        if (!ttsReady) {
            toast(getString(R.string.viewer_tts_unavailable))
            return
        }
        val body = TextChunker.page(text, page).take(4000)
        if (body.isEmpty()) return
        speaking = true
        tts?.speak(body, TextToSpeech.QUEUE_FLUSH, null, "viewer")
    }

    // ---- auto scroll ----

    private fun toggleAutoScroll() {
        if (autoScroll) stopAutoScroll() else startAutoScroll()
    }

    private fun startAutoScroll() {
        autoScroll = true
        val r = object : Runnable {
            override fun run() {
                if (!autoScroll) return
                val child = scroll.getChildAt(0)
                val max = child?.height ?: 0
                if (scroll.scrollY + scroll.height >= max - 4) {
                    stopAutoScroll()
                    return
                }
                scroll.scrollBy(0, 2)
                handler.postDelayed(this, 40)
            }
        }
        autoRunnable = r
        handler.postDelayed(r, 40)
    }

    private fun stopAutoScroll() {
        autoScroll = false
        autoRunnable?.let { handler.removeCallbacks(it) }
        autoRunnable = null
    }

    // ---- copy / share / print ----

    private fun copyAll() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("WaveShare", TextChunker.page(text, page)))
        toast(getString(R.string.viewer_copied))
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
            type = item.mime ?: "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TEXT, TextChunker.page(text, page).take(2000))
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
            setDataAndType(uri, item.mime ?: "text/plain")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(intent, getString(R.string.viewer_open_with))) }
            .onFailure { toast(getString(R.string.viewer_open_failed)) }
    }

    private fun printPage() {
        val web = WebView(this)
        val body = TextUtils.htmlEncode(TextChunker.page(text, page))
        web.loadDataWithBaseURL(
            null,
            "<html><body><pre style='white-space:pre-wrap;font-size:14px'>$body</pre></body></html>",
            "text/html",
            "utf-8",
            null
        )
        val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
        pm.print(getString(R.string.app_name), web.createPrintDocumentAdapter("WaveShare"), null)
    }

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
