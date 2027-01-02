package com.waveshare.app.ui

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.webkit.MimeTypeMap
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.waveshare.app.R
import com.waveshare.app.databinding.ActivityFilesBinding
import com.waveshare.app.databinding.ItemFileBinding
import com.waveshare.app.databinding.ItemFileGridBinding
import com.waveshare.app.databinding.ItemFileHeaderBinding
import com.waveshare.app.util.AllFilesAccess
import com.waveshare.app.util.AppPreferences
import com.waveshare.app.util.ArchiveFormats
import com.waveshare.app.util.ArchiveIndexCache
import com.waveshare.app.util.ArchiveItemInfo
import com.waveshare.app.util.ArchiveKind
import com.waveshare.app.util.ArchiveTree
import com.waveshare.app.util.CompressLevel
import com.waveshare.app.viewer.ViewerLauncher
import com.waveshare.app.util.TarReader
import com.waveshare.app.util.ConflictPolicy
import com.waveshare.app.util.DirListingProblem
import com.waveshare.app.util.FileEntryInfo
import com.waveshare.app.util.FilesBackAction
import com.waveshare.app.util.FilesBackLocation
import com.waveshare.app.util.FilesBackPolicy
import com.waveshare.app.util.FileMetadataFormat
import com.waveshare.app.util.FileNames
import com.waveshare.app.util.FileScanRules
import com.waveshare.app.util.LocalCopyGuard
import com.waveshare.app.util.LocalFileItem
import com.waveshare.app.util.InternalStorage
import com.waveshare.app.util.LocalFiles
import com.waveshare.app.util.SafUriRules
import com.waveshare.app.util.ZipEncoding
import com.waveshare.app.util.SortDirection
import com.waveshare.app.util.SortKey
import com.waveshare.app.util.SortPreference
import com.waveshare.app.util.TextPreviewDecoder
import com.waveshare.app.util.TrashMeta
import com.waveshare.app.util.TrashPolicy
import com.waveshare.app.util.resolveConflictName
import com.waveshare.app.util.sortFileEntries
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Built-in file manager meant to replace a basic stock file app.
 *
 * Sources: SAF tree browsing, MediaStore categories (recent/image/video/
 * audio/document/download), favorites, recent-opened history, an app-private
 * trash folder, recursive search, and ZIP contents. Actions: open / open-with,
 * preview (image/text), rename (single + batch), copy/move with conflict
 * policy, delete / trash / restore, new folder, folder-size, ZIP
 * compress/extract (zip-slip safe), share, and send via WaveShare.
 *
 * Limits: SAF/MediaStore scope only — no root or other apps' private data;
 * MediaStore rename/delete may be refused by the provider; trash lives in
 * app-specific storage, so uninstalling the app empties it.
 */
class FilesActivity : AppCompatActivity() {

    enum class Mode { HOME, BROWSE, CATEGORY, FAVORITES, RECENT, TRASH, SEARCH, ZIP }

    data class Entry(
        val uri: Uri,
        val name: String,
        val isDirectory: Boolean,
        val size: Long,
        val modified: Long,
        val mime: String?,
        val path: String = "",
        val header: String? = null,
        val zipEntry: String? = null,
        val compressedSize: Long = -1L,
        val zipChildCount: Int = -1,
        val trashId: String? = null,
        /** Set for raw filesystem rows listed with "all files access" (Download/Documents). */
        val file: File? = null
    )

    /** One tappable pill in the breadcrumb bar. A null [onClick] marks the current location. */
    private data class Crumb(val label: String, val onClick: (() -> Unit)?)

    private lateinit var binding: ActivityFilesBinding
    private var rootUri: Uri? = null
    private val stack = ArrayDeque<Uri>()
    private var mode = Mode.HOME
    private var category = ""
    /**
     * How the caller opened this activity: Mode.CATEGORY (with [entryCategory]) for a home
     * category tile, Mode.FAVORITES / Mode.TRASH for the quick-access tiles, null when opened
     * from the in-app "파일" page (plain Intent). Back at that entry screen's top level
     * returns straight to the caller instead of the files page.
     */
    private var entryMode: Mode? = null
    private var entryCategory = ""
    private var entries: List<Entry> = emptyList()
    private var visible: List<Entry> = emptyList()
    private val selected = LinkedHashSet<Uri>()
    private var clipboard: List<Entry> = emptyList()
    private var clipboardCut = false
    private var sortKey = SortPreference.DEFAULT_KEY
    private var sortDirection = SortPreference.DEFAULT_DIRECTION
    private var query = ""
    private var showHidden = false
    private var showExtension = true
    private var groupByDate = false
    private var recursiveSearch = false
    private var extFilter: Set<String> = emptySet()
    private var gridView = false
    private var zipSource: Entry? = null
    /** Current folder inside the open archive: "" or "a/b/". */
    private var zipPrefix = ""
    private var pendingExtract: PendingExtract? = null
    private var favoriteUris: MutableSet<String> = mutableSetOf()

    // Raw filesystem state (Android 11+ "all files access"): folder stack for the
    // Download/Documents/recent categories and the last known permission answer.
    private val fsStack = ArrayDeque<File>()
    private var allFilesAccess = false
    private var lastResumeAccess = false
    /** Why the current raw-filesystem folder could not be listed (shown instead of "empty"). */
    private var listProblem = DirListingProblem.NONE

    private val thumbCache = LruCache<String, Bitmap>(64)

    // Folder direct-child counts keyed by entry URI. Local folders are primed on the
    // IO loader thread; SAF folders are resolved lazily off the main thread.
    private val childCountCache = HashMap<String, Int>()
    private val childCountPending = HashSet<String>()
    private var childCountGeneration = 0

    /**
     * Which refresh() is the latest. An IO load that finishes after the user already moved to
     * another folder, mode or search query is dropped instead of overwriting the newer list.
     */
    private var loadGeneration = 0

    /**
     * When a listing stopped at its hard cap (MediaStore / recursive search / local scan),
     * the cap value so the header can tell the user only the first N rows are shown.
     * 0 means the whole list was loaded.
     */
    private var listCapAt = 0

    /** Archive entry listings keyed by uri|size|modified so ZIP search/folder taps do not re-stream it. */
    private val archiveCache = ArchiveIndexCache<ArchiveItemInfo>()

    /** Debounces expensive search reloads (ZIP listing rebuild, recursive tree walk). */
    private val searchHandler = Handler(Looper.getMainLooper())
    private val searchDebounce = Runnable { applySearchQuery() }

    /** True while the selection chrome (header pills + floating action bar) is showing. */
    private var selectionChromeShown = false

    /** Folder the selected ZIP belongs to when ZIP-contents mode was opened from a raw filesystem folder. */
    private var zipDestFsDir: File? = null

    private val cardBgColor by lazy { ContextCompat.getColor(this, R.color.ws_card) }
    private val accentSoftColor by lazy { ContextCompat.getColor(this, R.color.ws_accent_soft) }
    private val strokeColor by lazy { ContextCompat.getColor(this, R.color.ws_stroke) }
    private val accentColor by lazy { ContextCompat.getColor(this, R.color.ws_accent) }

