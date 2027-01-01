package com.waveshare.app.ui.viewer

import com.waveshare.app.ui.SystemBarInsets
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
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
import com.waveshare.app.viewer.HexDump
import com.waveshare.app.viewer.ViewerItem
import com.waveshare.app.viewer.ViewerLauncher
import com.waveshare.app.viewer.ViewerSession
import com.waveshare.app.viewer.ViewerSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Hex viewer: 16-byte rows (offset · hex · ASCII), group size 1/2/4/8, byte/ASCII search,
 * offset jump and paging for big binaries. Streams the first 8 MB.
 */
class HexViewerActivity : AppCompatActivity() {

    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var hScroll: HorizontalScrollView
    private lateinit var textView: TextView
    private lateinit var titleView: TextView
    private lateinit var pageView: TextView
    private lateinit var progress: ProgressBar

    private var items: List<ViewerItem> = emptyList()
    private var index = 0

    private var bytes: ByteArray = ByteArray(0)
    private var page = 0
    private var pageCount = 1
    private var group = 1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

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
        load()
    }

    private fun buildRoot(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0E1116.toInt())
        }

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
        pageView = TextView(this).apply {
            setTextColor(0xFFB0B0B0.toInt())
            textSize = 12f
        }
        topBar.addView(pageView)
        root.addView(topBar)

        progress = ProgressBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(WRAP, WRAP).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(24)
            }
        }
        root.addView(progress)

        scroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(MATCH, 0, 1f) }
        hScroll = HorizontalScrollView(this)
        textView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextColor(0xFFD6E2F0.toInt())
            setPadding(dp(10), dp(10), dp(10), dp(24))
            setTextIsSelectable(true)
        }
        hScroll.addView(textView)
        scroll.addView(hScroll)
        root.addView(scroll)

        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF1A1A1A.toInt())
        }
        bottomBar.addView(barButton("◀") { changePage(-1) })
        bottomBar.addView(barButton("▶") { changePage(1) })
        bottomBar.addView(barButton(getString(R.string.viewer_hex_goto)) { showGoto() })
        bottomBar.addView(barButton(getString(R.string.viewer_find)) { showFind() })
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

    private fun openItemStream(item: ViewerItem): InputStream? {
        item.localFile?.let { f -> return runCatching { f.inputStream() }.getOrNull() }
        if (item.isZipEntry) {
            val f = ViewerSource.resolveLocal(this, item) ?: return null
            return runCatching { f.inputStream() }.getOrNull()
        }
        return runCatching { contentResolver.openInputStream(item.uri) }.getOrNull()
    }

    private fun load() {
        val item = items.getOrNull(index) ?: return
        titleView.text = item.name
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val data = withContext(Dispatchers.IO) { readAll(item) }
            progress.visibility = View.GONE
            if (data == null) {
                textView.text = getString(R.string.viewer_open_failed)
                return@launch
            }
            bytes = data
            pageCount = pageCountOf(bytes.size)
            page = 0
            renderPage()
        }
    }

    private fun readAll(item: ViewerItem): ByteArray? {
        val stream = openItemStream(item) ?: return null
        return runCatching {
            stream.use { s ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                var total = 0
                while (total < MAX_BYTES) {
                    val n = s.read(buf)
                    if (n < 0) break
                    val take = minOf(n, MAX_BYTES - total)
                    out.write(buf, 0, take)
                    total += take
                    if (take < n) break
                }
                out.toByteArray()
            }
        }.getOrNull()
    }

    private fun pageBytes(): Int = HexDump.ROW_BYTES * ROWS_PER_PAGE

    private fun pageCountOf(size: Int): Int =
        if (size <= 0) 1 else (size + pageBytes() - 1) / pageBytes()

    private fun renderPage() {
        val per = pageBytes()
        val start = page * per
        val end = minOf(bytes.size, start + per)
        val sb = StringBuilder()
        var off = start
        while (off < end) {
            val count = minOf(HexDump.ROW_BYTES, end - off)
            val row = HexDump.row(off.toLong(), bytes, off, count, group)
            sb.append(HexDump.offsetLabel(row.offset)).append("  ")
                .append(row.hex).append("  |").append(row.ascii).append("|\n")
            off += HexDump.ROW_BYTES
        }
        if (bytes.isEmpty()) sb.append(getString(R.string.viewer_hex_empty))
        textView.text = sb.toString()
        pageView.text = "${page + 1} / $pageCount"
        scroll.scrollTo(0, 0)
    }

    private fun changePage(delta: Int) {
        val next = (page + delta).coerceIn(0, pageCount - 1)
        if (next == page) return
        page = next
        renderPage()
    }

    private fun showGoto() {
        val input = EditText(this).apply { inputType = InputType.TYPE_CLASS_TEXT }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.viewer_hex_goto)
            .setMessage(getString(R.string.viewer_hex_goto_hint))
            .setView(input)
            .setPositiveButton(R.string.viewer_ok) { _, _ ->
                val raw = input.text.toString().trim().removePrefix("0x").removePrefix("0X")
                val offset = raw.toLongOrNull(16) ?: return@setPositiveButton
                if (offset < 0) return@setPositiveButton
                page = (offset / pageBytes()).toInt().coerceIn(0, pageCount - 1)
                renderPage()
            }
            .setNegativeButton(R.string.qr_scanner_close, null)
            .show()
    }

    private fun showFind() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), 0) }
        val input = EditText(this).apply { hint = getString(R.string.viewer_hex_find_hint) }
        val hexBox = CheckBox(this).apply { text = getString(R.string.viewer_hex_find_as_hex) }
        box.addView(input)
        box.addView(hexBox)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.viewer_find)
            .setView(box)
            .setPositiveButton(R.string.viewer_find) { _, _ ->
                val needle = HexDump.parsePattern(input.text.toString(), hexBox.isChecked)
                if (needle == null) {
                    toast(getString(R.string.viewer_hex_find_bad))
                    return@setPositiveButton
                }
                val from = page * pageBytes()
                var pos = HexDump.find(bytes, needle, from)
                if (pos < 0) pos = HexDump.find(bytes, needle, 0)
                if (pos < 0) {
                    toast(getString(R.string.viewer_find_none))
                } else {
                    page = (pos / pageBytes()).coerceIn(0, pageCount - 1)
                    renderPage()
                    toast(getString(R.string.viewer_hex_find_found, HexDump.offsetLabel(pos.toLong())))
                }
            }
            .setNegativeButton(R.string.qr_scanner_close, null)
            .show()
    }

    private fun showMoreMenu() {
        val popup = PopupMenu(this, bottomBar)
        popup.menu.add(0, 1, 0, getString(R.string.viewer_hex_group_1))
        popup.menu.add(0, 2, 1, getString(R.string.viewer_hex_group_2))
        popup.menu.add(0, 3, 2, getString(R.string.viewer_hex_group_4))
        popup.menu.add(0, 4, 3, getString(R.string.viewer_hex_group_8))
        popup.menu.add(0, 5, 4, getString(R.string.viewer_share))
        popup.menu.add(0, 6, 5, getString(R.string.viewer_open_with))
        popup.setOnMenuItemClickListener { mi ->
            when (mi.itemId) {
                1 -> { group = 1; renderPage() }
                2 -> { group = 2; renderPage() }
                3 -> { group = 4; renderPage() }
                4 -> { group = 8; renderPage() }
                5 -> shareCurrent()
                6 -> openWithCurrent()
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
        private const val ROWS_PER_PAGE = 400
        private const val MAX_BYTES = 8 * 1024 * 1024
    }
}
