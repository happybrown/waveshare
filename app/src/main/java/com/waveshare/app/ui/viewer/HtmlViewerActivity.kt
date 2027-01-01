package com.waveshare.app.ui.viewer

import com.waveshare.app.ui.SystemBarInsets
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.waveshare.app.R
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
 * HTML viewer: renders local HTML in a WebView (file access disabled, loaded from a string
 * so a page cannot read other local files), text zoom, open in browser, share.
 */
class HtmlViewerActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var progress: ProgressBar

    private var items: List<ViewerItem> = emptyList()
    private var index = 0
    private var loadToken = 0L
    private var textZoom = 100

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
            setBackgroundColor(Color.WHITE)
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
        if (items.size > 1) {
            topBar.addView(barButton("‹", 22f) { moveTo(index - 1) })
            topBar.addView(barButton("›", 22f) { moveTo(index + 1) })
        }
        root.addView(topBar)

        progress = ProgressBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(WRAP, WRAP).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(16)
            }
        }
        root.addView(progress)

        web = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH, 0, 1f)
            // Untrusted HTML: no JavaScript, no DOM storage, no network, no file/content access,
            // and no navigation away from the loaded document.
            settings.javaScriptEnabled = false
            settings.domStorageEnabled = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.blockNetworkLoads = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.textZoom = textZoom
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    toast(getString(R.string.viewer_html_link_blocked))
                    return true
                }

                @Deprecated("Deprecated in API 24; still called on API 22-23")
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                    toast(getString(R.string.viewer_html_link_blocked))
                    return true
                }
            }
        }
        root.addView(web)

        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF1A1A1A.toInt())
        }
        bottomBar.addView(barButton("A+") { setZoom(textZoom + 10) })
        bottomBar.addView(barButton("A-") { setZoom(textZoom - 10) })
        bottomBar.addView(barButton(getString(R.string.viewer_share)) { shareCurrent() })
        bottomBar.addView(barButton(getString(R.string.viewer_open_with)) { openWithCurrent() })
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

    private fun readText(item: ViewerItem): String? {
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
                String(out.toByteArray(), Charsets.UTF_8)
            }
        }.getOrNull()
    }

    private fun moveTo(newIndex: Int) {
        if (items.isEmpty()) return
        index = ((newIndex % items.size) + items.size) % items.size
        load()
    }

    private fun load() {
        val item = items.getOrNull(index) ?: return
        titleView.text = if (items.size > 1) "${item.name} (${index + 1}/${items.size})" else item.name
        progress.visibility = View.VISIBLE
        val token = ++loadToken
        lifecycleScope.launch {
            val html = withContext(Dispatchers.IO) { readText(item) }
            // A newer moveTo superseded this load; don't paint the stale page.
            if (token != loadToken) return@launch
            progress.visibility = View.GONE
            if (html == null) {
                toast(getString(R.string.viewer_open_failed))
                return@launch
            }
            web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
        }
    }

    private fun setZoom(value: Int) {
        textZoom = value.coerceIn(50, 250)
        web.settings.textZoom = textZoom
    }

    private fun showMoreMenu() {
        val popup = PopupMenu(this, bottomBar)
        popup.menu.add(0, 1, 0, getString(R.string.viewer_html_browser))
        popup.menu.add(0, 2, 1, getString(R.string.viewer_html_reload))
        popup.setOnMenuItemClickListener { mi ->
            when (mi.itemId) {
                1 -> openWithCurrent()
                2 -> load()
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
            type = item.mime ?: "text/html"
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
            setDataAndType(uri, item.mime ?: "text/html")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(intent, getString(R.string.viewer_open_with))) }
            .onFailure { toast(getString(R.string.viewer_open_failed)) }
    }

    override fun onDestroy() {
        runCatching {
            web.stopLoading()
            web.clearCache(false)
            web.clearHistory()
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
        }
        super.onDestroy()
    }

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        private const val MAX_BYTES = 2 * 1024 * 1024
    }
}
