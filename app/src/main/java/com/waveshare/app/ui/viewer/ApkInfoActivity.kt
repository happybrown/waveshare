package com.waveshare.app.ui.viewer

import com.waveshare.app.ui.SystemBarInsets
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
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
 * APK inspector: app name, package, version, SDK levels, permissions and icon read with
 * PackageManager.getPackageArchiveInfo (no binary XML parsing needed).
 */
class ApkInfoActivity : AppCompatActivity() {

    private lateinit var titleView: TextView
    private lateinit var content: LinearLayout

    private var items: List<ViewerItem> = emptyList()
    private var index = 0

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
        val topBar = LinearLayout(this).apply {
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
        root.addView(topBar)

        val scroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(MATCH, 0, 1f) }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        scroll.addView(content)
        root.addView(scroll)

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF1A1A1A.toInt())
        }
        bottom.addView(barButton(getString(R.string.viewer_share)) { shareCurrent() })
        bottom.addView(barButton(getString(R.string.viewer_open_with)) { openWithCurrent() })
        root.addView(bottom)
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

    private fun load() {
        val item = items.getOrNull(index) ?: return
        titleView.text = item.name
        lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) { readApk(item) }
            if (info == null) {
                toast(getString(R.string.viewer_apk_failed))
                return@launch
            }
            render(item, info)
        }
    }

    private data class ApkInfo(
        val label: String,
        val packageName: String,
        val versionName: String?,
        val versionCode: Long,
        val minSdk: Int,
        val targetSdk: Int,
        val permissions: List<String>,
        val icon: Bitmap?
    )

    private fun readApk(item: ViewerItem): ApkInfo? {
        val file = ViewerSource.materialize(this, item) ?: return null
        val pm = packageManager
        return runCatching {
            @Suppress("DEPRECATION")
            val pkg = pm.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_PERMISSIONS) ?: return null
            val app = pkg.applicationInfo ?: return null
            app.sourceDir = file.absolutePath
            app.publicSourceDir = file.absolutePath
            val label = runCatching { pm.getApplicationLabel(app).toString() }.getOrDefault(pkg.packageName)
            val icon = runCatching {
                val d = pm.getApplicationIcon(app)
                (d as? BitmapDrawable)?.bitmap
            }.getOrNull()
            val versionCode = if (Build.VERSION.SDK_INT >= 28) pkg.longVersionCode else {
                @Suppress("DEPRECATION") pkg.versionCode.toLong()
            }
            ApkInfo(
                label = label,
                packageName = pkg.packageName,
                versionName = pkg.versionName,
                versionCode = versionCode,
                minSdk = if (Build.VERSION.SDK_INT >= 24) app.minSdkVersion else 0,
                targetSdk = app.targetSdkVersion,
                permissions = pkg.requestedPermissions?.toList().orEmpty(),
                icon = icon
            )
        }.getOrNull()
    }

    private fun render(item: ViewerItem, info: ApkInfo) {
        content.removeAllViews()
        info.icon?.let { bmp ->
            val iv = ImageView(this).apply {
                setImageBitmap(bmp)
                layoutParams = LinearLayout.LayoutParams(dp(72), dp(72))
            }
            content.addView(iv)
        }
        content.addView(header(info.label))
        content.addView(row(getString(R.string.viewer_apk_package), info.packageName))
        content.addView(
            row(
                getString(R.string.viewer_apk_version),
                listOfNotNull(info.versionName, "(${info.versionCode})").joinToString(" ")
            )
        )
        if (info.minSdk > 0) content.addView(row(getString(R.string.viewer_apk_min_sdk), "API ${info.minSdk}"))
        content.addView(row(getString(R.string.viewer_apk_target_sdk), "API ${info.targetSdk}"))
        content.addView(row(getString(R.string.viewer_info_size), FileNames.formatSize(item.size.coerceAtLeast(0))))
        content.addView(header(getString(R.string.viewer_apk_permissions, info.permissions.size)))
        if (info.permissions.isEmpty()) {
            content.addView(row("", getString(R.string.viewer_apk_no_permissions)))
        } else {
            info.permissions.forEach { p ->
                content.addView(row("", p))
            }
        }
    }

    private fun header(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 18f
        setTextColor(0xFF0F172A.toInt())
        setPadding(0, dp(12), 0, dp(6))
    }

    private fun row(label: String, value: String): TextView = TextView(this).apply {
        text = if (label.isEmpty()) value else "$label: $value"
        textSize = 14f
        setTextColor(0xFF1F2937.toInt())
        setPadding(0, dp(4), 0, dp(4))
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
            type = "application/vnd.android.package-archive"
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
            setDataAndType(uri, "application/vnd.android.package-archive")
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
