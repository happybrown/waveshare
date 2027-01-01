package com.waveshare.app.ui.viewer

import com.waveshare.app.ui.SystemBarInsets
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.waveshare.app.R
import com.waveshare.app.util.FileNames
import com.waveshare.app.viewer.ViewerItem
import com.waveshare.app.viewer.ViewerLauncher
import com.waveshare.app.viewer.ViewerSession
import com.waveshare.app.viewer.ViewerSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Font viewer: renders a sample sentence with a TTF/OTF file at several sizes and lets the
 * user type their own sample.
 */
class FontViewerActivity : AppCompatActivity() {

    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var sampleInput: EditText
    private lateinit var previewBig: TextView
    private lateinit var previewMid: TextView
    private lateinit var previewSmall: TextView
    private lateinit var infoView: TextView

    private var items: List<ViewerItem> = emptyList()
    private var index = 0
    private var loadToken = 0L
    private var typeface: Typeface? = null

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
            setBackgroundColor(0xFFF7F8FA.toInt())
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

        val scroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(MATCH, 0, 1f) }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        sampleInput = EditText(this).apply {
            hint = getString(R.string.viewer_font_sample_hint)
            setText(DEFAULT_SAMPLE)
            textSize = 15f
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    renderPreview()
                }
            })
        }
        content.addView(sampleInput)
        previewBig = previewTextView(44f)
        previewMid = previewTextView(24f)
        previewSmall = previewTextView(14f)
        content.addView(previewBig)
        content.addView(previewMid)
        content.addView(previewSmall)
        infoView = TextView(this).apply {
            setTextColor(0xFF6B7280.toInt())
            textSize = 13f
            setPadding(0, dp(12), 0, 0)
        }
        content.addView(infoView)
        scroll.addView(content)
        root.addView(scroll)

        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF1A1A1A.toInt())
        }
        bottomBar.addView(barButton(getString(R.string.viewer_share)) { shareCurrent() })
        bottomBar.addView(barButton(getString(R.string.viewer_open_with)) { openWithCurrent() })
        bottomBar.addView(barButton(getString(R.string.viewer_font_reset)) { sampleInput.setText(DEFAULT_SAMPLE) })
        root.addView(bottomBar)

        return root
    }

    private fun previewTextView(size: Float): TextView = TextView(this).apply {
        textSize = size
        setTextColor(0xFF0F172A.toInt())
        setPadding(0, dp(12), 0, dp(4))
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

    private fun moveTo(newIndex: Int) {
        if (items.isEmpty()) return
        index = ((newIndex % items.size) + items.size) % items.size
        load()
    }

    private fun load() {
        val item = items.getOrNull(index) ?: return
        titleView.text = if (items.size > 1) "${item.name} (${index + 1}/${items.size})" else item.name
        val token = ++loadToken
        lifecycleScope.launch {
            val tf = withContext(Dispatchers.IO) {
                val f = ViewerSource.materialize(this@FontViewerActivity, item) ?: return@withContext null
                runCatching { Typeface.createFromFile(f) }.getOrNull()
            }
            // A newer moveTo superseded this load; don't paint the stale font.
            if (token != loadToken) return@launch
            typeface = tf
            if (tf == null) {
                toast(getString(R.string.viewer_font_failed))
            }
            renderPreview()
            infoView.text = listOf(
                item.name,
                FileNames.formatSize(item.size.coerceAtLeast(0))
            ).joinToString(" · ")
        }
    }

    private fun renderPreview() {
        val sample = sampleInput.text?.toString().orEmpty().ifBlank { DEFAULT_SAMPLE }
        listOf(previewBig, previewMid, previewSmall).forEach { tv ->
            tv.text = sample
            tv.typeface = typeface ?: Typeface.DEFAULT
        }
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
            type = item.mime ?: "font/ttf"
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
            setDataAndType(uri, item.mime ?: "font/ttf")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(intent, getString(R.string.viewer_open_with))) }
            .onFailure { toast(getString(R.string.viewer_open_failed)) }
    }

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        private const val DEFAULT_SAMPLE = "다람쥐 헌 쳇바퀴에 타고파\nWaveShare 123 ABC abc"
    }
}