    private val rootPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            rootUri = uri
            prefs().edit().putString(KEY_ROOT, uri.toString()).apply()
            stack.clear()
            stack.addLast(uri)
            selected.clear()
            mode = Mode.BROWSE
            refresh()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.any { it }) refresh()
        else toast(getString(R.string.files_permission_needed))
    }

    private val extractDestPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        val pending = pendingExtract
        pendingExtract = null
        if (uri != null && pending != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            val dest = DocumentFile.fromTreeUri(this, uri)
            promptConflictPolicy { policy ->
                runArchiveExtract(pending, destFs = null, destDoc = dest, newFolder = false, policy)
            }
        }
    }

    private fun prefs() = getSharedPreferences(PREFS, MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFilesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        SystemBarInsets.apply(binding.root)

        allFilesAccess = AllFilesAccess.hasAllFilesAccess(this)
        lastResumeAccess = allFilesAccess

        val p = prefs()
        // Split sort prefs; falls back to (and migrates) the old combined files_sort + files_sort_asc.
        val sortSelection = SortPreference.resolve(
            storedKey = p.getString(KEY_SORT_KEY, null),
            storedDirection = p.getString(KEY_SORT_DIRECTION, null),
            legacySort = p.getString(KEY_SORT_LEGACY, null),
            legacyAscending = if (p.contains(KEY_SORT_ASC_LEGACY)) {
                p.getBoolean(KEY_SORT_ASC_LEGACY, true)
            } else null
        )
        sortKey = sortSelection.key
        sortDirection = sortSelection.direction
        if (!p.contains(KEY_SORT_KEY) || !p.contains(KEY_SORT_DIRECTION)) persistSort()
        showHidden = AppPreferences.isShowHiddenFiles(this)
        showExtension = p.getBoolean(KEY_EXT, true)
        groupByDate = p.getBoolean(KEY_GROUP, false)
        gridView = p.getBoolean(KEY_GRID, false)
        rootUri = p.getString(KEY_ROOT, null)?.let { Uri.parse(it) }
        favoriteUris = favoriteEntries().map { it.uri.toString() }.toMutableSet()

        val savedStack = savedInstanceState?.getStringArrayList(STATE_STACK)
        if (!savedStack.isNullOrEmpty()) savedStack.forEach { stack.addLast(Uri.parse(it)) }
        else rootUri?.let { stack.addLast(it) }
        savedInstanceState?.getStringArrayList(STATE_FS_STACK)
            ?.forEach { path -> fsStack.addLast(File(path)) }
        savedInstanceState?.getStringArrayList(STATE_SELECTED)
            ?.forEach { selected.add(Uri.parse(it)) }
        query = savedInstanceState?.getString(STATE_QUERY, "") ?: ""
        mode = savedInstanceState?.getString(STATE_MODE)
            ?.let { runCatching { Mode.valueOf(it) }.getOrNull() } ?: Mode.HOME
        category = savedInstanceState?.getString(STATE_CATEGORY, "") ?: ""
        // The entry point survives rotation too, so back still returns to the home screen.
        if (savedInstanceState != null) {
            entryMode = savedInstanceState.getString(STATE_ENTRY_MODE)
                ?.let { runCatching { Mode.valueOf(it) }.getOrNull() }
            entryCategory = savedInstanceState.getString(STATE_ENTRY_CATEGORY, "") ?: ""
        }
        // ZIP contents and the copy/cut clipboard survive rotation too: without them a rotated
        // ZIP view came back empty (and back went HOME) and the paste button disappeared.
        zipSource = savedInstanceState?.getString(STATE_ZIP_SOURCE)?.let { raw ->
            runCatching { stateEntryFromJson(JSONObject(raw)) }.getOrNull()
        }
        zipPrefix = savedInstanceState?.getString(STATE_ZIP_PREFIX, "") ?: ""
        clipboard = savedInstanceState?.getString(STATE_CLIPBOARD)?.let { raw ->
            runCatching {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { stateEntryFromJson(arr.optJSONObject(it)) }
            }.getOrDefault(emptyList())
        } ?: emptyList()
        clipboardCut = savedInstanceState?.getBoolean(STATE_CLIPBOARD_CUT, false) ?: false
        binding.editFilesSearch.setText(query)

        binding.btnFilesBack.setOnClickListener { handleBack() }
        binding.btnSortKey.setOnClickListener { showSortKeyDialog() }
        binding.btnSortDirection.setOnClickListener { toggleSortDirection() }
        binding.btnPaste.setOnClickListener { promptConflictPolicy { paste(it) } }
        binding.btnViewToggle.setOnClickListener {
            gridView = !gridView
            prefs().edit().putBoolean(KEY_GRID, gridView).apply()
            applyViewMode()
        }
        binding.btnFilesOptions.setOnClickListener { showMoreMenu() }
        binding.btnGrantAllFiles.setOnClickListener {
            if (!AllFilesAccess.openSettings(this)) {
                toast(getString(R.string.all_files_settings_missing))
            }
        }
        binding.btnPickFolderBanner.setOnClickListener { rootPicker.launch(rootUri) }
        binding.btnFilesFab.setOnClickListener { showFabMenu() }
        binding.btnCatRecent.setOnClickListener { openCategory("recent") }
        binding.btnCatImage.setOnClickListener { openCategory("image") }
        binding.btnCatVideo.setOnClickListener { openCategory("video") }
        binding.btnCatAudio.setOnClickListener { openCategory("audio") }
        binding.btnCatDocument.setOnClickListener { openCategory("document") }
        binding.btnCatDownload.setOnClickListener { openCategory("download") }
        binding.btnCatInternal.setOnClickListener { openCategory(InternalStorage.CATEGORY) }
        binding.btnFavorites.setOnClickListener { mode = Mode.FAVORITES; selected.clear(); refresh() }
        binding.btnTrash.setOnClickListener { mode = Mode.TRASH; selected.clear(); refresh() }
        binding.btnSelectAllToggle.setOnClickListener { toggleSelectAll() }
        binding.btnSelectionCancel.setOnClickListener { clearSelection() }
        binding.btnActionMove.setOnClickListener {
            withSelectedDocs { setClipboard(it, cut = true) }
        }
        binding.btnActionCopy.setOnClickListener {
            withSelectedDocs { setClipboard(it, cut = false) }
        }
        binding.btnActionShare.setOnClickListener {
            withSelectedDocs { shareDocs(it) }
        }
        binding.btnActionDelete.setOnClickListener {
            withSelectedDocs { onDeleteAction(it) }
        }
        binding.btnActionMore.setOnClickListener { showSelectionMoreMenu() }
        binding.editFilesSearch.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim().orEmpty()
                onSearchQueryChanged()
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        })
        binding.listFiles.adapter = adapter
        binding.gridFiles.adapter = gridAdapter
        val click = { pos: Int ->
            visible.getOrNull(pos)?.takeIf { it.header == null }?.let { onEntryClick(it) }
        }
        val longClick = { pos: Int ->
            visible.getOrNull(pos)?.takeIf { it.header == null }?.let { entry ->
                if (entry.uri !in selected) selected.add(entry.uri)
                renderSelection(); notifyAdapters()
            }
            true
        }
        binding.listFiles.setOnItemClickListener { _, _, pos, _ -> click(pos) }
        binding.gridFiles.setOnItemClickListener { _, _, pos, _ -> click(pos) }
        binding.listFiles.setOnItemLongClickListener { _, _, pos, _ -> longClick(pos) }
        binding.gridFiles.setOnItemLongClickListener { _, _, pos, _ -> longClick(pos) }

        updateSortUi()
        applyViewMode()
        val extraCategory = if (savedInstanceState == null) intent?.getStringExtra(EXTRA_CATEGORY) else null
        val extraMode = if (savedInstanceState == null) intent?.getStringExtra(EXTRA_MODE) else null
        // File association: an archive handed over by another app opens
        // straight in the archive browser (rotation restores via zipSource).
        val extraArchive = if (savedInstanceState == null) {
            intent?.getStringExtra(EXTRA_ARCHIVE_URI)?.let { raw ->
                Entry(
                    uri = Uri.parse(raw),
                    name = intent.getStringExtra(EXTRA_ARCHIVE_NAME).orEmpty()
                        .ifEmpty { "archive.zip" },
                    isDirectory = false,
                    size = intent.getLongExtra(EXTRA_ARCHIVE_SIZE, 0L),
                    modified = 0L,
                    mime = intent.getStringExtra(EXTRA_ARCHIVE_MIME)
                )
            }
        } else {
            null
        }
        if (savedInstanceState == null) {
            entryMode = when {
                extraCategory != null -> Mode.CATEGORY
                extraMode == MODE_FAVORITES -> Mode.FAVORITES
                extraMode == MODE_TRASH -> Mode.TRASH
                else -> null
            }
            entryCategory = extraCategory.orEmpty()
        }
        when {
            extraArchive != null -> openZipContents(extraArchive)
            extraCategory != null -> openCategory(extraCategory)
            extraMode == MODE_FAVORITES -> { mode = Mode.FAVORITES; refresh() }
            extraMode == MODE_TRASH -> { mode = Mode.TRASH; refresh() }
            else -> refresh()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(STATE_STACK, ArrayList(stack.map { it.toString() }))
        outState.putStringArrayList(STATE_FS_STACK, ArrayList(fsStack.map { it.absolutePath }))
        outState.putStringArrayList(STATE_SELECTED, ArrayList(selected.map { it.toString() }))
        outState.putString(STATE_QUERY, query)
        outState.putString(STATE_MODE, mode.name)
        outState.putString(STATE_CATEGORY, category)
        entryMode?.let { outState.putString(STATE_ENTRY_MODE, it.name) }
        outState.putString(STATE_ENTRY_CATEGORY, entryCategory)
        zipSource?.let { outState.putString(STATE_ZIP_SOURCE, stateEntryToJson(it).toString()) }
        outState.putString(STATE_ZIP_PREFIX, zipPrefix)
        if (clipboard.isNotEmpty()) {
            val arr = JSONArray()
            clipboard.forEach { arr.put(stateEntryToJson(it)) }
            outState.putString(STATE_CLIPBOARD, arr.toString())
        }
        outState.putBoolean(STATE_CLIPBOARD_CUT, clipboardCut)
    }

    /** One entry as JSON for savedInstanceState (the ZIP source and the clipboard list). */
    private fun stateEntryToJson(entry: Entry): JSONObject = JSONObject().apply {
        put("uri", entry.uri.toString())
        put("name", entry.name)
        put("dir", entry.isDirectory)
        put("size", entry.size)
        put("modified", entry.modified)
        put("mime", entry.mime ?: JSONObject.NULL)
        put("path", entry.path)
        put("header", entry.header ?: JSONObject.NULL)
        put("zipEntry", entry.zipEntry ?: JSONObject.NULL)
        put("compressedSize", entry.compressedSize)
        put("zipChildCount", entry.zipChildCount)
        put("trashId", entry.trashId ?: JSONObject.NULL)
        put("file", entry.file?.absolutePath ?: JSONObject.NULL)
    }

    /** The entry [stateEntryToJson] wrote back, or null when the object is not one. */
    private fun stateEntryFromJson(obj: JSONObject?): Entry? {
        if (obj == null) return null
        val rawUri = obj.optString("uri", "")
        if (rawUri.isEmpty()) return null
        return Entry(
            uri = Uri.parse(rawUri),
            name = obj.optString("name", ""),
            isDirectory = obj.optBoolean("dir", false),
            size = obj.optLong("size", 0L),
            modified = obj.optLong("modified", 0L),
            mime = jsonText(obj, "mime"),
            path = obj.optString("path", ""),
            header = jsonText(obj, "header"),
            zipEntry = jsonText(obj, "zipEntry"),
            compressedSize = obj.optLong("compressedSize", -1L),
            zipChildCount = obj.optInt("zipChildCount", -1),
            trashId = jsonText(obj, "trashId"),
            file = jsonText(obj, "file")?.let { File(it) }
        )
    }

    private fun jsonText(obj: JSONObject, key: String): String? =
        if (obj.has(key) && !obj.isNull(key)) obj.optString(key) else null

    /**
     * Refreshes automatically when the user comes back from the all-files-access setting,
     * or from Settings where the 숨김 파일 표시 switch may have changed.
     */
    override fun onResume() {
        super.onResume()
        var dirty = false
        val access = AllFilesAccess.hasAllFilesAccess(this)
        if (access != lastResumeAccess) {
            lastResumeAccess = access
            allFilesAccess = access
            if (access && mode == Mode.CATEGORY && category == "download" && fsStack.isEmpty()) {
                fsStack.addLast(LocalFiles.downloadDirectory())
            }
            if (access && mode == Mode.CATEGORY && category == InternalStorage.CATEGORY && fsStack.isEmpty()) {
                fsStack.addLast(LocalFiles.externalRoot())
            }
            dirty = true
        }
        val hidden = AppPreferences.isShowHiddenFiles(this)
        if (hidden != showHidden) {
            showHidden = hidden
            dirty = true
        }
        if (dirty) refresh()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (selected.isNotEmpty()) {
            clearSelection()
        } else if (!goBack()) {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    /** Toolbar back arrow behaves exactly like the system back button. */
    private fun handleBack() {
        if (selected.isNotEmpty()) {
            clearSelection()
        } else if (!goBack()) {
            finish()
        }
    }

    /** Returns true when handled internally; false means the activity should close. */
    private fun goBack(): Boolean {
        val action = FilesBackPolicy.decide(
            mode = FilesBackLocation.valueOf(mode.name),
            category = category,
            zipPrefix = zipPrefix,
            stackSize = stack.size,
            fsStackSize = fsStack.size,
            entryMode = entryMode?.let { FilesBackLocation.valueOf(it.name) },
            entryCategory = entryCategory
        )
        return when (action) {
            FilesBackAction.GO_UP -> {
                when {
                    mode == Mode.ZIP && zipPrefix.isNotEmpty() -> {
                        zipPrefix = zipPrefix.trimEnd('/').substringBeforeLast('/', "")
                            .let { if (it.isEmpty()) "" else "$it/" }
                    }
                    mode == Mode.BROWSE && stack.size > 1 -> stack.removeLast()
                    else -> if (fsStack.isNotEmpty()) fsStack.removeLast()
                }
                selected.clear(); refresh(); true
            }
            FilesBackAction.GO_FILES_HOME -> {
                mode = Mode.HOME; selected.clear(); fsStack.clear(); refresh(); true
            }
            FilesBackAction.FINISH_TO_CALLER -> false
        }
    }

    override fun onDestroy() {
        searchHandler.removeCallbacks(searchDebounce)
        super.onDestroy()
    }

    /**
     * A keystroke either reloads from IO (ZIP contents, recursive folder search) or just
     * filters the list already in memory. The IO paths wait for a short pause so typing a
     * word triggers one reload instead of one per character.
     */
    private fun onSearchQueryChanged() {
        searchHandler.removeCallbacks(searchDebounce)
        val expensive = mode == Mode.ZIP ||
            (recursiveSearch && (mode == Mode.BROWSE || mode == Mode.SEARCH))
        if (expensive) {
            searchHandler.postDelayed(searchDebounce, SEARCH_DEBOUNCE_MS)
        } else {
            applySearchQuery()
        }
    }

    private fun applySearchQuery() {
        if (isFinishing || isDestroyed) return
        when {
            mode == Mode.ZIP -> refresh()
            recursiveSearch && mode == Mode.BROWSE && query.isNotEmpty() -> {
                mode = Mode.SEARCH
                refresh()
            }
            mode == Mode.SEARCH && query.isEmpty() -> {
                mode = Mode.BROWSE
                refresh()
            }
            else -> applyFilter()
        }
    }

    private fun applyViewMode() {
        binding.listFiles.visibility = if (gridView) View.GONE else View.VISIBLE
        binding.gridFiles.visibility = if (gridView) View.VISIBLE else View.GONE
        binding.btnViewToggle.setImageResource(if (gridView) R.drawable.ic_list else R.drawable.ic_grid)
        binding.btnViewToggle.contentDescription = getString(
            if (gridView) R.string.files_view_list else R.string.files_view_grid
        )
    }

    private fun notifyAdapters() {
        adapter.notifyDataSetChanged()
        gridAdapter.notifyDataSetChanged()
    }

    private fun onEntryClick(entry: Entry) {
        if (selected.isNotEmpty()) {
            toggleSelected(entry)
            return
        }
        if (entry.isDirectory && mode == Mode.ZIP) {
            zipPrefix = (entry.zipEntry ?: entry.path).trimEnd('/') + "/"
            selected.clear()
            refresh()
            return
        }
        if (entry.isDirectory && mode != Mode.TRASH) {
            val localDir = fileOf(entry)
            if (localDir != null && mode == Mode.CATEGORY) {
                fsStack.addLast(localDir)
                refresh()
            } else if (localDir == null) {
                if (stack.isEmpty() || stack.last() != entry.uri) stack.addLast(entry.uri)
                mode = Mode.BROWSE
                refresh()
            }
            return
        }
        // A tap opens the built-in viewer first; unsupported types fall back to an
        // external app (or, inside a ZIP, to the action menu with extract/open-with).
        if (ViewerLauncher.fromEntries(this, entries, entry, zipSource?.uri, zipSource?.name)) {
            recordRecent(entry)
            return
        }
        if (mode == Mode.ZIP) showActions(listOf(entry)) else openFile(entry)
    }

    private fun currentDir(): DocumentFile? = stack.lastOrNull()?.let { docFrom(it) }

    /**
     * Opens a SAF document from its URI. Children of a tree folder come back as tree-based
     * document URIs (`/tree/<treeId>/document/<docId>`); only `fromTreeUri` returns a
     * TreeDocumentFile that can list children and rename. `fromSingleUri` would return a
     * SingleDocumentFile whose listFiles() throws UnsupportedOperationException — which is
     * why opening a subfolder of a picked folder used to fail with "권한이 만료됐어요".
     * Non-SAF content URIs (MediaStore rows, ...) still go through fromSingleUri.
     */
    private fun docFrom(uri: Uri): DocumentFile? =
        if (SafUriRules.isTreeBacked(uri.toString())) DocumentFile.fromTreeUri(this, uri)
        else DocumentFile.fromSingleUri(this, uri)

    private fun entryOf(doc: DocumentFile, path: String = ""): Entry = Entry(
        uri = doc.uri,
        name = doc.name ?: "",
        isDirectory = doc.isDirectory,
        size = if (doc.isDirectory) 0 else doc.length(),
        modified = FileMetadataFormat.normalizeEpoch(doc.lastModified()),
        mime = doc.type,
        path = path
    )

    // ---- Loading ----

    private fun openCategory(cat: String) {
        category = cat
        mode = Mode.CATEGORY
        selected.clear()
        fsStack.clear()
        allFilesAccess = AllFilesAccess.hasAllFilesAccess(this)
        if (allFilesAccess && cat == "download") {
            fsStack.addLast(LocalFiles.downloadDirectory())
        }
        if (cat == InternalStorage.CATEGORY) {
            // 내부 저장소: start at the shared-storage root (the parent of Download).
            if (allFilesAccess) fsStack.addLast(LocalFiles.externalRoot())
            if (Build.VERSION.SDK_INT in Build.VERSION_CODES.M until Build.VERSION_CODES.R) {
                // API 23~29 runtime prompt. API 22 grants storage at install time, and
                // API 30+ uses the "모든 파일 접근" banner instead (shown by renderAccessBanner).
                val needed = legacyStoragePermissions().filter {
                    ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
                }
                if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray())
            }
            refresh()
            return
        }
        // On Android 11+ READ_MEDIA_* never reveals non-media documents, so Download /
        // Documents / recent rely on "all files access" (the inline banner) instead of
        // prompting for media permissions that would not help.
        val localScanCategory = Build.VERSION.SDK_INT >= 30 &&
            (allFilesAccess || cat == "document" || cat == "download" || cat == "recent")
        if (!localScanCategory) {
            val needed = mediaPermissions(cat).filter {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
            if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray())
        }
        refresh()
    }

    /** READ/WRITE_EXTERNAL_STORAGE runtime permissions for API 23~29 (manifest caps both). */
    private fun legacyStoragePermissions(): List<String> = listOf(
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.WRITE_EXTERNAL_STORAGE
    )

    private fun mediaPermissions(cat: String): List<String> = when {
        Build.VERSION.SDK_INT >= 33 -> when (cat) {
            "image" -> listOf("android.permission.READ_MEDIA_IMAGES")
            "video" -> listOf("android.permission.READ_MEDIA_VIDEO")
            "audio" -> listOf("android.permission.READ_MEDIA_AUDIO")
            else -> listOf(
                "android.permission.READ_MEDIA_IMAGES",
                "android.permission.READ_MEDIA_VIDEO",
                "android.permission.READ_MEDIA_AUDIO"
            )
        }
        else -> listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun refresh() {
        allFilesAccess = AllFilesAccess.hasAllFilesAccess(this)
        childCountCache.clear()
        childCountPending.clear()
        childCountGeneration++
        updatePasteButton()
        binding.panelHome.visibility =
            if (mode == Mode.HOME && selected.isEmpty()) View.VISIBLE else View.GONE
        if (mode == Mode.HOME) renderStorage()
        // 내부 저장소 keeps its root folder at the bottom of the stack, even when the
        // root was reached right after a permission grant or a rotation restore.
        if (mode == Mode.CATEGORY && category == InternalStorage.CATEGORY &&
            allFilesAccess && fsStack.isEmpty()
        ) {
            fsStack.addLast(LocalFiles.externalRoot())
        }
        renderAccessBanner()
        binding.progressFiles.visibility = View.VISIBLE
        val currentMode = mode
        val generation = ++loadGeneration
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching { loadEntries(currentMode) }.getOrNull()
            }
            // A newer refresh (folder, mode or search changed while this IO ran) owns the list.
            if (generation != loadGeneration) return@launch
            binding.progressFiles.visibility = View.GONE
            if (loaded == null) {
                toast(getString(R.string.files_root_lost))
                entries = emptyList()
                listCapAt = 0
                listProblem = DirListingProblem.NONE
            } else {
                entries = loaded.entries
                listCapAt = loaded.cappedAt
                listProblem = loaded.problem
            }
            binding.txtFilesPath.text = titleForMode()
            renderBreadcrumbs()
            selected.retainAll(entries.map { it.uri }.toSet())
            applyFilter()
            renderSelection()
        }
    }

    /** Shows the calm inline "all files access" card only where it unblocks missing files. */
    private fun renderAccessBanner() {
        val show = Build.VERSION.SDK_INT >= 30 && !allFilesAccess && selected.isEmpty() &&
            (when (mode) {
                Mode.HOME -> true
                Mode.CATEGORY ->
                    category == "document" || category == "download" ||
                        category == "recent" || category == InternalStorage.CATEGORY
                else -> false
            })
        binding.cardAllFilesAccess.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun categoryLabel(cat: String): String = getString(
        when (cat) {
            "image" -> R.string.files_cat_image
            "video" -> R.string.files_cat_video
            "audio" -> R.string.files_cat_audio
            "document" -> R.string.files_cat_document
            "download" -> R.string.files_cat_download
            InternalStorage.CATEGORY -> R.string.files_cat_internal
            else -> R.string.files_cat_recent
        }
    )

    private fun titleForMode(): String = when (mode) {
        Mode.HOME -> getString(R.string.files_title)
        Mode.BROWSE, Mode.SEARCH ->
            stack.mapNotNull { docFrom(it)?.name }.joinToString(" / ")
                .ifEmpty { getString(R.string.files_title) }
        Mode.CATEGORY -> when {
            fsStack.isEmpty() -> categoryLabel(category)
            InternalStorage.isRootSeededCategory(category) && fsStack.size == 1 ->
                categoryLabel(category)
            else -> fsStack.last().name
        }
        Mode.FAVORITES -> getString(R.string.files_favorites)
        Mode.RECENT -> getString(R.string.files_cat_recent)
        Mode.TRASH -> getString(R.string.files_trash)
        Mode.ZIP -> {
            val base = zipSource?.name ?: getString(R.string.files_title)
            if (zipPrefix.isEmpty()) base else "$base / ${zipPrefix.trimEnd('/')}"
        }
    }

    /** A loaded list plus the cap it hit (0 = complete list) and any listing failure reason. */
    private data class Capped(
        val entries: List<Entry>,
        val cappedAt: Int = 0,
        val problem: DirListingProblem = DirListingProblem.NONE
    )

    private fun loadEntries(forMode: Mode): Capped {
        // Trash cleanup is automatic: purge entries older than 30 days whenever the user
        // opens the trash or the home screen (runs on the IO loader thread).
        if (forMode == Mode.HOME || forMode == Mode.TRASH) {
            runCatching { purgeExpiredTrash() }
        }
        val raw = when (forMode) {
            Mode.HOME, Mode.RECENT -> Capped(recentEntries())
            Mode.BROWSE -> {
                val dir = currentDir() ?: return Capped(emptyList())
                val children = dir.listFiles()
                for (child in children) {
                    if (!child.isDirectory) continue
                    val count = visibleChildCount(child.listFiles())
                    if (count != null) childCountCache[child.uri.toString()] = count
                }
                Capped(children.map { entryOf(it) })
            }
            Mode.CATEGORY -> categoryEntries()
            Mode.FAVORITES -> Capped(favoriteEntries())
            Mode.TRASH -> Capped(trashEntries())
            Mode.SEARCH -> recursiveSearchEntries()
            Mode.ZIP -> Capped(zipEntries())
        }
        val resolved = raw.entries.map { entry ->
            if (entry.header == null && !entry.isDirectory && entry.size <= 0L && entry.trashId == null) {
                val known = resolveUnknownSize(entry)
                if (known != entry.size) entry.copy(size = known) else entry
            } else entry
        }
        primeChildCounts(resolved)
        val filtered = resolved.filter { showHidden || !FileNames.isHiddenName(it.name) }
        return Capped(sortEntries(filtered), raw.cappedAt, raw.problem)
    }

    /** Number of children a folder row shows: hidden entries stay out unless [showHidden]. */
    private fun visibleChildCount(children: Array<File>?): Int? =
        children?.count { showHidden || !FileNames.isHiddenName(it.name) }

    /** Same count for SAF folders, whose children are [DocumentFile]s. */
    private fun visibleChildCount(children: Array<DocumentFile>?): Int? =
        children?.count { showHidden || !FileNames.isHiddenName(it.name.orEmpty()) }

    /** Fills the child-count cache for raw-filesystem folders (direct listing on the IO thread). */
    private fun primeChildCounts(list: List<Entry>) {
        for (entry in list) {
            if (!entry.isDirectory) continue
            val key = entry.uri.toString()
            if (childCountCache.containsKey(key)) continue
            val local = fileOf(entry) ?: continue
            val count = visibleChildCount(runCatching { local.listFiles() }.getOrNull())
            if (count != null) childCountCache[key] = count
        }
    }

    /**
     * Resolves the real size of a file whose initial metadata reported 0/unknown.
     * Local files use File.length(); content:// items query OpenableColumns.SIZE and
     * then AssetFileDescriptor.length. Returns -1 only when genuinely unknown so the
     * UI can show — instead of a bogus 0 B for a non-empty file.
     */
    private fun resolveUnknownSize(entry: Entry): Long {
        val local = fileOf(entry)
        if (local != null) {
            return runCatching { local.length() }.getOrDefault(-1L).coerceAtLeast(0L)
        }
        if (entry.uri.scheme != "content") return -1L
        var queried: Long? = null
        runCatching {
            contentResolver.query(
                entry.uri, arrayOf(OpenableColumns.SIZE), null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !c.isNull(idx)) queried = c.getLong(idx)
                }
            }
        }
        val q = queried
        if (q != null && q > 0L) return q
        var fdLength = -1L
        runCatching {
            contentResolver.openAssetFileDescriptor(entry.uri, "r")?.use { afd -> fdLength = afd.length }
        }
        if (fdLength > 0L) return fdLength
        if (fdLength == 0L || q == 0L) return 0L
        return -1L
    }

    /**
     * Category loader: with "all files access" on Android 11+ the Download /
     * Documents / recent categories read the real filesystem so non-media
     * files (PDF, HWP, DOCX, ZIP, APK…) that MediaStore never exposes appear.
     */
    private fun categoryEntries(): Capped = when {
        category == InternalStorage.CATEGORY -> internalStorageEntries()
        fsStack.isNotEmpty() -> Capped(fsDirEntries(fsStack.last()))
        category == "download" && allFilesAccess -> Capped(fsDirEntries(LocalFiles.downloadDirectory()))
        category == "document" && allFilesAccess -> fsDocumentEntries()
        category == "recent" && allFilesAccess -> fsRecentEntries()
        else -> mediaStoreEntries(category)
    }

    /**
     * 내부 저장소 listing: the folder at the top of [fsStack] (root when the stack is
     * empty), or a classified failure so restricted/unreadable folders never look empty.
     */
    private fun internalStorageEntries(): Capped {
        val root = LocalFiles.externalRoot()
        val dir = fsStack.lastOrNull() ?: root
        val mounted = runCatching {
            Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED
        }.getOrDefault(false)
        val restricted = InternalStorage.isRestrictedDirectory(dir, root, Build.VERSION.SDK_INT)
        val files = if (allFilesAccess && mounted && !restricted) {
            runCatching { dir.listFiles() }.getOrNull()
        } else null
        if (files == null) {
            val exists = runCatching { dir.exists() }.getOrDefault(false)
            return Capped(
                emptyList(),
                problem = InternalStorage.diagnoseListingFailure(
                    dir = dir,
                    root = root,
                    sdkInt = Build.VERSION.SDK_INT,
                    hasPermission = allFilesAccess,
                    storageMounted = mounted,
                    dirExists = exists
                )
            )
        }
        return Capped(files.map { entryOfFile(it) })
    }

    private fun fsDirEntries(dir: File): List<Entry> {
        val files = runCatching { dir.listFiles() }.getOrNull() ?: return emptyList()
        return files.map { entryOfFile(it) }
    }

    private fun fsDocumentEntries(): Capped {
        val items = LocalFiles.scanDocuments(showHidden, FileScanRules.MAX_DEPTH, FileScanRules.MAX_FILES)
        return Capped(
            items.map { entryOfLocal(it) },
            if (items.size >= FileScanRules.MAX_FILES) FileScanRules.MAX_FILES else 0
        )
    }

    private fun fsRecentEntries(): Capped {
        val cutoff = System.currentTimeMillis() - RECENT_WINDOW_MS
        val localItems = runCatching {
            LocalFiles.scanRecent(showHidden, cutoff, FileScanRules.MAX_FILES, 3)
        }.getOrNull().orEmpty()
        val local = localItems.map { entryOfLocal(it) }
        val media = runCatching { mediaStoreEntries("recent").entries }.getOrNull().orEmpty()
        val seen = HashSet<String>()
        val out = ArrayList<Entry>()
        for (entry in (media + local).sortedByDescending { it.modified }) {
            if (seen.add("${entry.name}|${entry.size}")) out.add(entry)
            if (out.size >= RECENT_LIMIT) break
        }
        val cappedAt = if (localItems.size >= FileScanRules.MAX_FILES) FileScanRules.MAX_FILES else 0
        return Capped(out, cappedAt)
    }

    private fun sortEntries(list: List<Entry>): List<Entry> {
        val infos = list.map { FileEntryInfo(it.name, it.isDirectory, it.size, it.modified) }
        val order = sortFileEntries(infos, sortKey, sortDirection)
        val byInfo = list.groupBy { FileEntryInfo(it.name, it.isDirectory, it.size, it.modified) }
        val used = HashMap<FileEntryInfo, Int>()
        return order.mapNotNull { info ->
            val group = byInfo[info] ?: return@mapNotNull null
            val idx = used.getOrDefault(info, 0)
            used[info] = idx + 1
            group.getOrNull(idx)
        }
    }

    // ---- Raw filesystem entries (all-files access) ----

    private fun fileOf(entry: Entry): File? =
        entry.file
            ?: entry.uri.takeIf { it.scheme == "file" }?.path?.let { File(it) }
            ?: entry.path.takeIf { it.startsWith("/") && !it.startsWith("/tree/") }?.let { File(it) }

    /** A content:// URI other apps can read even for raw filesystem rows (API 24+ safe). */
    private fun shareUri(entry: Entry): Uri {
        val local = fileOf(entry) ?: return entry.uri
        return runCatching { FileProvider.getUriForFile(this, "$packageName.fileprovider", local) }
            .getOrElse { entry.uri }
    }

    private fun mimeFromName(name: String): String? =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(FileNames.extensionOf(name))

    private fun entryOfFile(file: File): Entry = Entry(
        uri = Uri.fromFile(file),
        name = file.name,
        isDirectory = file.isDirectory,
        size = if (file.isDirectory) 0L else file.length(),
        modified = FileMetadataFormat.normalizeEpoch(file.lastModified()),
        mime = if (file.isDirectory) null else mimeFromName(file.name),
        path = file.absolutePath,
        file = file
    )

    private fun entryOfLocal(item: LocalFileItem): Entry = entryOfFile(File(item.path))

    private fun openEntryInput(entry: Entry): InputStream? {
        val local = fileOf(entry)
        if (local != null) return runCatching { local.inputStream() }.getOrNull()
        return contentResolver.openInputStream(entry.uri)
    }

    private fun decodeFileBitmap(file: File, maxSize: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxSize &&
            bounds.outHeight / (sample * 2) >= maxSize
        ) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    private fun mediaStoreEntries(cat: String): Capped {
        val collection: Uri
        var selection: String? = null
        var args: Array<String>? = null
        when (cat) {
            "image" -> collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            "video" -> collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            "audio" -> collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            "download" -> {
                collection = if (Build.VERSION.SDK_INT >= 29) {
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI
                } else {
                    MediaStore.Files.getContentUri("external")
                }
                if (Build.VERSION.SDK_INT < 29) {
                    selection = "${MediaStore.MediaColumns.DATA} LIKE ?"
                    args = arrayOf("%/Download/%")
                }
            }
            "document" -> {
                collection = MediaStore.Files.getContentUri("external")
                if (Build.VERSION.SDK_INT >= 30) {
                    selection = "${MediaStore.Files.FileColumns.MEDIA_TYPE} = ?"
                    args = arrayOf(MediaStore.Files.FileColumns.MEDIA_TYPE_DOCUMENT.toString())
                }
            }
            else -> collection = MediaStore.Files.getContentUri("external")
        }
        val projection = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DATA
        )
        if (Build.VERSION.SDK_INT >= 29) projection += MediaStore.MediaColumns.RELATIVE_PATH
        val isFilesCollection = collection == MediaStore.Files.getContentUri("external")
        if (isFilesCollection) projection += MediaStore.Files.FileColumns.MEDIA_TYPE
        val out = mutableListOf<Entry>()
        contentResolver.query(
            collection, projection.toTypedArray(), selection, args,
            "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeCol = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
            val dateCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
            val mimeCol = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
            val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
            val mediaTypeCol = if (isFilesCollection) {
                cursor.getColumnIndex(MediaStore.Files.FileColumns.MEDIA_TYPE)
            } else {
                -1
            }
            val pathCol = if (Build.VERSION.SDK_INT >= 29) {
                cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            } else {
                dataCol
            }
            while (cursor.moveToNext() && out.size < MEDIASTORE_LIMIT) {
                val name = cursor.getString(nameCol) ?: continue
                if (!showHidden && FileNames.isHiddenName(name)) continue
                val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                val dataPath = if (dataCol >= 0) cursor.getString(dataCol) else null
                // MediaStore.Files includes directory rows (e.g. Download, Telegram, BOOT, EFI with 3.4 KB inode size).
                if (dataPath != null && runCatching { File(dataPath).isDirectory }.getOrDefault(false)) {
                    continue
                }
                if (isFilesCollection && cat != "document" && mediaTypeCol >= 0 && !cursor.isNull(mediaTypeCol)) {
                    val mediaType = cursor.getInt(mediaTypeCol)
                    if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_NONE && mime == null) {
                        continue
                    }
                }
                if (cat == "document" && FileNames.categoryOf(name, mime) != "document") continue
                // MediaStore.DATE_MODIFIED is in SECONDS; normalizeEpoch converts to millis
                // (and leaves already-millisecond values untouched).
                val rawDate = if (dateCol >= 0 && !cursor.isNull(dateCol)) cursor.getLong(dateCol) else 0L
                val rawSize = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else -1L
                out += Entry(
                    uri = ContentUris.withAppendedId(collection, cursor.getLong(idCol)),
                    name = name,
                    isDirectory = false,
                    size = rawSize,
                    modified = FileMetadataFormat.normalizeEpoch(rawDate),
                    mime = mime,
                    path = dataPath ?: (if (pathCol >= 0) cursor.getString(pathCol) ?: "" else "")
                )
            }
        }
        return Capped(out, if (out.size >= MEDIASTORE_LIMIT) MEDIASTORE_LIMIT else 0)
    }

    private fun recursiveSearchEntries(): Capped {
        val dir = currentDir() ?: return Capped(emptyList())
        val out = mutableListOf<Entry>()
        var capped = false
        fun walk(doc: DocumentFile, path: String, depth: Int) {
            if (depth > 12 || out.size >= RECURSIVE_SEARCH_LIMIT) return
            for (child in doc.listFiles()) {
                if (out.size >= RECURSIVE_SEARCH_LIMIT) {
                    capped = true
                    return
                }
                val name = child.name ?: continue
                if (!showHidden && FileNames.isHiddenName(name)) continue
                val childPath = if (path.isEmpty()) name else "$path/$name"
                if (child.isDirectory) {
                    val count = visibleChildCount(runCatching { child.listFiles() }.getOrNull())
                    if (count != null) childCountCache[child.uri.toString()] = count
                }
                if (name.contains(query, ignoreCase = true)) {
                    out += entryOf(child, childPath)
                }
                if (child.isDirectory) walk(child, childPath, depth + 1)
            }
        }
        walk(dir, "", 0)
        if (out.size >= RECURSIVE_SEARCH_LIMIT) capped = true
        return Capped(out, if (capped) RECURSIVE_SEARCH_LIMIT else 0)
    }

    /** Lists every item in the open archive (ZIP / tar / tar.gz / gz), cached per file version. */
    private fun archiveItems(source: Entry): List<ArchiveItemInfo> {
        val key = ArchiveIndexCache.key(source.uri.toString(), source.size, source.modified)
        archiveCache.get(key)?.let { return it }
        val out = mutableListOf<ArchiveItemInfo>()
        iterateArchive(source) { info, _ -> out += info }
        val snapshot = out.toList()
        archiveCache.put(key, snapshot)
        return snapshot
    }

    private fun zipEntries(): List<Entry> {
        val source = zipSource ?: return emptyList()
        val items = archiveItems(source)
        return ArchiveTree.children(items, zipPrefix, query).map { node ->
            Entry(
                uri = Uri.parse("zip://${source.uri.hashCode()}/${node.path}"),
                name = node.name,
                isDirectory = node.isDirectory,
                size = node.size,
                modified = FileMetadataFormat.normalizeEpoch(node.modified),
                mime = null,
                path = node.path,
                zipEntry = node.path,
                compressedSize = node.compressedSize,
                zipChildCount = node.childCount
            )
        }
    }

    private fun renderStorage() {
        runCatching {
            val stat = StatFs(Environment.getDataDirectory().path)
            val total = stat.totalBytes
            val used = total - stat.availableBytes
            binding.txtStorage.text = getString(
                R.string.files_storage,
                FileNames.formatSize(used),
                FileNames.formatSize(total),
                FileNames.usedPercent(used, total)
            )
            binding.barStorage.progress = FileNames.usedPercent(used, total)
        }
    }

    private fun applyFilter() {
        var list = entries
        if (query.isNotEmpty() && mode != Mode.SEARCH && mode != Mode.ZIP) {
            list = list.filter { it.name.contains(query, ignoreCase = true) }
        }
        if (extFilter.isNotEmpty()) {
            list = list.filter {
                it.isDirectory || FileNames.extensionOf(it.name) in extFilter
            }
        }
        visible = if (groupByDate && !gridView) withDateHeaders(list) else list
        binding.txtFilesCount.text = when {
            mode == Mode.TRASH -> TrashPolicy.summary(
                entries.mapNotNull { e ->
                    e.trashId?.let { id -> TrashMeta(id, e.size, e.modified) }
                }
            )
            listCapAt > 0 -> getString(R.string.files_list_capped, listCapAt)
            else -> getString(R.string.files_item_count, visible.count { it.header == null })
        }
        val emptyState = when {
            mode == Mode.TRASH -> R.string.files_trash_empty to R.drawable.ic_empty_trash
            mode == Mode.FAVORITES -> R.string.files_favorites_empty to R.drawable.ic_empty_star
            mode == Mode.HOME || mode == Mode.RECENT ->
                R.string.files_recent_empty to R.drawable.ic_empty_folder
            mode == Mode.BROWSE && stack.isEmpty() ->
                R.string.files_no_root to R.drawable.ic_empty_folder
            entries.isEmpty() -> R.string.files_empty to R.drawable.ic_empty_folder
            else -> R.string.files_no_results to R.drawable.ic_empty_search
        }
        val problemText = listProblemMessage()
        binding.txtFilesEmpty.text = problemText ?: getString(emptyState.first)
        binding.imgFilesEmpty.setImageResource(
            if (problemText != null) R.drawable.ic_lock else emptyState.second
        )
        binding.emptyFilesState.visibility =
            if (visible.isEmpty()) View.VISIBLE else View.GONE
        notifyAdapters()
    }

    /** Friendly Korean reason for a failed folder listing, or null when the folder is fine. */
    private fun listProblemMessage(): String? = when (listProblem) {
        DirListingProblem.NONE -> null
        DirListingProblem.PERMISSION_DENIED -> getString(R.string.files_dir_permission_needed)
        DirListingProblem.RESTRICTED -> getString(R.string.files_dir_restricted)
        DirListingProblem.MISSING -> getString(R.string.files_dir_missing)
        DirListingProblem.UNAVAILABLE -> getString(R.string.files_dir_unavailable)
        DirListingProblem.UNREADABLE -> getString(R.string.files_dir_unreadable)
    }

    private fun withDateHeaders(list: List<Entry>): List<Entry> {
        val now = System.currentTimeMillis()
        val out = mutableListOf<Entry>()
        var lastKey: String? = null
        for (entry in list) {
            val key = if (entry.isDirectory) "folder"
            else FileNames.dateGroupKey(entry.modified, now)
            if (key != lastKey) {
                lastKey = key
                val label = getString(
                    when (key) {
                        "today" -> R.string.files_group_today
                        "week" -> R.string.files_group_week
                        "month" -> R.string.files_group_month
                        "folder" -> R.string.files_folder_meta
                        else -> R.string.files_group_older
                    }
                )
                out += Entry(Uri.EMPTY, label, false, 0, 0, null, header = label)
            }
            out += entry
        }
        return out
    }

    private fun toggleSelected(entry: Entry) {
        if (!selected.remove(entry.uri)) selected.add(entry.uri)
        renderSelection()
        notifyAdapters()
    }

    private fun docsInSelection(): List<Entry> = entries.filter { it.uri in selected }

    private fun withSelectedDocs(block: (List<Entry>) -> Unit) {
        val docs = docsInSelection()
        if (docs.isNotEmpty()) block(docs)
    }

    private fun toggleSelectAll() {
        val selectable = visible.filter { it.header == null }
        if (selectable.isEmpty()) return
        if (selectable.all { it.uri in selected }) {
            selected.clear()
        } else {
            selectable.forEach { selected.add(it.uri) }
        }
        renderSelection()
        notifyAdapters()
    }

    private fun clearSelection() {
        if (selected.isEmpty()) return
        selected.clear()
        renderSelection()
        notifyAdapters()
    }

    /**
     * Applies the selection chrome: only while items are selected the pill header
     * (○ count … 취소) replaces the normal app bar/search/categories and the floating
     * action pill (이동 · 복사 · 공유 · 삭제 · 더보기) floats above the list with the FAB
     * hidden. In normal browsing everything stays clean and checkbox-free.
     */
    private fun renderSelection() {
        val count = selected.size
        val active = count > 0
        val changed = active != selectionChromeShown
        selectionChromeShown = active

        val fabAllowed = mode == Mode.HOME || mode == Mode.BROWSE ||
            mode == Mode.CATEGORY || mode == Mode.SEARCH
        binding.btnFilesFab.visibility = if (!active && fabAllowed) View.VISIBLE else View.GONE

        if (active) {
            binding.appBarFiles.visibility = View.GONE
            binding.dividerAppBar.visibility = View.GONE
            binding.editFilesSearch.visibility = View.GONE
            binding.scrollCategories.visibility = View.GONE
            binding.cardAllFilesAccess.visibility = View.GONE
            binding.panelHome.visibility = View.GONE
            if (changed) animateSelectionChromeIn()

            val selectable = visible.filter { it.header == null }
            val allSelected = selectable.isNotEmpty() && selectable.all { it.uri in selected }
            binding.btnSelectAllToggle.setImageResource(
                if (allSelected) R.drawable.ic_check_circle_filled
                else R.drawable.ic_select_circle_outline
            )
            binding.btnSelectAllToggle.contentDescription = getString(
                if (allSelected) R.string.files_clear_selection else R.string.files_select_all
            )
            binding.txtSelectionCount.text = count.toString()
            binding.txtSelectionCount.contentDescription =
                getString(R.string.files_selected_count, count)
            configureActionBar(docsInSelection())
        } else {
            binding.appBarFiles.visibility = View.VISIBLE
            binding.appBarFiles.alpha = 1f
            binding.dividerAppBar.visibility = View.VISIBLE
            binding.editFilesSearch.visibility = View.VISIBLE
            binding.scrollCategories.visibility = View.VISIBLE
            binding.panelHome.visibility =
                if (mode == Mode.HOME && selected.isEmpty()) View.VISIBLE else View.GONE
            renderAccessBanner()
            if (changed) {
                animateSelectionChromeOut()
            } else {
                hideSelectionChromeImmediately()
            }
        }
    }

    private fun animateSelectionChromeIn() {
        val header = binding.selectionHeader
        header.animate().cancel()
        header.visibility = View.VISIBLE
        header.alpha = 0f
        header.translationY = -dp(14).toFloat()
        header.animate().alpha(1f).translationY(0f).setDuration(180L)
            .setInterpolator(DecelerateInterpolator()).start()

        val bar = binding.barSelectionActions
        bar.animate().cancel()
        bar.visibility = View.VISIBLE
        bar.alpha = 0f
        bar.translationY = dp(20).toFloat()
        bar.animate().alpha(1f).translationY(0f).setDuration(200L)
            .setInterpolator(DecelerateInterpolator()).start()
    }

    private fun animateSelectionChromeOut() {
        val header = binding.selectionHeader
        header.animate().cancel()
        header.animate().alpha(0f).translationY(-dp(14).toFloat()).setDuration(150L)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction {
                header.visibility = View.GONE
                header.alpha = 1f
                header.translationY = 0f
            }.start()

        val bar = binding.barSelectionActions
        bar.animate().cancel()
        bar.animate().alpha(0f).translationY(dp(20).toFloat()).setDuration(150L)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction {
                bar.visibility = View.GONE
                bar.alpha = 1f
                bar.translationY = 0f
            }.start()
    }

    private fun hideSelectionChromeImmediately() {
        val header = binding.selectionHeader
        if (header.visibility == View.VISIBLE) {
            header.animate().cancel()
            header.visibility = View.GONE
            header.alpha = 1f
            header.translationY = 0f
        }
        val bar = binding.barSelectionActions
        if (bar.visibility == View.VISIBLE) {
            bar.animate().cancel()
            bar.visibility = View.GONE
            bar.alpha = 1f
            bar.translationY = 0f
        }
    }

    private fun configureActionBar(docs: List<Entry>) {
        val trashMode = mode == Mode.TRASH
        val zipMode = mode == Mode.ZIP
        val hasFiles = docs.any { !it.isDirectory }
        setActionEnabled(binding.btnActionMove, !trashMode && !zipMode)
        setActionEnabled(binding.btnActionCopy, !trashMode && !zipMode)
        setActionEnabled(binding.btnActionShare, !trashMode && !zipMode && hasFiles)
        setActionEnabled(binding.btnActionDelete, !zipMode)
        setActionEnabled(binding.btnActionMore, true)
    }

    private fun setActionEnabled(view: View, enabled: Boolean) {
        view.isEnabled = enabled
        view.alpha = if (enabled) 1f else 0.35f
    }

    private fun onDeleteAction(docs: List<Entry>) {
        if (mode == Mode.TRASH) {
            confirmDelete(docs)
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_trash_title)
            .setMessage(getString(R.string.files_trash_message, docs.size))
            .setPositiveButton(R.string.files_action_trash) { _, _ -> moveToTrash(docs) }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    /** Bottom-bar 더보기 action sheet: keeps every existing action reachable. */
    private fun showSelectionMoreMenu() {
        val docs = docsInSelection()
        if (docs.isEmpty()) return
        val single = docs.singleOrNull()
        val items = mutableListOf<ActionItem>()
        fun add(
            labelRes: Int,
            iconRes: Int = 0,
            destructive: Boolean = false,
            action: () -> Unit,
        ) {
            items += ActionItem(
                label = getString(labelRes),
                iconRes = iconRes,
                destructive = destructive,
                onClick = action,
            )
        }
        if (mode == Mode.TRASH) {
            add(R.string.files_action_restore, R.drawable.ic_restore) { restoreFromTrash(docs) }
            add(R.string.files_action_delete_permanent, R.drawable.ic_trash, destructive = true) { confirmDelete(docs) }
            add(R.string.files_action_empty_trash, R.drawable.ic_trash, destructive = true) { confirmEmptyTrash() }
        } else if (mode == Mode.ZIP) {
            if (single != null && !single.isDirectory) {
                add(R.string.files_action_open, R.drawable.ic_play_filled) { preview(single) }
                add(R.string.files_action_open_with, R.drawable.ic_open_in_new) { openArchiveEntry(single) }
            }
            add(R.string.files_action_extract, R.drawable.ic_folder_open) { promptExtractSelected(docs) }
            if (single != null) {
                add(R.string.files_action_info, R.drawable.ic_info_circle) { showInfo(single) }
            }
        } else {
            if (single != null && !single.isDirectory) {
                add(R.string.files_action_open, R.drawable.ic_play_filled) { openFile(single) }
                add(R.string.files_action_open_with, R.drawable.ic_open_in_new) { openWith(single) }
                add(R.string.files_action_preview, R.drawable.ic_visibility) { preview(single) }
            }
            add(R.string.files_action_send_waveshare, R.drawable.ic_share_radar) { sendViaWaveShare(docs) }
            if (single != null) {
                add(R.string.files_action_rename, R.drawable.ic_edit) { promptRename(single) }
            } else {
                add(R.string.files_action_batch_rename, R.drawable.ic_edit) { promptBatchRename(docs) }
            }
            add(R.string.files_action_compress, R.drawable.ic_archive) { compress(docs) }
            if (single != null && FileNames.isArchiveName(single.name)) {
                add(R.string.files_action_zip_contents, R.drawable.ic_folder_open) { openZipContents(single) }
                add(R.string.files_action_extract, R.drawable.ic_cat_download) { extract(single) }
            }
            if (single != null && single.isDirectory) {
                add(R.string.files_action_folder_size, R.drawable.ic_folder) { showFolderSize(single) }
            }
            if (single != null) {
                val fav = isFavorite(single.uri)
                add(
                    if (fav) R.string.files_action_unfavorite else R.string.files_action_favorite,
                    R.drawable.ic_star,
                ) { toggleFavorite(single) }
            }
            if (single != null) {
                add(R.string.files_action_info, R.drawable.ic_info_circle) { showInfo(single) }
            }
            add(R.string.files_action_trash, R.drawable.ic_trash) { onDeleteAction(docs) }
            add(R.string.files_action_delete_permanent, R.drawable.ic_trash, destructive = true) { confirmDelete(docs) }
        }
        if (items.isEmpty()) return
        WaveSheet.show(
            activity = this,
            items = items,
            title = single?.name ?: getString(R.string.files_selected_count, docs.size),
        )
    }

    private fun openZipContents(single: Entry) {
        zipDestFsDir = if (mode == Mode.CATEGORY) fsCurrentDir() else null
        zipSource = single
        zipPrefix = ""
        mode = Mode.ZIP
        selected.clear()
        refresh()
    }

    // ---- Breadcrumb chips & floating action menu ----

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun buildCrumbs(): List<Crumb> {
        val home = Crumb(
            getString(R.string.files_breadcrumb_home),
            {
                mode = Mode.HOME
                fsStack.clear()
                selected.clear()
                refresh()
            }
        )
        val crumbs = mutableListOf(home)
        when (mode) {
            Mode.CATEGORY -> {
                val rootInStack = InternalStorage.isRootSeededCategory(category) && fsStack.isNotEmpty()
                val atCategoryRoot = fsStack.isEmpty() || (rootInStack && fsStack.size == 1)
                var categoryClick: (() -> Unit)? = null
                if (!atCategoryRoot) {
                    categoryClick = {
                        val keep = if (rootInStack) 1 else 0
                        while (fsStack.size > keep) fsStack.removeLast()
                        selected.clear()
                        refresh()
                    }
                }
                crumbs += Crumb(categoryLabel(category), categoryClick)
                val start = if (rootInStack) 1 else 0
                for (i in start until fsStack.size) {
                    val targetSize = i + 1
                    val isLast = targetSize == fsStack.size
                    var folderClick: (() -> Unit)? = null
                    if (!isLast) {
                        folderClick = {
                            while (fsStack.size > targetSize) fsStack.removeLast()
                            selected.clear()
                            refresh()
                        }
                    }
                    crumbs += Crumb(fsStack[i].name, folderClick)
                }
            }
            Mode.BROWSE, Mode.SEARCH -> {
                val names = stack.map { uri ->
                    docFrom(uri)?.name ?: getString(R.string.files_folder_meta)
                }
                names.forEachIndexed { index, name ->
                    val targetSize = index + 1
                    val isLast = targetSize == names.size
                    var folderClick: (() -> Unit)? = null
                    if (!isLast) {
                        folderClick = {
                            while (stack.size > targetSize) stack.removeLast()
                            selected.clear()
                            refresh()
                        }
                    }
                    crumbs += Crumb(name, folderClick)
                }
            }
            Mode.ZIP -> {
                val archiveName = zipSource?.name ?: getString(R.string.files_title)
                var archiveClick: (() -> Unit)? = null
                if (zipPrefix.isNotEmpty()) {
                    archiveClick = { zipPrefix = ""; selected.clear(); refresh() }
                }
                crumbs += Crumb(archiveName, archiveClick)
                val segments = zipPrefix.trimEnd('/').split('/').filter { it.isNotEmpty() }
                segments.forEachIndexed { index, segment ->
                    val target = segments.take(index + 1).joinToString("/") + "/"
                    var click: (() -> Unit)? = null
                    if (index != segments.lastIndex) {
                        click = { zipPrefix = target; selected.clear(); refresh() }
                    }
                    crumbs += Crumb(segment, click)
                }
            }
            else -> return emptyList()
        }
        return crumbs
    }

    private fun renderBreadcrumbs() {
        val crumbs = buildCrumbs()
        binding.breadcrumbChips.removeAllViews()
        binding.scrollBreadcrumbs.visibility = if (crumbs.isEmpty()) View.GONE else View.VISIBLE
        if (crumbs.isEmpty()) return
        crumbs.forEachIndexed { index, crumb ->
            if (index > 0) {
                val sep = TextView(this).apply {
                    text = getString(R.string.files_breadcrumb_sep)
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(this@FilesActivity, R.color.ws_text_muted))
                    setPadding(dp(3), 0, dp(3), 0)
                    gravity = Gravity.CENTER_VERTICAL
                }
                binding.breadcrumbChips.addView(
                    sep,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { gravity = Gravity.CENTER_VERTICAL }
                )
            }
            val active = crumb.onClick == null
            val chip = TextView(this).apply {
                text = crumb.label
                textSize = 12f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_VERTICAL
                setTextColor(
                    ContextCompat.getColor(
                        this@FilesActivity,
                        if (active) R.color.ws_accent else R.color.ws_text_secondary
                    )
                )
                setBackgroundResource(
                    if (active) R.drawable.bg_crumb_chip_active else R.drawable.bg_crumb_chip
                )
                setPadding(dp(11), dp(6), dp(11), dp(6))
                isClickable = !active
                isFocusable = !active
                crumb.onClick?.let { click -> setOnClickListener { click() } }
            }
            binding.breadcrumbChips.addView(
                chip,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { gravity = Gravity.CENTER_VERTICAL }
            )
        }
        binding.scrollBreadcrumbs.post { binding.scrollBreadcrumbs.fullScroll(View.FOCUS_RIGHT) }
    }

    private fun showFabMenu() {
        val labels = arrayOf(
            getString(R.string.files_new_folder),
            getString(R.string.files_menu_pick_folder),
            getString(R.string.files_action_send)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_menu_title)
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> promptNewFolder()
                    1 -> rootPicker.launch(rootUri)
                    2 -> startActivity(Intent(this, MainActivity::class.java))
                }
            }
            .show()
    }

    /** Folder where a raw-filesystem "new folder" lands, or null when the SAF root is used. */
    private fun fsCurrentDir(): File? {
        if (mode != Mode.CATEGORY || !allFilesAccess) return null
        if (fsStack.isNotEmpty()) return fsStack.last()
        return when (category) {
            "download" -> LocalFiles.downloadDirectory()
            "document" -> LocalFiles.documentsDirectory()
            "recent" -> LocalFiles.downloadDirectory()
            InternalStorage.CATEGORY -> LocalFiles.externalRoot()
            else -> null
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    /** 기준(날짜/크기/이름/형식)만 바꾸고 방향은 그대로 둔다. */
    private fun selectSortKey(key: SortKey) {
        if (key == sortKey) return
        sortKey = key
        persistSort()
        updateSortUi()
        refresh()
    }

    /** 한 번 누르면 오름차순 ↔ 내림차순만 뒤집는다. 기준은 유지. */
    private fun toggleSortDirection() {
        sortDirection = sortDirection.flipped()
        persistSort()
        updateSortUi()
        refresh()
    }

    private fun persistSort() {
        prefs().edit()
            .putString(KEY_SORT_KEY, sortKey.name)
            .putString(KEY_SORT_DIRECTION, sortDirection.name)
            .apply()
    }

    private fun showSortKeyDialog() {
        val keys = arrayOf(SortKey.DATE, SortKey.SIZE, SortKey.NAME, SortKey.TYPE)
        val labels = arrayOf(
            getString(R.string.files_sort_date),
            getString(R.string.files_sort_size),
            getString(R.string.files_sort_name),
            getString(R.string.files_sort_type)
        )
        val checked = keys.indexOf(sortKey).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_sort_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                selectSortKey(keys[which])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun updateSortUi() {
        binding.btnSortKey.text = getString(
            when (sortKey) {
                SortKey.DATE -> R.string.files_sort_date
                SortKey.SIZE -> R.string.files_sort_size
                SortKey.NAME -> R.string.files_sort_name
                SortKey.TYPE -> R.string.files_sort_type
            }
        )
        val ascending = sortDirection == SortDirection.ASC
        binding.btnSortDirection.setImageResource(
            if (ascending) R.drawable.ic_arrow_upward else R.drawable.ic_arrow_downward
        )
        binding.btnSortDirection.contentDescription = getString(
            if (ascending) R.string.files_sort_ascending else R.string.files_sort_descending
        )
    }

    // ---- Adapters & thumbnails ----

    private fun displayName(entry: Entry): String =
        if (showExtension || entry.isDirectory) entry.name
        else FileNames.baseNameOf(entry.name)

    private fun noneDateLabel(): String = getString(R.string.files_date_none)

    /** Exact localized Korean timestamp under the name: `12월 14일 오후 5:12` / `2025년 4월 23일 오후 10:58`. */
    private fun metaText(entry: Entry): String {
        val date = FileMetadataFormat.formatModified(
            entry.modified, System.currentTimeMillis(), noneDateLabel()
        )
        if (mode != Mode.ZIP) return date
        val saved = ArchiveFormats.savedPercent(entry.size, entry.compressedSize)
        return if (saved != null) {
            getString(R.string.files_archive_meta, date, saved)
        } else date
    }

    /**
     * Direct child count for folders. Local folders were primed on the IO thread;
     * SAF folders are resolved lazily in the background and the list rebinds when done.
     */
    private fun childCountFor(entry: Entry): Int? {
        val key = entry.uri.toString()
        childCountCache[key]?.let { return it }
        val local = fileOf(entry)
        if (local != null) {
            val count = visibleChildCount(runCatching { local.listFiles() }.getOrNull())
            if (count != null) childCountCache[key] = count
            return count
        }
        if (mode == Mode.ZIP || entry.uri.scheme == "zip") return null
        if (!childCountPending.add(key)) return null
        val generation = childCountGeneration
        lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) {
                runCatching {
                    // Single-URI DocumentFiles cannot list children; resolve through the
                    // tree root (or the currently listed tree folder) to get a real count.
                    val treeDoc = if (entry.uri == rootUri) {
                        DocumentFile.fromTreeUri(this@FilesActivity, entry.uri)
                    } else {
                        currentDir()?.listFiles()?.firstOrNull { it.uri == entry.uri }
                    }
                    visibleChildCount(treeDoc?.listFiles())
                }.getOrNull()
            }
            childCountPending.remove(key)
            if (count != null && generation == childCountGeneration) {
                childCountCache[key] = count
                notifyAdapters()
            }
        }
        return null
    }

    /** Right-aligned metadata: folder → direct child count (`5개`), file → exact size (`2.4 MB`). */
    private fun endMetaText(entry: Entry): String = when {
        entry.isDirectory && mode == Mode.ZIP ->
            if (entry.zipChildCount >= 0) {
                FileMetadataFormat.formatChildCount(entry.zipChildCount)
            } else FileMetadataFormat.UNKNOWN
        entry.isDirectory -> FileMetadataFormat.formatChildCount(childCountFor(entry))
        else -> FileMetadataFormat.formatSize(entry.size)
    }

    private fun bindRowState(
        card: com.google.android.material.card.MaterialCardView,
        checked: Boolean
    ) {
        card.setCardBackgroundColor(if (checked) accentSoftColor else cardBgColor)
        card.strokeColor = if (checked) accentColor else strokeColor
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = visible.size
        override fun getItem(position: Int) = visible[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) =
            if (visible[position].header != null) 1 else 0
        override fun isEnabled(position: Int) = visible[position].header == null

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val entry = visible[position]
            if (entry.header != null) {
                val row = if (convertView == null) {
                    ItemFileHeaderBinding.inflate(layoutInflater, parent, false)
                } else ItemFileHeaderBinding.bind(convertView)
                row.txtGroupHeader.text = entry.header
                return row.root
            }
            val row = if (convertView == null) {
                ItemFileBinding.inflate(layoutInflater, parent, false)
            } else ItemFileBinding.bind(convertView)
            val selectionActive = selected.isNotEmpty()
            val isSelected = entry.uri in selected
            row.txtFileIcon.text = iconFor(entry)
            row.txtFileIcon.backgroundTintList = ColorStateList.valueOf(iconTintFor(entry))
            row.txtFileName.text = displayName(entry)
            row.txtFileMeta.text = metaText(entry)
            row.txtFileSize.text = endMetaText(entry)
            bindExtTag(entry, row.txtFileExt)
            row.chkFileSelected.isChecked = isSelected
            row.chkFileSelected.visibility = if (selectionActive) View.VISIBLE else View.GONE
            bindRowState(row.root, isSelected)
            row.root.contentDescription = entry.name
            bindThumbnail(entry, row.imgFileThumb, row.txtFileIcon)
            return row.root
        }
    }

    private val gridAdapter = object : BaseAdapter() {
        override fun getCount() = visible.size
        override fun getItem(position: Int) = visible[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = if (convertView == null) {
                ItemFileGridBinding.inflate(layoutInflater, parent, false)
            } else ItemFileGridBinding.bind(convertView)
            val entry = visible[position]
            val selectionActive = selected.isNotEmpty()
            val isSelected = entry.uri in selected
            row.txtGridIcon.text = iconFor(entry)
            row.txtGridIcon.backgroundTintList = ColorStateList.valueOf(iconTintFor(entry))
            row.txtGridName.text = displayName(entry)
            row.txtGridMeta.text = endMetaText(entry)
            row.imgGridStar.visibility =
                if (!selectionActive && entry.uri.toString() in favoriteUris) View.VISIBLE else View.GONE
            row.chkGridSelected.isChecked = isSelected
            row.chkGridSelected.visibility = if (selectionActive) View.VISIBLE else View.GONE
            bindRowState(row.root, isSelected)
            row.root.contentDescription = entry.name
            bindThumbnail(entry, row.imgGridThumb, row.txtGridIcon)
            return row.root
        }
    }

    private fun hasThumbnailCandidate(entry: Entry): Boolean {
        val category = FileNames.categoryOf(entry.name, entry.mime)
        return !entry.isDirectory && (category == "image" || category == "video") &&
            mode != Mode.ZIP && mode != Mode.TRASH
    }

    /** Color-coded extension micro-tag (PDF, ZIP, APK, MP3, HWP…) on rows without a thumbnail. */
    private fun bindExtTag(entry: Entry, tag: TextView) {
        val ext = FileNames.extensionOf(entry.name).uppercase(Locale.ROOT)
        if (entry.isDirectory || hasThumbnailCandidate(entry) || ext.isEmpty() || mode == Mode.ZIP) {
            tag.visibility = View.GONE
            return
        }
        val category = FileNames.categoryOf(entry.name, entry.mime)
        val (bgRes, fgRes) = when (category) {
            "image" -> R.color.ws_cat_image_bg to R.color.ws_cat_image_fg
            "video" -> R.color.ws_cat_video_bg to R.color.ws_cat_video_fg
            "audio" -> R.color.ws_cat_audio_bg to R.color.ws_cat_audio_fg
            "document" -> R.color.ws_cat_doc_bg to R.color.ws_cat_doc_fg
            "archive" -> R.color.ws_cat_download_bg to R.color.ws_cat_download_fg
            else -> R.color.ws_subtle to R.color.ws_text_secondary
        }
        tag.text = ext.take(4)
        tag.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, bgRes))
        tag.setTextColor(ContextCompat.getColor(this, fgRes))
        tag.visibility = View.VISIBLE
    }

    private fun bindThumbnail(entry: Entry, image: ImageView, icon: TextView) {
        val category = FileNames.categoryOf(entry.name, entry.mime)
        if (entry.isDirectory || (category != "image" && category != "video") ||
            mode == Mode.ZIP || mode == Mode.TRASH
        ) {
            image.visibility = View.GONE
            icon.visibility = View.VISIBLE
            return
        }
        val key = entry.uri.toString()
        image.tag = key
        val cached = thumbCache.get(key)
        if (cached != null) {
            image.setImageBitmap(cached)
            image.visibility = View.VISIBLE
            icon.visibility = View.GONE
            return
        }
        image.visibility = View.GONE
        icon.visibility = View.VISIBLE
        lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                runCatching { loadThumbnail(entry) }.getOrNull()
            }
            if (bitmap != null) {
                thumbCache.put(key, bitmap)
                if (image.tag == key) {
                    image.setImageBitmap(bitmap)
                    image.visibility = View.VISIBLE
                    icon.visibility = View.GONE
                }
            }
        }
    }

    private fun loadThumbnail(entry: Entry): Bitmap? {
        val local = fileOf(entry)
        if (local != null) {
            if (FileNames.categoryOf(entry.name, entry.mime) != "image") return null
            return decodeFileBitmap(local, 192)
        }
        if (Build.VERSION.SDK_INT >= 29) {
            runCatching {
                return contentResolver.loadThumbnail(entry.uri, Size(192, 192), null)
            }
        }
        if (FileNames.categoryOf(entry.name, entry.mime) != "image") return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(entry.uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        } ?: return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 192 &&
            bounds.outHeight / (sample * 2) >= 192
        ) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return contentResolver.openInputStream(entry.uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        }
    }

    private fun iconTintFor(entry: Entry): Int {
        val res = if (entry.isDirectory) R.color.ws_accent_soft else when (FileNames.categoryOf(entry.name, entry.mime)) {
            "image" -> R.color.ws_cat_image_bg
            "video" -> R.color.ws_cat_video_bg
            "audio" -> R.color.ws_cat_audio_bg
            "document" -> R.color.ws_cat_doc_bg
            "archive" -> R.color.ws_cat_download_bg
            else -> R.color.ws_subtle
        }
        return ContextCompat.getColor(this, res)
    }

    private fun iconFor(entry: Entry): String {
        if (entry.isDirectory) return "📁"
        return when (FileNames.categoryOf(entry.name, entry.mime)) {
            "image" -> "🖼"
            "video" -> "🎬"
            "audio" -> "🎵"
            "document" -> if (FileNames.extensionOf(entry.name) == "pdf") "📕" else "📄"
            "archive" -> "🗜"
            else -> if (entry.name.lowercase(Locale.ROOT).endsWith(".apk")) "📦" else "📄"
        }
    }

    private fun formatDate(millis: Long): String =
        FileMetadataFormat.formatFull(millis, noneDateLabel())

    // ---- Options ----

    /** Overflow action sheet behind the app bar "more" button. */
    private fun showMoreMenu() {
        val items = mutableListOf(
            ActionItem(getString(R.string.files_new_folder), R.drawable.ic_add_folder) { promptNewFolder() },
            ActionItem(getString(R.string.files_refresh), R.drawable.ic_refresh) { refresh() },
            ActionItem(getString(R.string.files_home), R.drawable.ic_folder) {
                mode = Mode.HOME
                selected.clear()
                refresh()
            },
            ActionItem(getString(R.string.files_pick_root), R.drawable.ic_device) { rootPicker.launch(rootUri) },
            ActionItem(getString(R.string.files_search_options), R.drawable.ic_search) { showSearchOptions() },
            ActionItem(getString(R.string.files_options), R.drawable.ic_settings) { showOptions() },
        )
        if (mode == Mode.TRASH) {
            items += ActionItem(
                getString(R.string.files_action_empty_trash),
                R.drawable.ic_trash,
                destructive = true,
            ) { confirmEmptyTrash() }
        }
        WaveSheet.show(
            activity = this,
            items = items,
            title = getString(R.string.files_action_more),
        )
    }

    private fun showOptions() {
        // Sort direction now lives on the dedicated sort bar (btnSortDirection), not here.
        val labels = arrayOf(
            getString(R.string.files_opt_hidden),
            getString(R.string.files_opt_extension),
            getString(R.string.files_opt_group_date)
        )
        val checked = booleanArrayOf(showHidden, showExtension, groupByDate)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_options)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton(R.string.action_save) { _, _ ->
                showHidden = checked[0]
                showExtension = checked[1]
                groupByDate = checked[2]
                // Same preference the Settings screen toggles, so both stay in step.
                AppPreferences.setShowHiddenFiles(this, showHidden)
                prefs().edit()
                    .putBoolean(KEY_EXT, showExtension)
                    .putBoolean(KEY_GROUP, groupByDate)
                    .apply()
                refresh()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showSearchOptions() {
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, 0)
        }
        val recursiveBox = CheckBox(this).apply {
            text = getString(R.string.files_opt_recursive)
            isChecked = recursiveSearch
            minHeight = (48 * resources.displayMetrics.density).toInt()
        }
        val extInput = EditText(this).apply {
            hint = getString(R.string.files_opt_ext_filter)
            setText(extFilter.joinToString(","))
            minHeight = (48 * resources.displayMetrics.density).toInt()
        }
        container.addView(recursiveBox)
        container.addView(extInput)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_search_options)
            .setView(container)
            .setPositiveButton(R.string.action_save) { _, _ ->
                recursiveSearch = recursiveBox.isChecked
                extFilter = extInput.text.toString()
                    .split(',', ' ', ';')
                    .map { it.trim().removePrefix(".").lowercase(Locale.ROOT) }
                    .filter { it.isNotEmpty() }
                    .toSet()
                if (recursiveSearch && query.isNotEmpty() && mode == Mode.BROWSE) {
                    mode = Mode.SEARCH
                }
                refresh()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    // ---- Actions ----

    private fun showActions(docs: List<Entry>) {
        val single = docs.singleOrNull()
        val labels = mutableListOf<Pair<Int, () -> Unit>>()
        if (mode == Mode.TRASH) {
            labels += R.string.files_action_restore to { restoreFromTrash(docs) }
            labels += R.string.files_action_delete to { confirmDelete(docs) }
            labels += R.string.files_action_empty_trash to { confirmEmptyTrash() }
        } else if (mode == Mode.ZIP) {
            if (single != null && !single.isDirectory) {
                labels += R.string.files_action_open to { preview(single) }
                labels += R.string.files_action_open_with to { openArchiveEntry(single) }
            }
            labels += R.string.files_action_extract to { promptExtractSelected(docs) }
            if (single != null) {
                labels += R.string.files_action_info to { showInfo(single) }
            }
        } else {
            if (single != null && !single.isDirectory) {
                labels += R.string.files_action_open to { openFile(single) }
                labels += R.string.files_action_open_with to { openWith(single) }
                labels += R.string.files_action_preview to { preview(single) }
            }
            if (single != null && FileNames.isArchiveName(single.name)) {
                labels += R.string.files_action_zip_contents to { openZipContents(single) }
                labels += R.string.files_action_extract to { extract(single) }
            }
            labels += R.string.files_action_send to { sendViaWaveShare(docs) }
            labels += R.string.files_action_share to { shareDocs(docs) }
            labels += R.string.files_action_copy to { setClipboard(docs, cut = false) }
            labels += R.string.files_action_cut to { setClipboard(docs, cut = true) }
            if (single != null) {
                labels += R.string.files_action_rename to { promptRename(single) }
            } else {
                labels += R.string.files_action_batch_rename to { promptBatchRename(docs) }
            }
            if (single != null) {
                val fav = isFavorite(single.uri)
                labels += (if (fav) R.string.files_action_unfavorite
                else R.string.files_action_favorite) to { toggleFavorite(single) }
            }
            labels += R.string.files_action_compress to { compress(docs) }
            if (single != null && single.isDirectory) {
                labels += R.string.files_action_folder_size to { showFolderSize(single) }
            }
            if (single != null) {
                labels += R.string.files_action_info to { showInfo(single) }
            }
            labels += R.string.files_action_trash to { moveToTrash(docs) }
            labels += R.string.files_action_delete to { confirmDelete(docs) }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(single?.name ?: getString(R.string.files_selected_count, docs.size))
            .setItems(labels.map { getString(it.first) }.toTypedArray()) { _, idx ->
                labels[idx].second()
            }
            .show()
    }

    private fun mimeOf(entry: Entry): String = entry.mime
        ?: android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(FileNames.extensionOf(entry.name))
        ?: "*/*"

    private fun openFile(entry: Entry) {
        recordRecent(entry)
        // "열기" prefers the built-in viewer; "다른 앱으로 열기" (openWith) stays external.
        if (ViewerLauncher.fromEntries(this, entries, entry, zipSource?.uri, zipSource?.name)) return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(shareUri(entry), mimeOf(entry))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(intent) }
            .onFailure { toast(getString(R.string.files_no_app)) }
    }

    private fun openWith(entry: Entry) {
        recordRecent(entry)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(shareUri(entry), mimeOf(entry))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            startActivity(Intent.createChooser(intent, getString(R.string.files_action_open_with)))
        }.onFailure { toast(getString(R.string.files_no_app)) }
    }

    private fun preview(entry: Entry) {
        recordRecent(entry)
        // Image files open in the full-screen viewer (swipe, zoom, GIF, SVG, edit).
        if (ViewerLauncher.fromEntries(this, entries, entry, zipSource?.uri, zipSource?.name)) return
        when (FileNames.categoryOf(entry.name, entry.mime)) {
            "image" -> {
                val image = ImageView(this).apply {
                    adjustViewBounds = true
                    contentDescription = entry.name
                }
                MaterialAlertDialogBuilder(this)
                    .setTitle(entry.name)
                    .setView(image)
                    .setPositiveButton(R.string.help_close, null)
                    .show()
                lifecycleScope.launch {
                    val bitmap = withContext(Dispatchers.IO) {
                        runCatching {
                            val local = fileOf(entry)
                            if (local != null) {
                                decodeFileBitmap(local, 1024)
                            } else if (Build.VERSION.SDK_INT >= 29) {
                                contentResolver.loadThumbnail(entry.uri, Size(1024, 1024), null)
                            } else {
                                contentResolver.openInputStream(entry.uri)?.use {
                                    BitmapFactory.decodeStream(it)
                                }
                            }
                        }.getOrNull()
                    }
                    if (bitmap != null) image.setImageBitmap(bitmap)
                }
            }
            "document" -> {
                if (FileNames.extensionOf(entry.name) in setOf("txt", "md", "csv", "log", "json", "xml")) {
                    lifecycleScope.launch {
                        val decoded = withContext(Dispatchers.IO) {
                            runCatching {
                                openEntryInput(entry)?.use { input ->
                                    val head = TextPreviewDecoder.readHead(input)
                                    TextPreviewDecoder.decode(head.bytes, head.truncated)
                                }
                            }.getOrNull()
                        }
                        val text = decoded?.text.orEmpty().ifEmpty {
                            getString(R.string.files_preview_empty)
                        }
                        val message = if (decoded?.truncated == true) {
                            text + "\n\n" + getString(R.string.files_preview_truncated)
                        } else {
                            text
                        }
                        MaterialAlertDialogBuilder(this@FilesActivity)
                            .setTitle(entry.name)
                            .setMessage(message)
                            .setPositiveButton(R.string.help_close, null)
                            .show()
                    }
                } else {
                    openWith(entry)
                }
            }
            else -> toast(getString(R.string.files_preview_unsupported))
        }
    }

    private fun sendViaWaveShare(docs: List<Entry>) {
        val files = docs.filter { !it.isDirectory }
        if (files.isEmpty()) {
            toast(getString(R.string.files_failed, "폴더는 먼저 압축해 주세요"))
            return
        }
        val intent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_SEND_MULTIPLE
            type = "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files.map { shareUri(it) }))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(intent)
    }

    private fun shareDocs(docs: List<Entry>) {
        val files = docs.filter { !it.isDirectory }
        if (files.isEmpty()) {
            toast(getString(R.string.files_failed, "폴더는 먼저 압축해 주세요"))
            return
        }
        val intent = if (files.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = mimeOf(files[0])
                putExtra(Intent.EXTRA_STREAM, shareUri(files[0]))
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files.map { shareUri(it) }))
            }
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(intent, getString(R.string.files_action_share))) }
            .onFailure { toast(getString(R.string.files_no_app)) }
    }

    private fun setClipboard(docs: List<Entry>, cut: Boolean) {
        clipboard = docs
        clipboardCut = cut
        toast(
            getString(
                if (cut) R.string.files_cut_ready else R.string.files_clipboard_ready,
                docs.size
            )
        )
        selected.clear()
        renderSelection()
        notifyAdapters()
        updatePasteButton()
    }

    /** Whether the current folder can receive a paste (SAF browse folder or raw filesystem category folder). */
    private fun pasteTargetAvailable(): Boolean = when (mode) {
        Mode.BROWSE -> currentDir() != null
        Mode.CATEGORY -> fsCurrentDir() != null
        else -> false
    }

    private fun updatePasteButton() {
        binding.btnPaste.visibility =
            if (clipboard.isNotEmpty() && pasteTargetAvailable()) View.VISIBLE else View.GONE
    }

    private fun promptConflictPolicy(onChosen: (ConflictPolicy) -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_conflict_title)
            .setItems(
                arrayOf(
                    getString(R.string.files_conflict_rename),
                    getString(R.string.files_conflict_skip),
                    getString(R.string.files_conflict_overwrite)
                )
            ) { _, idx ->
                onChosen(
                    when (idx) {
                        1 -> ConflictPolicy.SKIP
                        2 -> ConflictPolicy.OVERWRITE
                        else -> ConflictPolicy.RENAME
                    }
                )
            }
            .show()
    }

    private fun paste(policy: ConflictPolicy) {
        val sources = clipboard
        val cut = clipboardCut
        if (sources.isEmpty()) return
        if (mode == Mode.CATEGORY) {
            val fsDest = fsCurrentDir()
            if (fsDest == null) {
                toast(getString(R.string.files_failed, ""))
                return
            }
            // Canonical paths, so a symlinked destination cannot sneak a folder into itself.
            val intoItself = sources.any { entry ->
                val src = fileOf(entry) ?: return@any false
                entry.isDirectory && LocalCopyGuard.isSameOrInside(src, fsDest)
            }
            if (intoItself) {
                toast(getString(R.string.files_failed, "폴더를 자기 안에 붙여넣을 수 없어요"))
                return
            }
            runWork { pasteToLocalDir(fsDest, sources, cut, policy) }
            clipboard = emptyList()
            clipboardCut = false
            updatePasteButton()
            return
        }
        val dest = currentDir() ?: return
        val destKey = dest.uri.toString()
        // Compare normalized SAF document ids (not raw URI strings: '/' in a document id is
        // percent-encoded, so a plain prefix test let "paste a folder into itself" through).
        if (sources.any { SafUriRules.wouldCopyFolderIntoItself(it.uri.toString(), it.isDirectory, destKey) }) {
            toast(getString(R.string.files_failed, "폴더를 자기 안에 붙여넣을 수 없어요"))
            return
        }
        runWork {
            var ok = 0
            for (entry in sources) {
                val copied = runCatching {
                    val local = fileOf(entry)
                    if (local != null) copyLocalInto(local, dest, entry.name, policy)
                    else docFrom(entry.uri)?.let { copyInto(it, dest, policy) } == true
                }.getOrDefault(false)
                if (copied) {
                    ok++
                    if (cut) deleteEntry(entry)
                }
            }
            ok
        }
        clipboard = emptyList()
        clipboardCut = false
        updatePasteButton()
    }

    /** Pastes clipboard entries into a raw filesystem folder (Download/Documents category). */
    private fun pasteToLocalDir(
        destDir: File,
        sources: List<Entry>,
        cut: Boolean,
        policy: ConflictPolicy
    ): Int {
        var ok = 0
        for (entry in sources) {
            val copied = runCatching {
                val existing = runCatching { destDir.list()?.toList() }.getOrNull().orEmpty()
                val name = resolveConflictName(existing, entry.name, policy) ?: return@runCatching false
                val target = File(destDir, name)
                val srcLocal = fileOf(entry)
                // Refuse BEFORE any overwrite delete when source and target overlap by
                // canonical path: same folder (target == source), target inside the source,
                // or source inside the target. Deleting first and comparing afterwards is
                // exactly how a same-folder overwrite paste used to eat the original.
                // SAF sources get the same check where their document id maps to a local path.
                val sourceFile = srcLocal ?: safLocalFileOf(entry.uri)
                if (sourceFile != null && LocalCopyGuard.overlaps(sourceFile, target)) {
                    return@runCatching false
                }
                // Overwrite via staging: copy beside the target first and swap only
                // after a verified copy, so a failed copy leaves the existing file
                // (which may be the unmapped SAF source itself) intact instead of
                // deleting it first and losing both.
                val staging = if (policy == ConflictPolicy.OVERWRITE && target.exists()) {
                    File(destDir, ".waveshare-staging-" + java.util.UUID.randomUUID())
                } else {
                    null
                }
                val copyTarget = staging ?: target
                val done = if (srcLocal != null) {
                    copyLocalToFile(srcLocal, copyTarget)
                } else {
                    val doc = docFrom(entry.uri) ?: return@runCatching false
                    copyDocToFile(doc, copyTarget)
                }
                if (!done) {
                    staging?.let { runCatching { it.deleteRecursively() } }
                    return@runCatching false
                }
                if (staging != null && !swapStagedIntoPlace(staging, target)) {
                    runCatching { staging.deleteRecursively() }
                    return@runCatching false
                }
                if (done && cut && srcLocal != null) {
                    runCatching { srcLocal.deleteRecursively() }
                }
                done
            }.getOrDefault(false)
            if (copied) {
                ok++
                if (cut && fileOf(entry) == null) deleteEntry(entry)
            }
        }
        return ok
    }

    /**
     * Swaps a verified staging copy onto [target]: the old target moves to a backup
     * name first and is restored if the staging rename fails, so the target is never
     * simply deleted before its replacement is in place.
     */
    private fun swapStagedIntoPlace(staging: File, target: File): Boolean {
        if (!target.exists()) return staging.renameTo(target)
        val backup = File(
            target.parentFile,
            ".waveshare-backup-" + java.util.UUID.randomUUID()
        )
        if (!target.renameTo(backup)) return false
        if (!staging.renameTo(target)) {
            runCatching { backup.renameTo(target) }
            return false
        }
        runCatching { backup.deleteRecursively() }
        return true
    }

    /**
     * SAF overwrite via staging: [copy] writes under a temporary name in [destDir]
     * and only a verified copy replaces the existing [name]. A failed copy leaves
     * the existing document untouched (it may be the source itself when the
     * provider's ids cannot be mapped to a local path for the overlap check).
     */
    private fun safStagingSwap(
        destDir: DocumentFile,
        name: String,
        copy: (String) -> Boolean
    ): Boolean {
        val stagingName = ".waveshare-staging-" + java.util.UUID.randomUUID()
        if (!copy(stagingName)) {
            destDir.findFile(stagingName)?.let { deleteRecursive(it) }
            return false
        }
        val existing = destDir.findFile(name)
        if (existing != null && !deleteRecursive(existing)) {
            destDir.findFile(stagingName)?.let { deleteRecursive(it) }
            return false
        }
        val staged = destDir.findFile(stagingName) ?: return false
        if (staged.renameTo(name)) return true
        deleteRecursive(staged)
        return false
    }

    private fun promptRename(entry: Entry) {
        val input = EditText(this).apply {
            setText(entry.name)
            setSelection(text.length)
            minHeight = (48 * resources.displayMetrics.density).toInt()
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_rename_title)
            .setView(input)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val newName = FileNames.sanitizeNewName(input.text.toString())
                if (newName.isEmpty() || newName == entry.name) return@setPositiveButton
                runWork { if (renameEntry(entry, newName)) 1 else 0 }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun promptBatchRename(docs: List<Entry>) {
        val input = EditText(this).apply {
            hint = getString(R.string.files_batch_rename_hint)
            setText("{name}_{n}")
            minHeight = (48 * resources.displayMetrics.density).toInt()
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_batch_rename_title)
            .setMessage(R.string.files_batch_rename_hint)
            .setView(input)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val pattern = input.text.toString().trim()
                if (pattern.isEmpty()) return@setPositiveButton
                val pad = if (docs.size >= 100) 3 else if (docs.size >= 10) 2 else 0
                runWork {
                    var ok = 0
                    docs.forEachIndexed { index, entry ->
                        val newName = FileNames.batchRenameName(pattern, entry.name, index + 1, pad)
                        if (newName.isNotEmpty() && newName != entry.name &&
                            renameEntry(entry, newName)
                        ) ok++
                    }
                    ok
                }
                selected.clear()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    /**
     * Renames a MediaStore / other non-document content:// row through the ContentResolver.
     * DocumentsProvider documents use DocumentsContract.renameDocument instead.
     */
    private fun renameContentRow(uri: Uri, newName: String): Boolean = runCatching {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, newName) }
        contentResolver.update(uri, values, null, null) > 0
    }.getOrDefault(false)

    private fun renameEntry(entry: Entry, newName: String): Boolean = runCatching {
        val local = fileOf(entry)
        if (local != null) {
            val target = File(local.parentFile, newName)
            if (target.exists()) {
                false
            } else {
                // MediaStore rows carry a DATA path too: when the raw rename is refused (Android
                // 11+ scoped storage without all-files access) fall back to the ContentResolver.
                local.renameTo(target) ||
                    (entry.uri.scheme == "content" &&
                        !SafUriRules.isDocumentUri(entry.uri.toString()) &&
                        renameContentRow(entry.uri, newName))
            }
        } else if (SafUriRules.isDocumentUri(entry.uri.toString())) {
            val renamed = DocumentsContract.renameDocument(contentResolver, entry.uri, newName)
            renamed != null || docFrom(entry.uri)?.renameTo(newName) == true
        } else {
            // MediaStore / other non-document content:// rows are not DocumentsProvider
            // documents: DocumentsContract.renameDocument cannot rename them, so update the
            // row's display name through the ContentResolver instead.
            renameContentRow(entry.uri, newName)
        }
    }.getOrDefault(false)

    private fun deleteEntryWithReason(entry: Entry): String? {
        val local = fileOf(entry)
        if (local != null) {
            val target = resolveActualLocalFile(local)
            if (target == null) {
                // Ghost MediaStore row whose underlying file no longer exists.
                if (entry.uri.scheme == "content") {
                    val removed = runCatching { contentResolver.delete(entry.uri, null, null) }.getOrDefault(0)
                    if (removed > 0) return null
                }
                return "파일을 찾을 수 없어요 (이미 삭제되었거나 파일명이 손상됐어요: ${entry.name})"
            }
            val deleted = runCatching { target.deleteRecursively() }.getOrElse { ex ->
                return friendlyError(ex, "삭제")
            }
            if (deleted) {
                if (entry.uri.scheme == "content") {
                    runCatching { contentResolver.delete(entry.uri, null, null) }
                }
                return null
            }
            // Raw delete refused (Android 11+ scoped storage without all-files access): for a
            // MediaStore row let the ContentResolver delete the item instead.
            if (entry.uri.scheme == "content" && !SafUriRules.isDocumentUri(entry.uri.toString())) {
                val removed = runCatching { contentResolver.delete(entry.uri, null, null) }.getOrDefault(0)
                if (removed > 0) return null
            }
            return if (!target.canWrite() && target.parentFile?.canWrite() == false) {
                "쓰기 권한이 없어요. 설정에서 '모든 파일 접근' 권한을 확인해 주세요."
            } else {
                "파일 시스템에서 삭제가 거부됐어요 (다른 앱이 사용 중이거나 파일명이 손상되었을 수 있어요)."
            }
        }
        // Branch on the URI kind: DocumentFile.fromSingleUri returns a non-null wrapper for
        // ANY content:// URI, so the old `docFrom(entry.uri) != null` test swallowed MediaStore
        // rows (their delete() always fails) and the ContentResolver fallback was unreachable.
        if (SafUriRules.isDocumentUri(entry.uri.toString())) {
            val doc = docFrom(entry.uri)
            if (doc != null) {
                return if (deleteRecursive(doc)) null else "저장소 문서 삭제에 실패했어요. 폴더 권한을 다시 확인해 주세요."
            }
        }
        if (entry.uri.scheme == "content") {
            return runCatching {
                val rows = contentResolver.delete(entry.uri, null, null)
                if (rows > 0) null else "삭제할 수 없는 항목이에요 (파일이 이미 없거나 권한이 없어요)."
            }.getOrElse { friendlyError(it, "삭제") }
        }
        return "지원하지 않는 파일 경로예요 (${entry.uri.scheme ?: "unknown"})."
    }

    private fun deleteEntry(entry: Entry): Boolean = deleteEntryWithReason(entry) == null

    /**
     * Resolves a local file safely. Handles broken/non-UTF-8 filenames by matching the exact
     * OS directory entry returned by [File.listFiles] (no fuzzy guessing).
     */
    private fun resolveActualLocalFile(local: File): File? {
        if (local.exists()) return local
        val parent = local.parentFile ?: return null
        val children = runCatching { parent.listFiles() }.getOrNull() ?: return null
        return children.firstOrNull { it.name == local.name || it.absolutePath == local.absolutePath }
    }

    private fun friendlyError(error: Throwable, action: String): String {
        val raw = error.message?.takeIf { it.isNotBlank() }
        return when (error) {
            is SecurityException -> "$action 권한이 없어요. 설정에서 '모든 파일 접근' 권한을 허용해 주세요."
            is java.io.FileNotFoundException -> "파일을 찾을 수 없어요 (이미 삭제되었거나 파일명이 손상됐어요)."
            is java.io.IOException -> "$action 중 입출력 오류가 났어요" + (raw?.let { ": $it" } ?: ".")
            else -> "$action 실패" + (raw?.let { ": $it" } ?: ".")
        }
    }

    /**
     * Verified local copy (see [LocalCopyGuard.copyLocal]): an unreadable folder, a failed
     * mkdirs, or a copied tree whose file count / bytes differ from the source all fail.
     * Every caller that deletes the original afterwards (cut-paste, trash, restore) gates
     * that deletion on this returning true.
     */
    private fun copyLocalToFile(source: File, target: File): Boolean =
        LocalCopyGuard.copyLocal(source, target)

    /** Local path behind a SAF document URI where knowable (ExternalStorageProvider ids). */
    private fun safLocalFileOf(uri: Uri): File? = LocalCopyGuard.safDocumentIdToLocalFile(
        SafUriRules.documentIdOf(uri.toString()),
        Environment.getExternalStorageDirectory()
    )

    /**
     * True when pasting [sourceUri] onto the SAF child [name] of [destDir] would overlap the
     * source itself (same document, target inside source, or source inside target). Compared
     * by document id within one authority, and by mapped local path where both sides map.
     * Checked before any overwrite delete.
     */
    private fun safTargetOverlapsSource(sourceUri: Uri, destDir: DocumentFile, name: String): Boolean {
        val targetId = LocalCopyGuard.safTargetDocumentId(
            SafUriRules.documentIdOf(destDir.uri.toString()), name
        )
        if (sourceUri.authority == destDir.uri.authority &&
            LocalCopyGuard.documentIdsOverlap(
                SafUriRules.documentIdOf(sourceUri.toString()), targetId
            )
        ) {
            return true
        }
        val sourceFile = safLocalFileOf(sourceUri) ?: return false
        val targetFile = LocalCopyGuard.safDocumentIdToLocalFile(
            targetId, Environment.getExternalStorageDirectory()
        ) ?: return false
        return LocalCopyGuard.overlaps(sourceFile, targetFile)
    }

    /** Same overlap check for a local [source] pasted onto the SAF child [name] of [destDir]. */
    private fun safTargetOverlapsLocal(source: File, destDir: DocumentFile, name: String): Boolean {
        val targetId = LocalCopyGuard.safTargetDocumentId(
            SafUriRules.documentIdOf(destDir.uri.toString()), name
        )
        val targetFile = LocalCopyGuard.safDocumentIdToLocalFile(
            targetId, Environment.getExternalStorageDirectory()
        ) ?: return false
        return LocalCopyGuard.overlaps(source, targetFile)
    }

    /**
     * Structure/count check between a SAF document tree and a local tree. File lengths must
     * match whenever the provider reports one (> 0); a reported 0 is treated as "unknown"
     * (the write-side byte count is verified separately during the copy).
     *
     * Child matching is bounded (see [LocalCopyGuard]): exact-name children are paired and
     * confirmed first with no fallback search, and only renamed leftovers are matched
     * loosely — files by length counts, folders by child-count bucket with a shared
     * failed-candidate [budget]. Trying every same-size candidate recursively instead
     * would re-scan look-alike subtrees combinatorially in a crowded folder. Recursion
     * deeper than [LocalCopyGuard.MAX_VERIFY_DEPTH] fails the check (original kept)
     * rather than risking a stack overflow on a pathological tree.
     */
    private fun verifyDocLocalMatch(
        doc: DocumentFile,
        local: File,
        depth: Int = 0,
        budget: LocalCopyGuard.VerifyBudget = LocalCopyGuard.VerifyBudget()
    ): Boolean = runCatching {
        if (depth > LocalCopyGuard.MAX_VERIFY_DEPTH) return@runCatching false
        if (!local.exists() || doc.isDirectory != local.isDirectory) return@runCatching false
        if (!doc.isDirectory) {
            val docLength = doc.length()
            return@runCatching docLength <= 0L || docLength == local.length()
        }
        val docChildren = doc.listFiles()
        val localChildren = local.listFiles() ?: return@runCatching false
        if (docChildren.size != localChildren.size) return@runCatching false
        val pairing = LocalCopyGuard.pairExactNames(
            docChildren.map { it.name },
            localChildren.map { it.name }
        )
        // Exact-name pairs are final: a mismatch fails here, no other candidate is tried.
        val exactMatch = pairing.pairs.all { (docIndex, localIndex) ->
            verifyDocLocalMatch(docChildren[docIndex], localChildren[localIndex], depth + 1, budget)
        }
        if (!exactMatch) return@runCatching false
        // Renamed leftovers only (a provider may append an extension for the MIME type):
        // files match by length counts, folders by bounded candidate trials.
        val remainingDocs = pairing.remainingSource.map { docChildren[it] }
        val remainingLocals = pairing.remainingTarget.map { localChildren[it] }
        val (docDirs, docFiles) = remainingDocs.partition { it.isDirectory }
        val (localDirs, localFiles) = remainingLocals.partition { it.isDirectory }
        if (docDirs.size != localDirs.size || docFiles.size != localFiles.size) {
            return@runCatching false
        }
        LocalCopyGuard.renamedFilesMatch(
            docFiles.map { it.length().takeIf { length -> length > 0L } },
            localFiles.map { it.length() }
        ) && LocalCopyGuard.matchRenamedDirectories(
            docDirs,
            localDirs,
            sourceSignature = { it.listFiles().size },
            // An unreadable local folder gets a signature nothing can match.
            targetSignature = { it.listFiles()?.size ?: -1 },
            budget = budget
        ) { docDir, localDir ->
            verifyDocLocalMatch(docDir, localDir, depth + 1, budget)
        }
    }.getOrDefault(false)

    /**
     * Structure/count check between two SAF document trees (lengths compared when
     * reported), with the same bounded child matching as [verifyDocLocalMatch].
     */
    private fun verifyDocDocMatch(
        source: DocumentFile,
        target: DocumentFile,
        depth: Int = 0,
        budget: LocalCopyGuard.VerifyBudget = LocalCopyGuard.VerifyBudget()
    ): Boolean = runCatching {
        if (depth > LocalCopyGuard.MAX_VERIFY_DEPTH) return@runCatching false
        if (source.isDirectory != target.isDirectory) return@runCatching false
        if (!source.isDirectory) {
            val sourceLength = source.length()
            val targetLength = target.length()
            return@runCatching sourceLength <= 0L || targetLength <= 0L ||
                sourceLength == targetLength
        }
        val sourceChildren = source.listFiles()
        val targetChildren = target.listFiles()
        if (sourceChildren.size != targetChildren.size) return@runCatching false
        val pairing = LocalCopyGuard.pairExactNames(
            sourceChildren.map { it.name },
            targetChildren.map { it.name }
        )
        val exactMatch = pairing.pairs.all { (sourceIndex, targetIndex) ->
            verifyDocDocMatch(
                sourceChildren[sourceIndex], targetChildren[targetIndex], depth + 1, budget
            )
        }
        if (!exactMatch) return@runCatching false
        val remainingSources = pairing.remainingSource.map { sourceChildren[it] }
        val remainingTargets = pairing.remainingTarget.map { targetChildren[it] }
        val (sourceDirs, sourceFiles) = remainingSources.partition { it.isDirectory }
        val (targetDirs, targetFiles) = remainingTargets.partition { it.isDirectory }
        if (sourceDirs.size != targetDirs.size || sourceFiles.size != targetFiles.size) {
            return@runCatching false
        }
        LocalCopyGuard.renamedFilesMatch(
            sourceFiles.map { it.length().takeIf { length -> length > 0L } },
            targetFiles.map { it.length().takeIf { length -> length > 0L } }
        ) && LocalCopyGuard.matchRenamedDirectories(
            sourceDirs,
            targetDirs,
            sourceSignature = { it.listFiles().size },
            targetSignature = { it.listFiles().size },
            budget = budget
        ) { sourceDir, targetDir ->
            verifyDocDocMatch(sourceDir, targetDir, depth + 1, budget)
        }
    }.getOrDefault(false)

    /** Copies a raw filesystem file/folder into a SAF [destDir] (clipboard paste target). */
    private fun copyLocalInto(
        src: File,
        destDir: DocumentFile,
        displayName: String,
        policy: ConflictPolicy
    ): Boolean = copyLocalInto(src, destDir, displayName, policy, verify = true)

    private fun copyLocalInto(
        src: File,
        destDir: DocumentFile,
        displayName: String,
        policy: ConflictPolicy,
        verify: Boolean,
        depth: Int = 0,
        budget: LocalCopyGuard.CopyBudget = LocalCopyGuard.CopyBudget(),
        ancestors: Set<String> = emptySet()
    ): Boolean {
        if (!budget.tryEnter(depth)) return false
        val self = LocalCopyGuard.canonicalPath(src)
        if (self in ancestors) return false
        val name = resolveConflictName(existingNames(destDir), displayName, policy) ?: return false
        // Never let an overwrite delete (or a copy write into) the source itself.
        if (safTargetOverlapsLocal(src, destDir, name)) return false
        if (policy == ConflictPolicy.OVERWRITE && destDir.findFile(name) != null) {
            return safStagingSwap(destDir, name) { stagingName ->
                copyLocalInto(
                    src, destDir, stagingName, ConflictPolicy.RENAME,
                    verify, depth, budget, ancestors
                )
            }
        }
        if (!src.exists()) return false
        return if (src.isDirectory) {
            // Snapshot the children BEFORE creating the destination folder: if the destination
            // ends up inside the source (folder pasted into itself/descendant), listing after
            // the create would keep discovering the folder we just made and recurse forever.
            // A null listing is a failure, not an empty folder.
            val children = src.listFiles() ?: return false
            val newDir = destDir.createDirectory(name) ?: return false
            children.all { child ->
                copyLocalInto(child, newDir, child.name, policy, verify = false, depth + 1, budget, ancestors + self)
            } && (!verify || verifyDocLocalMatch(newDir, src))
        } else {
            val newFile = destDir.createFile(
                mimeFromName(src.name) ?: "application/octet-stream", name
            ) ?: return false
            val output = contentResolver.openOutputStream(newFile.uri) ?: return false
            val expectedBytes = src.length()
            val copiedBytes = runCatching {
                src.inputStream().use { input -> output.use { out -> input.copyTo(out) } }
            }.getOrNull() ?: return false
            copiedBytes == expectedBytes && (!verify || verifyDocLocalMatch(newFile, src))
        }
    }

    private fun promptNewFolder() {
        val fsDir = fsCurrentDir()
        if (fsDir != null) {
            promptNewLocalFolder(fsDir)
            return
        }
        val dest = currentDir()
        if (dest == null || mode != Mode.BROWSE) {
            if (rootUri == null) rootPicker.launch(null)
            else {
                mode = Mode.BROWSE
                if (stack.isEmpty()) rootUri?.let { stack.addLast(it) }
                refresh()
            }
            return
        }
        val input = EditText(this).apply {
            minHeight = (48 * resources.displayMetrics.density).toInt()
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_new_folder_title)
            .setView(input)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val raw = FileNames.sanitizeNewName(input.text.toString())
                if (raw.isEmpty()) return@setPositiveButton
                runWork {
                    val name = FileNames.uniqueName(existingNames(dest), raw)
                    if (dest.createDirectory(name) != null) 1 else 0
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun promptNewLocalFolder(parent: File) {
        val input = EditText(this).apply {
            minHeight = (48 * resources.displayMetrics.density).toInt()
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_new_folder_title)
            .setView(input)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val raw = FileNames.sanitizeNewName(input.text.toString())
                if (raw.isEmpty()) return@setPositiveButton
                runWork {
                    val existing = parent.listFiles()?.map { it.name }.orEmpty()
                    val name = FileNames.uniqueName(existing, raw)
                    if (File(parent, name).mkdirs()) 1 else 0
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun confirmDelete(docs: List<Entry>) {
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_delete_title)
            .setMessage(
                getString(R.string.files_delete_message, docs.size) + "\n" +
                    getString(R.string.files_delete_choice)
            )
            .setPositiveButton(R.string.files_action_delete) { _, _ ->
                runWork {
                    var ok = 0
                    for (entry in docs) {
                        val done = if (mode == Mode.TRASH && entry.trashId != null) {
                            deleteTrashItem(entry.trashId)
                        } else {
                            deleteEntry(entry)
                        }
                        if (done) ok++
                    }
                    ok
                }
                selected.clear()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.show()
        WaveDialogs.markPositiveDanger(dialog)
    }

    private fun showInfo(entry: Entry) {
        if (mode == Mode.ZIP) {
            val saved = ArchiveFormats.savedPercent(entry.size, entry.compressedSize)
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.files_info_title)
                .setMessage(
                    getString(
                        R.string.files_archive_info_body,
                        entry.name,
                        entry.path,
                        if (entry.isDirectory) getString(R.string.files_folder_meta)
                        else mimeOf(entry),
                        if (entry.size >= 0) FileMetadataFormat.formatSize(entry.size) else "-",
                        if (entry.compressedSize >= 0) {
                            FileMetadataFormat.formatSize(entry.compressedSize)
                        } else "-",
                        if (saved != null) "$saved%" else "-",
                        formatDate(entry.modified)
                    )
                )
                .setPositiveButton(R.string.help_close, null)
                .show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_info_title)
            .setMessage(
                getString(
                    R.string.files_info_body2,
                    entry.name,
                    entry.path.ifEmpty { entry.uri.toString() },
                    if (entry.isDirectory) getString(R.string.files_folder_meta)
                    else mimeOf(entry),
                    if (entry.isDirectory) "-" else FileMetadataFormat.formatSize(entry.size),
                    formatDate(entry.modified)
                )
            )
            .setPositiveButton(R.string.help_close, null)
            .show()
    }

    private fun showFolderSize(entry: Entry) {
        runWork {
            var files = 0
            var folders = 0
            var bytes = 0L
            val local = fileOf(entry)
            if (local != null) {
                fun walkLocal(dir: File) {
                    dir.listFiles()?.forEach { child ->
                        if (child.isDirectory) {
                            folders++
                            walkLocal(child)
                        } else {
                            files++
                            bytes += child.length().coerceAtLeast(0)
                        }
                    }
                }
                walkLocal(local)
            } else {
                fun walk(doc: DocumentFile) {
                    for (child in doc.listFiles()) {
                        if (child.isDirectory) {
                            folders++
                            walk(child)
                        } else {
                            files++
                            bytes += child.length().coerceAtLeast(0)
                        }
                    }
                }
                docFrom(entry.uri)?.let { walk(it) }
            }
            withContext(Dispatchers.Main) {
                MaterialAlertDialogBuilder(this@FilesActivity)
                    .setTitle(R.string.files_action_folder_size)
                    .setMessage(
                        getString(
                            R.string.files_folder_size_body,
                            entry.name, files, folders, FileNames.formatSize(bytes)
                        )
                    )
                    .setPositiveButton(R.string.help_close, null)
                    .show()
            }
            1
        }
    }

    // ---- Archives: ZIP / tar / tar.gz / gz browse, extract, compress ----

    /** A pending extraction: whole archive when [selectedPaths] is null. */
    private data class PendingExtract(
        val source: Entry,
        val selectedPaths: Set<String>?
    )

    /**
     * Streams every item in [source]. The handler receives item info and a
     * reader for its data; unread data is skipped automatically.
     * Returns the number of items seen. Zip-slip entries are filtered by
     * callers via [FileNames.safeZipEntrySegments].
     */
    private fun iterateArchive(
        source: Entry,
        handler: (ArchiveItemInfo, (ByteArray) -> Int) -> Unit
    ): Int {
        var seen = 0
        fun counted(info: ArchiveItemInfo, read: (ByteArray) -> Int) {
            if (++seen > MAX_ZIP_ENTRIES) {
                throw IllegalStateException(getString(R.string.files_zip_too_large))
            }
            handler(info, read)
        }
        when (ArchiveFormats.kindOf(source.name)) {
            ArchiveKind.ZIP -> {
                val charsetName = ZipEncoding.detectCharset(
                    { openEntryInput(source) }, Build.VERSION.SDK_INT
                )
                val input = openEntryInput(source) ?: return 0
                ZipEncoding.openZipStream(input, charsetName, Build.VERSION.SDK_INT).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        val name = ZipEncoding.normalizeEntryName(entry.name)
                        counted(
                            ArchiveItemInfo(
                                path = name,
                                isDirectory = entry.isDirectory,
                                size = entry.size,
                                compressedSize = entry.compressedSize,
                                modified = entry.time
                            )
                        ) { buffer -> zip.read(buffer) }
                        zip.closeEntry()
                    }
                }
            }
            ArchiveKind.TAR, ArchiveKind.TAR_GZ -> {
                val raw = openEntryInput(source) ?: return 0
                val input = if (ArchiveFormats.kindOf(source.name) == ArchiveKind.TAR_GZ) {
                    GZIPInputStream(raw.buffered())
                } else raw
                input.use { stream ->
                    val tar = TarReader(stream)
                    while (true) {
                        val info = tar.next() ?: break
                        counted(info) { buffer -> tar.read(buffer) }
                    }
                }
            }
            ArchiveKind.GZ -> {
                val raw = openEntryInput(source) ?: return 0
                GZIPInputStream(raw.buffered()).use { gzip ->
                    counted(
                        ArchiveItemInfo(
                            path = ArchiveFormats.gzipInnerName(source.name),
                            isDirectory = false,
                            size = -1L,
                            compressedSize = source.size,
                            modified = source.modified
                        )
                    ) { buffer -> gzip.read(buffer) }
                }
            }
            ArchiveKind.NONE -> return 0
        }
        return seen
    }

    private fun compress(docs: List<Entry>) {
        val labels = arrayOf(
            getString(R.string.files_compress_fast),
            getString(R.string.files_compress_normal),
            getString(R.string.files_compress_max)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_compress_level_title)
            .setItems(labels) { _, which ->
                val level = when (which) {
                    0 -> CompressLevel.FAST
                    2 -> CompressLevel.MAX
                    else -> CompressLevel.NORMAL
                }
                compressWithLevel(docs, level)
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun compressWithLevel(docs: List<Entry>, level: CompressLevel) {
        val base = if (docs.size == 1) {
            FileNames.baseNameOf(docs[0].name).ifEmpty { "archive" }
        } else "WaveShare"
        if (mode == Mode.CATEGORY) {
            val fsDest = fsCurrentDir()
            if (fsDest == null) {
                toast(getString(R.string.files_failed, getString(R.string.files_archive_move_first)))
                return
            }
            runArchiveWork(R.string.files_action_compress) { progress, cancelled ->
                val existing = runCatching { fsDest.list()?.toList() }.getOrNull().orEmpty()
                val zipFile = File(fsDest, FileNames.uniqueName(existing, "$base.zip"))
                try {
                    ZipOutputStream(zipFile.outputStream().buffered()).use { zip ->
                        zip.setLevel(level.deflateLevel)
                        val total = countCompressItems(docs)
                        var done = 0
                        for (entry in docs) {
                            val local = fileOf(entry)
                            if (local != null) {
                                addFileToZip(zip, local, entry.name, cancelled) {
                                    progress(++done, total)
                                }
                            } else {
                                docFrom(entry.uri)?.let {
                                    addToZip(zip, it, entry.name, cancelled) {
                                        progress(++done, total)
                                    }
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    zipFile.delete()
                    throw e
                }
                1
            }
            clearSelection()
            return
        }
        val dest = currentDir()
        if (dest == null || mode != Mode.BROWSE) {
            toast(getString(R.string.files_failed, getString(R.string.files_archive_move_first)))
            return
        }
        runArchiveWork(R.string.files_action_compress) { progress, cancelled ->
            val zipName = FileNames.uniqueName(existingNames(dest), "$base.zip")
            val zipFile = dest.createFile("application/zip", zipName) ?: return@runArchiveWork 0
            try {
                val out = contentResolver.openOutputStream(zipFile.uri)
                    ?: return@runArchiveWork 0
                ZipOutputStream(out.buffered()).use { zip ->
                    zip.setLevel(level.deflateLevel)
                    val total = countCompressItems(docs)
                    var done = 0
                    for (entry in docs) {
                        docFrom(entry.uri)?.let {
                            addToZip(zip, it, entry.name, cancelled) {
                                progress(++done, total)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                zipFile.delete()
                throw e
            }
            1
        }
        clearSelection()
    }

    private fun countCompressItems(docs: List<Entry>): Int {
        var count = 0
        // Bounded walk: an opaque-id provider (or symlink cycle) must not make
        // counting recurse forever; addToZip enforces the same budget for real.
        fun walkFile(file: File, depth: Int, ancestors: Set<String>) {
            if (depth > LocalCopyGuard.MAX_COPY_DEPTH || count > LocalCopyGuard.MAX_COPY_ITEMS) return
            count++
            val self = LocalCopyGuard.canonicalPath(file)
            if (file.isDirectory && self !in ancestors) {
                file.listFiles()?.forEach { walkFile(it, depth + 1, ancestors + self) }
            }
        }
        fun walkDoc(doc: DocumentFile, depth: Int, ancestors: Set<String>) {
            if (depth > LocalCopyGuard.MAX_COPY_DEPTH || count > LocalCopyGuard.MAX_COPY_ITEMS) return
            count++
            val self = doc.uri.toString()
            if (doc.isDirectory && self !in ancestors) {
                doc.listFiles().forEach { walkDoc(it, depth + 1, ancestors + self) }
            }
        }
        for (entry in docs) {
            val local = fileOf(entry)
            if (local != null) walkFile(local, 0, emptySet())
            else docFrom(entry.uri)?.let { walkDoc(it, 0, emptySet()) }
        }
        return count.coerceAtLeast(1)
    }

    private fun checkCancelled(cancelled: AtomicBoolean) {
        if (cancelled.get()) {
            throw IllegalStateException(getString(R.string.files_archive_cancelled))
        }
    }

    private fun addFileToZip(
        zip: ZipOutputStream,
        file: File,
        path: String,
        cancelled: AtomicBoolean,
        depth: Int = 0,
        budget: LocalCopyGuard.CopyBudget = LocalCopyGuard.CopyBudget(),
        ancestors: Set<String> = emptySet(),
        onItem: () -> Unit
    ): Int {
        checkCancelled(cancelled)
        if (!budget.tryEnter(depth)) {
            throw IllegalStateException("폴더가 너무 깊거나 항목이 너무 많아 압축을 중단했어요")
        }
        val self = LocalCopyGuard.canonicalPath(file)
        if (self in ancestors) {
            throw IllegalStateException("폴더가 자기 자신을 포함해 압축을 중단했어요")
        }
        var count = 1
        if (file.isDirectory) {
            zip.putNextEntry(ZipEntry("$path/").apply { time = file.lastModified() })
            zip.closeEntry()
            onItem()
            file.listFiles()?.forEach { child ->
                count += addFileToZip(zip, child, "$path/${child.name}", cancelled, depth + 1, budget, ancestors + self, onItem)
            }
        } else {
            zip.putNextEntry(ZipEntry(path).apply { time = file.lastModified() })
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkCancelled(cancelled)
                    val read = input.read(buffer)
                    if (read < 0) break
                    zip.write(buffer, 0, read)
                }
            }
            zip.closeEntry()
            onItem()
        }
        return count
    }

    private fun addToZip(
        zip: ZipOutputStream,
        doc: DocumentFile,
        path: String,
        cancelled: AtomicBoolean,
        depth: Int = 0,
        budget: LocalCopyGuard.CopyBudget = LocalCopyGuard.CopyBudget(),
        ancestors: Set<String> = emptySet(),
        onItem: () -> Unit
    ): Int {
        checkCancelled(cancelled)
        if (!budget.tryEnter(depth)) {
            throw IllegalStateException("폴더가 너무 깊거나 항목이 너무 많아 압축을 중단했어요")
        }
        val self = doc.uri.toString()
        if (self in ancestors) {
            throw IllegalStateException("폴더가 자기 자신을 포함해 압축을 중단했어요")
        }
        var count = 1
        if (doc.isDirectory) {
            zip.putNextEntry(ZipEntry("$path/").apply { time = doc.lastModified() })
            zip.closeEntry()
            onItem()
            for (child in doc.listFiles()) {
                count += addToZip(zip, child, "$path/${child.name ?: "file"}", cancelled, depth + 1, budget, ancestors + self, onItem)
            }
        } else {
            zip.putNextEntry(ZipEntry(path).apply { time = doc.lastModified() })
            contentResolver.openInputStream(doc.uri)?.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkCancelled(cancelled)
                    val read = input.read(buffer)
                    if (read < 0) break
                    zip.write(buffer, 0, read)
                }
            }
            zip.closeEntry()
            onItem()
        }
        return count
    }

    /** Whole-archive extract entry point: choose where it lands first. */
    private fun extract(entry: Entry) {
        if (ArchiveFormats.kindOf(entry.name) == ArchiveKind.NONE) {
            toast(getString(R.string.files_preview_unsupported))
            return
        }
        promptExtractDestination(PendingExtract(entry, null))
    }

    private fun promptExtractSelected(docs: List<Entry>) {
        val source = zipSource ?: return
        val paths = docs.mapNotNull { it.zipEntry }.toSet()
        if (paths.isEmpty()) return
        promptExtractDestination(PendingExtract(source, paths))
    }

    private fun promptExtractDestination(pending: PendingExtract) {
        val labels = arrayOf(
            getString(R.string.files_extract_here),
            getString(R.string.files_extract_new_folder),
            getString(R.string.files_extract_pick_location)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_action_extract)
            .setItems(labels) { _, which ->
                when (which) {
                    2 -> {
                        pendingExtract = pending
                        extractDestPicker.launch(null)
                    }
                    else -> {
                        val newFolder = which == 1
                        val fsDest = if (mode == Mode.ZIP) zipDestFsDir else fsCurrentDir()
                        val docDest = if (mode == Mode.BROWSE || mode == Mode.ZIP) currentDir() else null
                        when {
                            fsDest != null -> promptConflictPolicy { policy ->
                                runArchiveExtract(pending, fsDest, null, newFolder, policy)
                            }
                            docDest != null -> promptConflictPolicy { policy ->
                                runArchiveExtract(pending, null, docDest, newFolder, policy)
                            }
                            else -> {
                                toast(getString(R.string.files_extract_no_folder))
                                pendingExtract = pending
                                extractDestPicker.launch(null)
                            }
                        }
                    }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun runArchiveExtract(
        pending: PendingExtract,
        destFs: File?,
        destDoc: DocumentFile?,
        newFolder: Boolean,
        policy: ConflictPolicy
    ) {
        runArchiveWork(R.string.files_action_extract) { progress, cancelled ->
            var fsTarget = destFs
            var docTarget = destDoc
            if (newFolder) {
                val folderBase = FileNames.baseNameOf(pending.source.name)
                    .ifEmpty { "archive" }
                if (fsTarget != null) {
                    val existing = runCatching { fsTarget.list()?.toList() }
                        .getOrNull().orEmpty()
                    val folder = File(fsTarget, FileNames.uniqueName(existing, folderBase))
                    if (!folder.mkdirs() && !folder.isDirectory) return@runArchiveWork 0
                    fsTarget = folder
                } else if (docTarget != null) {
                    val name = FileNames.uniqueName(existingNames(docTarget), folderBase)
                    docTarget = docTarget.createDirectory(name) ?: return@runArchiveWork 0
                }
            }
            extractArchive(pending, fsTarget, docTarget, policy, progress, cancelled)
        }
        clearSelection()
    }

    /**
     * Extracts [pending] into a filesystem or SAF folder. Honors selection,
     * conflict policy, progress and cancellation; zip-slip entries are
     * skipped and cumulative bytes are capped (ZIP-bomb guard).
     */
    private fun extractArchive(
        pending: PendingExtract,
        destFs: File?,
        destDoc: DocumentFile?,
        policy: ConflictPolicy,
        progress: (Int, Int) -> Unit,
        cancelled: AtomicBoolean
    ): Int {
        val items = archiveItems(pending.source).filter { info ->
            !info.isDirectory &&
                (pending.selectedPaths == null ||
                    ArchiveFormats.matchesSelection(info.path, pending.selectedPaths))
        }
        val total = items.size.coerceAtLeast(1)
        // Pre-flight: declared total vs the ZIP-bomb cap and (for a local
        // destination) the volume's free space, before writing anything.
        val declaredBytes = items.sumOf { it.size.coerceAtLeast(0L) }
        if (declaredBytes > MAX_ZIP_TOTAL_BYTES) {
            throw IllegalStateException(getString(R.string.files_zip_too_large))
        }
        if (destFs != null && declaredBytes > 0L) {
            val usable = runCatching { destFs.usableSpace }.getOrDefault(Long.MAX_VALUE)
            if (usable in 1 until declaredBytes) {
                throw IllegalStateException("저장 공간이 부족해 추출을 중단했어요")
            }
        }
        var done = 0
        var count = 0
        var totalBytes = 0L
        // Files this extraction created new; rolled back on failure so a partial
        // extract does not masquerade as a complete one. Overwritten files were
        // swapped in from staging only once fully written.
        val createdFiles = mutableListOf<File>()
        val createdDocs = mutableListOf<DocumentFile>()
        try {
        iterateArchive(pending.source) { info, read ->
            checkCancelled(cancelled)
            val selected = pending.selectedPaths
            if (selected != null && !ArchiveFormats.matchesSelection(info.path, selected)) {
                return@iterateArchive
            }
            val relative = ArchiveFormats.extractRelativePath(info.path, selected)
            val segments = FileNames.safeZipEntrySegments(relative)
                ?: return@iterateArchive // zip-slip attempt: skip entirely
            if (info.isDirectory) {
                createExtractDirs(destFs, destDoc, segments, policy)
                return@iterateArchive
            }
            val written = writeExtractedFile(
                destFs, destDoc, segments, policy, read, cancelled,
                onCreatedFile = { createdFiles += it },
                onCreatedDoc = { createdDocs += it }
            ) { bytes ->
                totalBytes += bytes
                if (totalBytes > MAX_ZIP_TOTAL_BYTES) {
                    throw IllegalStateException(getString(R.string.files_zip_too_large))
                }
            }
            if (written) count++
            progress(++done, total)
        }
        } catch (e: Exception) {
            createdFiles.forEach { runCatching { it.delete() } }
            createdDocs.forEach { runCatching { it.delete() } }
            throw e
        }
        return count
    }

    private fun createExtractDirs(
        destFs: File?,
        destDoc: DocumentFile?,
        segments: List<String>,
        policy: ConflictPolicy
    ) {
        if (destFs != null) {
            var dir = destFs
            for (segment in segments) {
                dir = File(dir, segment)
                if (dir.exists() && !dir.isDirectory) {
                    if (policy == ConflictPolicy.OVERWRITE) dir.delete() else return
                }
                if (!dir.exists()) dir.mkdirs()
            }
        } else if (destDoc != null) {
            var dir: DocumentFile = destDoc
            for (segment in segments) {
                val existing = dir.findFile(segment)
                dir = when {
                    existing?.isDirectory == true -> existing
                    existing != null && policy == ConflictPolicy.OVERWRITE -> {
                        existing.delete()
                        dir.createDirectory(segment) ?: return
                    }
                    existing != null -> return
                    else -> dir.createDirectory(segment) ?: return
                }
            }
        }
    }

    /** Returns true when a file was written (false when skipped by policy). */
    private fun writeExtractedFile(
        destFs: File?,
        destDoc: DocumentFile?,
        segments: List<String>,
        policy: ConflictPolicy,
        read: (ByteArray) -> Int,
        cancelled: AtomicBoolean,
        onCreatedFile: (File) -> Unit = {},
        onCreatedDoc: (DocumentFile) -> Unit = {},
        onBytes: (Long) -> Unit
    ): Boolean {
        val parentSegments = segments.dropLast(1)
        val leaf = segments.last()
        if (destFs != null) {
            var dir = destFs
            for (segment in parentSegments) {
                dir = File(dir, segment)
                if (dir.exists() && !dir.isDirectory) {
                    if (policy == ConflictPolicy.OVERWRITE) dir.delete() else return false
                }
                if (!dir.exists() && !dir.mkdirs()) return false
            }
            val existing = runCatching { dir.list()?.toList() }.getOrNull().orEmpty()
            val name = resolveConflictName(existing, leaf, policy) ?: return false
            val outFile = File(dir, name)
            val overwriting = policy == ConflictPolicy.OVERWRITE && outFile.exists()
            // Write to staging first; the existing file is swapped out only once
            // the entry is fully written, so a failed/cancelled extract keeps it.
            val staging = File(dir, ".waveshare-staging-" + java.util.UUID.randomUUID())
            try {
                staging.outputStream().use { out ->
                    copyArchiveData(read, out, cancelled, onBytes)
                }
            } catch (e: Exception) {
                staging.delete()
                throw e
            }
            if (overwriting) {
                if (!swapStagedIntoPlace(staging, outFile)) {
                    staging.delete()
                    return false
                }
            } else if (!staging.renameTo(outFile)) {
                staging.delete()
                return false
            } else {
                onCreatedFile(outFile)
            }
            return true
        }
        if (destDoc != null) {
            var dir: DocumentFile = destDoc
            for (segment in parentSegments) {
                val existing = dir.findFile(segment)
                dir = when {
                    existing?.isDirectory == true -> existing
                    existing != null && policy == ConflictPolicy.OVERWRITE -> {
                        existing.delete()
                        dir.createDirectory(segment) ?: return false
                    }
                    existing != null -> return false
                    else -> dir.createDirectory(segment) ?: return false
                }
            }
            val name = resolveConflictName(existingNames(dir), leaf, policy) ?: return false
            val overwriting = policy == ConflictPolicy.OVERWRITE && dir.findFile(name) != null
            if (!overwriting) {
                val file = dir.createFile("application/octet-stream", name) ?: return false
                try {
                    val out = contentResolver.openOutputStream(file.uri) ?: run {
                        file.delete()
                        return false
                    }
                    out.use { copyArchiveData(read, it, cancelled, onBytes) }
                } catch (e: Exception) {
                    file.delete()
                    throw e
                }
                onCreatedDoc(file)
                return true
            }
            // Overwrite via a staging document, swapped in after a full write.
            val stagingName = ".waveshare-staging-" + java.util.UUID.randomUUID()
            val staging = dir.createFile("application/octet-stream", stagingName)
                ?: return false
            try {
                val out = contentResolver.openOutputStream(staging.uri) ?: run {
                    staging.delete()
                    return false
                }
                out.use { copyArchiveData(read, it, cancelled, onBytes) }
            } catch (e: Exception) {
                staging.delete()
                throw e
            }
            val existingDoc = dir.findFile(name)
            if (existingDoc != null && !existingDoc.delete()) {
                staging.delete()
                return false
            }
            if (!staging.renameTo(name)) {
                staging.delete()
                return false
            }
            return true
        }
        return false
    }

    private fun copyArchiveData(
        read: (ByteArray) -> Int,
        out: java.io.OutputStream,
        cancelled: AtomicBoolean,
        onBytes: (Long) -> Unit
    ) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            checkCancelled(cancelled)
            val n = read(buffer)
            if (n < 0) break
            onBytes(n.toLong())
            out.write(buffer, 0, n)
        }
    }

    /** Extracts one archive file to cache and opens it with another app. */
    private fun openArchiveEntry(entry: Entry) {
        val source = zipSource ?: return
        val path = entry.zipEntry ?: return
        val previewRoot = File(cacheDir, "archive-preview")
        var opened: File? = null
        runArchiveWork(
            R.string.files_action_open,
            onDone = {
                val file = opened
                if (file != null && file.exists()) {
                    // getUriForFile throws when the path is not in file_paths.xml;
                    // never let that crash the open-with flow.
                    val uri = runCatching {
                        FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                    }.getOrNull()
                    if (uri == null) {
                        toast(getString(R.string.files_no_app))
                    } else {
                        val intent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, mimeOf(entry))
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        runCatching { startActivity(intent) }
                            .onFailure { toast(getString(R.string.files_no_app)) }
                    }
                }
            }
        ) { progress, cancelled ->
            previewRoot.deleteRecursively()
            val dir = File(previewRoot, System.currentTimeMillis().toString())
            dir.mkdirs()
            val count = extractArchive(
                PendingExtract(source, setOf(path)),
                destFs = dir,
                destDoc = null,
                policy = ConflictPolicy.RENAME,
                progress = progress,
                cancelled = cancelled
            )
            opened = dir.listFiles()?.firstOrNull { it.isFile }
            count
        }
    }

    /**
     * Long archive work with a determinate progress bar and a cancel button.
     * [work] receives a progress reporter (done, total) and a cancel flag.
     */
    private fun runArchiveWork(
        titleRes: Int,
        onDone: (() -> Unit)? = null,
        work: (progress: (Int, Int) -> Unit, cancelled: AtomicBoolean) -> Int
    ) {
        val cancelled = AtomicBoolean(false)
        val pad = dp(24)
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = true
        }
        val label = TextView(this).apply {
            text = getString(R.string.files_working)
            setPadding(0, dp(12), 0, 0)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
            addView(bar)
            addView(label)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(titleRes)
            .setView(container)
            .setCancelable(false)
            .setNegativeButton(R.string.action_cancel) { _, _ -> cancelled.set(true) }
            .show()
        val progress: (Int, Int) -> Unit = { done, total ->
            runOnUiThread {
                if (total > 0) {
                    bar.isIndeterminate = false
                    bar.progress = (done * 100 / total).coerceIn(0, 100)
                    label.text = getString(R.string.files_archive_progress, done, total)
                }
            }
        }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { work(progress, cancelled) }
            }
            dialog.dismiss()
            result.onSuccess { count ->
                if (count > 0) {
                    toast(getString(R.string.files_done))
                    onDone?.invoke()
                } else {
                    toast(getString(R.string.files_failed, ""))
                }
            }.onFailure {
                toast(getString(R.string.files_failed, it.message ?: ""))
            }
            refresh()
        }
    }

    // ---- Favorites & recent (prefs JSON) ----

    private fun jsonList(key: String): JSONArray = runCatching {
        JSONArray(prefs().getString(key, "[]") ?: "[]")
    }.getOrDefault(JSONArray())

    private fun saveJsonList(key: String, array: JSONArray) {
        prefs().edit().putString(key, array.toString()).apply()
    }

    private fun entryJson(entry: Entry): JSONObject = JSONObject()
        .put("uri", entry.uri.toString())
        .put("name", entry.name)
        .put("dir", entry.isDirectory)
        .put("size", entry.size)
        .put("modified", entry.modified)
        .put("mime", entry.mime ?: JSONObject.NULL)
        .put("path", entry.path)

    private fun entryFromJson(obj: JSONObject): Entry? {
        val uri = obj.optString("uri").takeIf { it.isNotEmpty() } ?: return null
        return Entry(
            uri = Uri.parse(uri),
            name = obj.optString("name"),
            isDirectory = obj.optBoolean("dir"),
            size = obj.optLong("size"),
            modified = FileMetadataFormat.normalizeEpoch(obj.optLong("modified")),
            mime = if (obj.isNull("mime")) null else obj.optString("mime"),
            path = obj.optString("path")
        )
    }

    private fun favoriteEntries(): List<Entry> {
        val array = jsonList(KEY_FAVORITES)
        return (0 until array.length()).mapNotNull { entryFromJson(array.optJSONObject(it) ?: return@mapNotNull null) }
    }

    private fun isFavorite(uri: Uri): Boolean = uri.toString() in favoriteUris

    private fun toggleFavorite(entry: Entry) {
        val current = favoriteEntries()
        val next = if (current.any { it.uri == entry.uri }) {
            current.filter { it.uri != entry.uri }
        } else {
            current + entry
        }
        favoriteUris = next.map { it.uri.toString() }.toMutableSet()
        val array = JSONArray()
        next.forEach { array.put(entryJson(it)) }
        saveJsonList(KEY_FAVORITES, array)
        toast(getString(R.string.files_done))
        if (mode == Mode.FAVORITES) refresh()
    }

    private fun recentEntries(): List<Entry> {
        val array = jsonList(KEY_RECENT)
        return (0 until array.length()).mapNotNull { entryFromJson(array.optJSONObject(it) ?: return@mapNotNull null) }
    }

    private fun recordRecent(entry: Entry) {
        if (entry.isDirectory) return
        val next = (listOf(entry) + recentEntries().filter { it.uri != entry.uri }).take(50)
        val array = JSONArray()
        next.forEach { array.put(entryJson(it)) }
        saveJsonList(KEY_RECENT, array)
    }

    // ---- Trash (app-specific storage; uninstall empties it) ----

    private fun trashDir(): File =
        File(getExternalFilesDir(null) ?: filesDir, "trash").apply { mkdirs() }

    /**
     * Deletes trash items whose deletion time is older than [TrashPolicy.RETENTION_DAYS] days.
     * Runs on the IO loader thread. An item whose file cannot be removed keeps its metadata so
     * it stays listed and reachable instead of becoming an orphan.
     */
    private fun purgeExpiredTrash() {
        val now = System.currentTimeMillis()
        val array = jsonList(KEY_TRASH)
        val metas = ArrayList<TrashMeta>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val id = obj.optString("id").takeIf { it.isNotEmpty() } ?: continue
            metas += TrashMeta(
                id = id,
                size = obj.optLong("size"),
                deletedAtMs = FileMetadataFormat.normalizeEpoch(obj.optLong("deletedAt"))
            )
        }
        for (id in TrashPolicy.expiredIds(metas, now)) {
            runCatching { deleteTrashItem(id) }
        }
    }

    private fun trashEntries(): List<Entry> {
        val array = jsonList(KEY_TRASH)
        return (0 until array.length()).mapNotNull { i ->
            val obj = array.optJSONObject(i) ?: return@mapNotNull null
            val id = obj.optString("id").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            Entry(
                uri = Uri.parse("trash://$id"),
                name = obj.optString("name"),
                isDirectory = obj.optBoolean("dir"),
                size = obj.optLong("size"),
                modified = FileMetadataFormat.normalizeEpoch(obj.optLong("deletedAt")),
                mime = if (obj.isNull("mime")) null else obj.optString("mime"),
                path = obj.optString("origPath"),
                trashId = id
            )
        }
    }

    /**
     * Persists trash metadata synchronously. Unlike the fire-and-forget `apply()` used for
     * favorites/recent, a trash entry must be durable before the original is deleted —
     * otherwise process death in between leaves the data orphaned in the trash folder with
     * nothing in the UI pointing at it.
     */
    private fun saveTrashList(array: JSONArray): Boolean =
        prefs().edit().putString(KEY_TRASH, array.toString()).commit()

    /** Appends one trash metadata entry and commits it; false when it could not be saved. */
    private fun appendTrashMeta(meta: JSONObject): Boolean = synchronized(TRASH_META_LOCK) {
        val array = jsonList(KEY_TRASH)
        array.put(meta)
        saveTrashList(array)
    }

    /** Removes one trash metadata entry and commits; used to roll back a failed trash move. */
    private fun removeTrashMeta(id: String): Boolean = synchronized(TRASH_META_LOCK) {
        val array = jsonList(KEY_TRASH)
        val next = JSONArray()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            if (obj.optString("id") != id) next.put(obj)
        }
        saveTrashList(next)
    }

    private fun moveToTrash(docs: List<Entry>) {
        val failedReasons = mutableListOf<String>()
        val failedEntries = mutableListOf<Entry>()
        val progress = ProgressBar(this).apply {
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_working)
            .setView(progress)
            .setCancelable(false)
            .show()
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                var count = 0
                for (entry in docs) {
                    // UUID id, regenerated while a trash folder or metadata entry already
                    // claims it, so a new item can never overwrite a previous one's data.
                    val knownIds = trashEntries().mapNotNull { it.trashId }.toSet()
                    val id = LocalCopyGuard.newUniqueId(exists = { candidate ->
                        candidate in knownIds || File(trashDir(), candidate).exists()
                    })
                    val target = File(trashDir(), id)
                    var copyError: String? = null
                    val copied = runCatching {
                        val local = fileOf(entry)?.let { resolveActualLocalFile(it) }
                        when {
                            local != null -> {
                                if (!copyLocalToFile(local, target)) {
                                    copyError = "휴지통으로 복사하지 못했어요 (읽기 권한 또는 파일명 손상)"
                                }
                                copyError == null
                            }
                            docFrom(entry.uri) != null -> {
                                if (!copyDocToFile(docFrom(entry.uri)!!, target)) {
                                    copyError = "휴지통으로 복사하지 못했어요 (문서 접근 실패)"
                                }
                                copyError == null
                            }
                            else -> {
                                copyError = if (entry.name.contains('\uFFFD')) {
                                    "파일명에 깨진 문자()가 있어 휴지통으로 옮기지 못했어요."
                                } else {
                                    "원본 파일 경로에 접근할 수 없어요 (권한 또는 손상된 경로)."
                                }
                                false
                            }
                        }
                    }.getOrElse { ex ->
                        copyError = friendlyError(ex, "휴지통 이동")
                        false
                    }
                    if (!copied) {
                        target.deleteRecursively()
                        failedEntries += entry
                        failedReasons += "${entry.name}: ${copyError ?: "원인 미상"}"
                        continue
                    }
                    // Per item, in this order: verified copy -> metadata committed -> only
                    // then delete the original. A crash after the metadata save leaves both
                    // copies (recoverable duplicate); the old order (delete everything, save
                    // metadata once at the end, via async apply()) could orphan the only
                    // remaining copy in the trash folder with no entry pointing at it.
                    val metaSaved = appendTrashMeta(
                        JSONObject()
                            .put("id", id)
                            .put("name", entry.name)
                            .put("dir", entry.isDirectory)
                            .put("size", entry.size)
                            .put("mime", entry.mime ?: JSONObject.NULL)
                            .put("origPath", entry.path.ifEmpty { entry.uri.toString() })
                            .put("deletedAt", System.currentTimeMillis())
                    )
                    if (!metaSaved) {
                        // The original has not been touched yet, so discarding the copy
                        // here cannot lose data.
                        removeTrashMeta(id)
                        target.deleteRecursively()
                        failedEntries += entry
                        failedReasons += "${entry.name}: 휴지통 정보를 저장하지 못했어요"
                        continue
                    }
                    val deleteErr = deleteEntryWithReason(entry)
                    if (deleteErr == null) {
                        count++
                    } else {
                        // Do NOT roll back the trash copy/metadata here. Deleting a folder
                        // can fail partway (some children already gone, then a refusal),
                        // and there is no way to tell "nothing was deleted" from "half
                        // was deleted" — discarding the verified trash copy in the second
                        // case would destroy the only complete copy. Keeping it leaves a
                        // recoverable duplicate listed in both places, which the user can
                        // resolve by deleting either side; losing data is not recoverable.
                        failedEntries += entry
                        failedReasons += "${entry.name}: $deleteErr " +
                            "(복사본은 휴지통에 보관했어요. 원본이 일부만 지워졌을 수 있어요.)"
                    }
                }
                count
            }
            dialog.dismiss()
            if (failedReasons.isEmpty() && ok > 0) {
                toast(getString(R.string.files_done))
            } else {
                val summary = buildString {
                    if (ok > 0) append("${ok}개 완료, ${failedReasons.size}개 실패\n\n")
                    append(failedReasons.take(5).joinToString("\n• ", prefix = "• "))
                    if (failedReasons.size > 5) append("\n외 ${failedReasons.size - 5}개")
                    if (failedEntries.any { it.name.contains('\uFFFD') }) {
                        append("\n\n파일명이 깨진 파일은 휴지통을 거치지 않고 '바로 영구 삭제'로 지울 수 있어요.")
                    }
                }
                val dialog = MaterialAlertDialogBuilder(this@FilesActivity)
                    .setTitle("삭제하지 못했어요")
                    .setMessage(summary)
                    .setNegativeButton("닫기", null)
                    .apply {
                        if (failedEntries.isNotEmpty()) {
                            setPositiveButton("바로 영구 삭제") { _, _ ->
                                deletePermanently(failedEntries)
                            }
                        }
                    }
                    .create()
                dialog.show()
                if (failedEntries.isNotEmpty()) WaveDialogs.markPositiveDanger(dialog)
            }
            refresh()
        }
        selected.clear()
    }

    private fun deletePermanently(docs: List<Entry>) {
        val failedReasons = mutableListOf<String>()
        val progress = ProgressBar(this).apply {
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_working)
            .setView(progress)
            .setCancelable(false)
            .show()
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                var count = 0
                for (entry in docs) {
                    val err = deleteEntryWithReason(entry)
                    if (err == null) count++ else failedReasons += "${entry.name}: $err"
                }
                count
            }
            dialog.dismiss()
            if (failedReasons.isEmpty() && ok > 0) {
                toast("${ok}개 영구 삭제했어요")
            } else {
                val summary = buildString {
                    if (ok > 0) append("${ok}개 삭제, ${failedReasons.size}개 실패\n\n")
                    append(failedReasons.take(5).joinToString("\n• ", prefix = "• "))
                    if (failedReasons.size > 5) append("\n외 ${failedReasons.size - 5}개")
                }
                MaterialAlertDialogBuilder(this@FilesActivity)
                    .setTitle("영구 삭제하지 못했어요")
                    .setMessage(summary)
                    .setPositiveButton("확인", null)
                    .show()
            }
            refresh()
        }
        selected.clear()
    }

    /**
     * SAF document -> local file copy. Returns true only for a verified copy (structure and
     * counts match, written bytes match the reported length), so cut-paste and trash moves
     * delete the original only once the copy is known complete.
     */
    private fun copyDocToFile(doc: DocumentFile, target: File): Boolean =
        copyDocToFile(doc, target, verify = true)

    private fun copyDocToFile(
        doc: DocumentFile,
        target: File,
        verify: Boolean,
        depth: Int = 0,
        budget: LocalCopyGuard.CopyBudget = LocalCopyGuard.CopyBudget(),
        ancestors: Set<String> = emptySet()
    ): Boolean {
        if (!budget.tryEnter(depth)) return false
        val self = doc.uri.toString()
        if (self in ancestors) return false
        if (verify) {
            val sourceFile = safLocalFileOf(doc.uri)
            if (sourceFile != null && LocalCopyGuard.overlaps(sourceFile, target)) return false
        }
        return runCatching {
            if (doc.isDirectory) {
                val children = doc.listFiles()
                if (!target.isDirectory && !(target.mkdirs() && target.isDirectory)) {
                    return@runCatching false
                }
                children.all { child ->
                    val childName = child.name
                    // A missing or path-like name cannot be copied faithfully (and must
                    // never escape the target folder); fail instead of inventing a name
                    // that could collide with a sibling.
                    if (childName.isNullOrEmpty() || childName.contains('/') ||
                        childName == "." || childName == ".."
                    ) {
                        false
                    } else {
                        copyDocToFile(child, File(target, childName), verify = false, depth + 1, budget, ancestors + self)
                    }
                } && (!verify || verifyDocLocalMatch(doc, target))
            } else {
                target.parentFile?.let { parent ->
                    if (!parent.isDirectory && !(parent.mkdirs() && parent.isDirectory)) {
                        return@runCatching false
                    }
                }
                if (target.isDirectory) return@runCatching false
                val input = contentResolver.openInputStream(doc.uri)
                    ?: return@runCatching false
                val expectedBytes = doc.length()
                val copiedBytes = input.use { i ->
                    target.outputStream().use { o -> i.copyTo(o) }
                }
                (expectedBytes <= 0L || copiedBytes == expectedBytes) &&
                    target.length() == copiedBytes &&
                    (!verify || verifyDocLocalMatch(doc, target))
            }
        }.getOrDefault(false)
    }

    private fun restoreFromTrash(docs: List<Entry>) {
        val dest = currentDir()
        if (dest != null && stack.isNotEmpty()) {
            runWork {
                var ok = 0
                for (entry in docs) {
                    val id = entry.trashId ?: continue
                    val source = File(trashDir(), id)
                    if (!source.exists()) continue
                    if (copyFileInto(source, entry.name, entry.mime, dest)) {
                        deleteTrashItem(id)
                        ok++
                    }
                }
                ok
            }
            selected.clear()
            return
        }
        val fsDest = LocalFiles.downloadDirectory().takeIf { it.isDirectory }
        if (fsDest == null) {
            toast(getString(R.string.files_failed, "복원할 폴더를 먼저 선택해 주세요"))
            return
        }
        runWork {
            var ok = 0
            for (entry in docs) {
                val id = entry.trashId ?: continue
                val source = File(trashDir(), id)
                if (!source.exists()) continue
                val existing = runCatching { fsDest.list()?.toList() }.getOrNull().orEmpty()
                val target = File(fsDest, FileNames.uniqueName(existing, entry.name))
                if (copyLocalToFile(source, target)) {
                    deleteTrashItem(id)
                    ok++
                }
            }
            ok
        }
        selected.clear()
    }

    private fun copyFileInto(
        source: File,
        name: String,
        mime: String?,
        destDir: DocumentFile
    ): Boolean = copyFileInto(source, name, mime, destDir, verify = true)

    private fun copyFileInto(
        source: File,
        name: String,
        mime: String?,
        destDir: DocumentFile,
        verify: Boolean,
        depth: Int = 0,
        budget: LocalCopyGuard.CopyBudget = LocalCopyGuard.CopyBudget(),
        ancestors: Set<String> = emptySet()
    ): Boolean {
        if (!budget.tryEnter(depth)) return false
        val self = LocalCopyGuard.canonicalPath(source)
        if (self in ancestors) return false
        val unique = FileNames.uniqueName(existingNames(destDir), name)
        // Restoring a folder into itself (or onto itself) must not recurse or overwrite.
        if (safTargetOverlapsLocal(source, destDir, unique)) return false
        if (!source.exists()) return false
        return if (source.isDirectory) {
            // Snapshot before creating the destination (same self-recursion guard as copyInto).
            // A null listing is a failure: the trash copy is kept unless the restore verified.
            val children = source.listFiles() ?: return false
            val newDir = destDir.createDirectory(unique) ?: return false
            children.all { child ->
                copyFileInto(child, child.name, null, newDir, verify = false, depth + 1, budget, ancestors + self)
            } && (!verify || verifyDocLocalMatch(newDir, source))
        } else {
            val newFile = destDir.createFile(mime ?: "application/octet-stream", unique)
                ?: return false
            val output = contentResolver.openOutputStream(newFile.uri) ?: return false
            val expectedBytes = source.length()
            val copiedBytes = runCatching {
                source.inputStream().use { i -> output.use { o -> i.copyTo(o) } }
            }.getOrNull() ?: return false
            copiedBytes == expectedBytes && (!verify || verifyDocLocalMatch(newFile, source))
        }
    }

    private fun deleteTrashItem(id: String): Boolean {
        val target = File(trashDir(), id)
        val removed = if (target.exists()) target.deleteRecursively() else true
        // Only forget an item whose data is really gone: when the delete failed its metadata
        // stays, so the file is still listed (and reachable) in the trash instead of becoming
        // an orphan in the trash folder that nothing in the UI points to.
        if (!removed) return false
        // Commit (not async apply) so the entry does not reappear after process death
        // pointing at data that is already gone.
        return removeTrashMeta(id)
    }

    private fun confirmEmptyTrash() {
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_action_empty_trash)
            .setMessage(getString(R.string.files_delete_message, trashEntries().size))
            .setPositiveButton(R.string.files_action_delete) { _, _ ->
                runWork {
                    val ids = trashEntries().mapNotNull { it.trashId }
                    var ok = 0
                    for (id in ids) if (deleteTrashItem(id)) ok++
                    ok
                }
                selected.clear()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.show()
        WaveDialogs.markPositiveDanger(dialog)
    }

    // ---- SAF helpers (call on IO dispatcher) ----

    private fun existingNames(dir: DocumentFile): List<String> =
        dir.listFiles().mapNotNull { it.name }

    private fun copyInto(
        src: DocumentFile,
        destDir: DocumentFile,
        policy: ConflictPolicy
    ): Boolean = copyInto(src, destDir, policy, verify = true)

    private fun copyInto(
        src: DocumentFile,
        destDir: DocumentFile,
        policy: ConflictPolicy,
        verify: Boolean,
        depth: Int = 0,
        budget: LocalCopyGuard.CopyBudget = LocalCopyGuard.CopyBudget(),
        ancestors: Set<String> = emptySet(),
        nameOverride: String? = null
    ): Boolean {
        if (!budget.tryEnter(depth)) return false
        val self = src.uri.toString()
        if (self in ancestors) return false
        val desired = nameOverride ?: src.name ?: return false
        val name = resolveConflictName(existingNames(destDir), desired, policy)
            ?: return false // SKIP
        // Refuse before any overwrite delete when the resolved target is the source itself,
        // inside the source, or contains the source (same-folder overwrite included). The
        // old uri-inequality check only spared the exact same document, not an ancestor
        // folder whose recursive delete would take the source with it.
        if (safTargetOverlapsSource(src.uri, destDir, name)) return false
        if (policy == ConflictPolicy.OVERWRITE && destDir.findFile(name) != null) {
            if (destDir.findFile(name)?.uri == src.uri) return false
            return safStagingSwap(destDir, name) { stagingName ->
                // Copy under the staging name by renaming the desired name: the
                // recursive call resolves conflicts with RENAME, so it lands
                // exactly on the staging name.
                copyInto(src, destDir, ConflictPolicy.RENAME, verify, depth, budget, ancestors, stagingName)
            }
        }
        return runCatching {
            if (src.isDirectory) {
                // Snapshot with a tree-backed DocumentFile: listing after createDirectory()
                // would list the newly created folder when the source is (or contains) the
                // destination, recursing without bound. Taken before the destination exists.
                val children = src.listFiles()
                val newDir = destDir.createDirectory(name) ?: return@runCatching false
                children.all { copyInto(it, newDir, policy, verify = false, depth + 1, budget, ancestors + self) } &&
                    (!verify || verifyDocDocMatch(src, newDir))
            } else {
                val newFile = destDir.createFile(src.type ?: "application/octet-stream", name)
                    ?: return@runCatching false
                val input = contentResolver.openInputStream(src.uri)
                    ?: return@runCatching false
                val output = contentResolver.openOutputStream(newFile.uri)
                    ?: return@runCatching false
                val expectedBytes = src.length()
                val copiedBytes = input.use { i -> output.use { o -> i.copyTo(o) } }
                (expectedBytes <= 0L || copiedBytes == expectedBytes) &&
                    (!verify || verifyDocDocMatch(src, newFile))
            }
        }.getOrDefault(false)
    }

    private fun deleteRecursive(doc: DocumentFile, depth: Int = 0): Boolean {
        if (depth > LocalCopyGuard.MAX_VERIFY_DEPTH) return false
        if (doc.isDirectory) {
            doc.listFiles().forEach { deleteRecursive(it, depth + 1) }
        }
        return runCatching { doc.delete() }.getOrDefault(false)
    }

    /** Runs [work] on IO with a progress dialog, then refreshes the list. */
    private fun runWork(work: suspend () -> Int) {
        val progress = ProgressBar(this).apply {
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_working)
            .setView(progress)
            .setCancelable(false)
            .show()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { work() } }
            dialog.dismiss()
            result.onSuccess { count ->
                if (count > 0) {
                    toast(getString(R.string.files_done))
                } else {
                    MaterialAlertDialogBuilder(this@FilesActivity)
                        .setTitle("작업을 완료하지 못했어요")
                        .setMessage("처리할 수 있는 항목이 없거나 권한·경로 문제로 실패했어요.\n설정에서 '모든 파일 접근' 권한을 확인해 주세요.")
                        .setPositiveButton("확인", null)
                        .show()
                }
            }.onFailure { err ->
                val detail = friendlyError(err, "작업")
                MaterialAlertDialogBuilder(this@FilesActivity)
                    .setTitle("작업에 실패했어요")
                    .setMessage(detail)
                    .setPositiveButton("확인", null)
                    .show()
            }
            refresh()
        }
    }

    companion object {
        private const val MAX_ZIP_ENTRIES = 10_000
        private const val MAX_ZIP_TOTAL_BYTES = 2L * 1024 * 1024 * 1024 // 2 GiB
        private const val RECENT_WINDOW_MS = 30L * 24 * 60 * 60 * 1000
        private const val RECENT_LIMIT = 300
        private const val MEDIASTORE_LIMIT = 1000
        private const val RECURSIVE_SEARCH_LIMIT = 1000
        private const val SEARCH_DEBOUNCE_MS = 250L
        private const val PREFS = "waveshare_files"
        private const val KEY_ROOT = "files_root_uri"
        private const val KEY_SORT_KEY = "files_sort_key"
        private const val KEY_SORT_DIRECTION = "files_sort_direction"

        /** Legacy combined prefs, read once to migrate existing installs. */
        private const val KEY_SORT_LEGACY = "files_sort"
        private const val KEY_SORT_ASC_LEGACY = "files_sort_asc"
        private const val KEY_EXT = "files_show_extension"
        private const val KEY_GROUP = "files_group_date"
        private const val KEY_GRID = "files_grid_view"
        private const val KEY_FAVORITES = "files_favorites"
        private const val KEY_RECENT = "files_recent"
        private const val KEY_TRASH = "files_trash"

        /** Serializes trash metadata read-modify-write (trash move vs expiry purge). */
        private val TRASH_META_LOCK = Any()
        private const val STATE_STACK = "state_stack"
        private const val STATE_SELECTED = "state_selected"
        private const val STATE_QUERY = "state_query"
        private const val STATE_MODE = "state_mode"
        private const val STATE_CATEGORY = "state_category"
        private const val STATE_ENTRY_MODE = "state_entry_mode"
        private const val STATE_ENTRY_CATEGORY = "state_entry_category"
        private const val STATE_FS_STACK = "state_fs_stack"
        private const val STATE_ZIP_SOURCE = "state_zip_source"
        private const val STATE_ZIP_PREFIX = "state_zip_prefix"
        private const val STATE_CLIPBOARD = "state_clipboard"
        private const val STATE_CLIPBOARD_CUT = "state_clipboard_cut"

        /** Opened from the home category tiles. */
        const val EXTRA_CATEGORY = "extra_category"

        /** Opened from the home quick access tiles (favorites / trash). */
        const val EXTRA_MODE = "extra_mode"
        const val MODE_FAVORITES = "favorites"
        const val MODE_TRASH = "trash"

        /** Archive handed over by another app (file association entry). */
        const val EXTRA_ARCHIVE_URI = "extra_archive_uri"
        const val EXTRA_ARCHIVE_NAME = "extra_archive_name"
        const val EXTRA_ARCHIVE_SIZE = "extra_archive_size"
        const val EXTRA_ARCHIVE_MIME = "extra_archive_mime"
    }
}
