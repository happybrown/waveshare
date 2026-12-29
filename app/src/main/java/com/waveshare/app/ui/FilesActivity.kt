package com.waveshare.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.waveshare.app.R
import com.waveshare.app.databinding.ActivityFilesBinding
import com.waveshare.app.databinding.ItemFileBinding
import com.waveshare.app.util.FileEntryInfo
import com.waveshare.app.util.FileNames
import com.waveshare.app.util.FileSort
import com.waveshare.app.util.sortFileEntries
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Built-in file manager on SAF (DocumentFile), API 22+.
 * Browse, open, rename, copy/move (cut+paste), delete, new folder,
 * ZIP compress/extract (zip-slip safe), share, and send via WaveShare.
 */
class FilesActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFilesBinding
    private var rootUri: Uri? = null
    private val stack = ArrayDeque<Uri>()
    private var entries: List<DocumentFile> = emptyList()
    private var visible: List<DocumentFile> = emptyList()
    private val selected = LinkedHashSet<Uri>()
    private var clipboard: List<Uri> = emptyList()
    private var clipboardCut = false
    private var sort = FileSort.NAME
    private var query = ""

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
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(KEY_ROOT, uri.toString()).apply()
            stack.clear()
            stack.addLast(uri)
            selected.clear()
            refresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        binding = ActivityFilesBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        sort = runCatching { FileSort.valueOf(prefs.getString(KEY_SORT, FileSort.NAME.name)!!) }
            .getOrDefault(FileSort.NAME)
        rootUri = prefs.getString(KEY_ROOT, null)?.let { Uri.parse(it) }

        val savedStack = savedInstanceState?.getStringArrayList(STATE_STACK)
        if (!savedStack.isNullOrEmpty()) {
            savedStack.forEach { stack.addLast(Uri.parse(it)) }
        } else {
            rootUri?.let { stack.addLast(it) }
        }
        savedInstanceState?.getStringArrayList(STATE_SELECTED)
            ?.forEach { selected.add(Uri.parse(it)) }
        query = savedInstanceState?.getString(STATE_QUERY, "") ?: ""
        binding.editFilesSearch.setText(query)

        binding.btnPickRoot.setOnClickListener { rootPicker.launch(rootUri) }
        binding.btnFilesBack.setOnClickListener { goUp() }
        binding.btnFilesRefresh.setOnClickListener { refresh() }
        binding.btnFilesSort.setOnClickListener { cycleSort() }
        binding.btnNewFolder.setOnClickListener { promptNewFolder() }
        binding.btnPaste.setOnClickListener { paste() }
        binding.btnSelectAll.setOnClickListener {
            visible.forEach { selected.add(it.uri) }
            renderSelection()
            adapter.notifyDataSetChanged()
        }
        binding.btnClearSelection.setOnClickListener {
            selected.clear()
            renderSelection()
            adapter.notifyDataSetChanged()
        }
        binding.btnSelectionActions.setOnClickListener {
            val docs = entries.filter { it.uri in selected }
            if (docs.isNotEmpty()) showActions(docs)
        }
        binding.editFilesSearch.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim().orEmpty()
                applyFilter()
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        })
        binding.listFiles.adapter = adapter
        binding.listFiles.setOnItemClickListener { _, _, pos, _ ->
            val doc = visible.getOrNull(pos) ?: return@setOnItemClickListener
            if (selected.isNotEmpty()) {
                toggleSelected(doc)
            } else if (doc.isDirectory) {
                stack.addLast(doc.uri)
                refresh()
            } else {
                openFile(doc)
            }
        }
        binding.listFiles.setOnItemLongClickListener { _, _, pos, _ ->
            val doc = visible.getOrNull(pos) ?: return@setOnItemLongClickListener true
            if (selected.isEmpty()) {
                selected.add(doc.uri)
                renderSelection()
                adapter.notifyDataSetChanged()
            } else {
                showActions(listOf(doc))
            }
            true
        }
        updateSortLabel()
        refresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(STATE_STACK, ArrayList(stack.map { it.toString() }))
        outState.putStringArrayList(STATE_SELECTED, ArrayList(selected.map { it.toString() }))
        outState.putString(STATE_QUERY, query)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (selected.isNotEmpty()) {
            selected.clear()
            renderSelection()
            adapter.notifyDataSetChanged()
        } else if (stack.size > 1) {
            goUp()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private fun goUp() {
        if (stack.size > 1) {
            stack.removeLast()
            selected.clear()
            refresh()
        } else {
            finish()
        }
    }

    private fun currentDir(): DocumentFile? = stack.lastOrNull()?.let { docFrom(it) }

    /**
     * The picked root is a tree URI; children from listFiles() are document
     * URIs inside that tree, which fromTreeUri would collapse back to root.
     */
    private fun docFrom(uri: Uri): DocumentFile =
        if (uri == rootUri) DocumentFile.fromTreeUri(this, uri)
        else DocumentFile.fromSingleUri(this, uri)

    private fun cycleSort() {
        sort = when (sort) {
            FileSort.NAME -> FileSort.SIZE
            FileSort.SIZE -> FileSort.DATE
            FileSort.DATE -> FileSort.NAME
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_SORT, sort.name).apply()
        updateSortLabel()
        refresh()
    }

    private fun updateSortLabel() {
        binding.btnFilesSort.text = getString(
            when (sort) {
                FileSort.NAME -> R.string.files_sort_name
                FileSort.SIZE -> R.string.files_sort_size
                FileSort.DATE -> R.string.files_sort_date
            }
        )
    }

    private fun refresh() {
        val dir = currentDir()
        binding.btnPaste.visibility = if (clipboard.isNotEmpty()) View.VISIBLE else View.GONE
        if (dir == null) {
            entries = emptyList()
            visible = emptyList()
            binding.txtFilesPath.text = getString(R.string.files_title)
            binding.txtFilesEmpty.text = getString(R.string.files_no_root)
            binding.txtFilesEmpty.visibility = View.VISIBLE
            adapter.notifyDataSetChanged()
            renderSelection()
            return
        }
        binding.progressFiles.visibility = View.VISIBLE
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val children = dir.listFiles().toList()
                    val infos = children.associateBy(
                        { it.uri },
                        {
                            FileEntryInfo(
                                it.name ?: "",
                                it.isDirectory,
                                if (it.isDirectory) 0 else it.length(),
                                it.lastModified()
                            )
                        }
                    )
                    val order = sortFileEntries(infos.values.toList(), sort)
                    val byKey = children.associateBy {
                        FileEntryInfo(
                            it.name ?: "",
                            it.isDirectory,
                            if (it.isDirectory) 0 else it.length(),
                            it.lastModified()
                        )
                    }
                    order.mapNotNull { byKey[it] }
                }.getOrNull()
            }
            binding.progressFiles.visibility = View.GONE
            if (loaded == null) {
                toast(getString(R.string.files_root_lost))
                entries = emptyList()
            } else {
                entries = loaded
            }
            binding.txtFilesPath.text = stack.mapNotNull { docFrom(it).name }.joinToString(" / ").ifEmpty { getString(R.string.files_title) }
            selected.retainAll(entries.map { it.uri }.toSet())
            applyFilter()
            renderSelection()
        }
    }

    private fun applyFilter() {
        visible = if (query.isEmpty()) entries else entries.filter {
            (it.name ?: "").contains(query, ignoreCase = true)
        }
        binding.txtFilesEmpty.text = getString(
            when {
                entries.isEmpty() -> R.string.files_empty
                else -> R.string.files_no_results
            }
        )
        binding.txtFilesEmpty.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    private fun toggleSelected(doc: DocumentFile) {
        if (!selected.remove(doc.uri)) selected.add(doc.uri)
        renderSelection()
        adapter.notifyDataSetChanged()
    }

    private fun renderSelection() {
        val count = selected.size
        binding.barSelection.visibility = if (count > 0) View.VISIBLE else View.GONE
        binding.txtSelection.visibility = if (count > 0) View.VISIBLE else View.GONE
        binding.txtSelection.text = getString(R.string.files_selected_count, count)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private val adapter = object : BaseAdapter() {
        override fun getCount() = visible.size
        override fun getItem(position: Int) = visible[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = if (convertView == null) {
                ItemFileBinding.inflate(layoutInflater, parent, false)
            } else {
                ItemFileBinding.bind(convertView)
            }
            val doc = visible[position]
            val name = doc.name ?: ""
            row.txtFileIcon.text = iconFor(doc)
            row.txtFileName.text = name
            row.txtFileMeta.text = if (doc.isDirectory) {
                getString(R.string.files_folder_meta)
            } else {
                "${FileNames.formatSize(doc.length())} · ${formatDate(doc.lastModified())}"
            }
            row.chkFileSelected.isChecked = doc.uri in selected
            row.chkFileSelected.visibility =
                if (selected.isNotEmpty()) View.VISIBLE else View.INVISIBLE
            row.root.contentDescription = name
            return row.root
        }
    }

    private fun iconFor(doc: DocumentFile): String {
        if (doc.isDirectory) return "📁"
        val mime = doc.type ?: ""
        val name = (doc.name ?: "").lowercase(Locale.ROOT)
        return when {
            name.endsWith(".zip") -> "🗜"
            mime.startsWith("image/") -> "🖼"
            mime.startsWith("video/") -> "🎬"
            mime.startsWith("audio/") -> "🎵"
            mime == "application/pdf" -> "📕"
            mime.startsWith("text/") -> "📄"
            name.endsWith(".apk") -> "📦"
            else -> "📄"
        }
    }

    private fun formatDate(millis: Long): String =
        if (millis <= 0) "-" else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(millis))

    // ---- Actions ----

    private fun showActions(docs: List<DocumentFile>) {
        val single = docs.singleOrNull()
        val labels = mutableListOf<Pair<Int, () -> Unit>>()
        if (single != null && !single.isDirectory) {
            labels += R.string.files_action_open to { openFile(single) }
        }
        labels += R.string.files_action_send to { sendViaWaveShare(docs) }
        labels += R.string.files_action_share to { shareDocs(docs) }
        labels += R.string.files_action_copy to { setClipboard(docs, cut = false) }
        labels += R.string.files_action_cut to { setClipboard(docs, cut = true) }
        if (single != null) {
            labels += R.string.files_action_rename to { promptRename(single) }
        }
        labels += R.string.files_action_compress to { compress(docs) }
        if (single != null && (single.name ?: "").lowercase(Locale.ROOT).endsWith(".zip")) {
            labels += R.string.files_action_extract to { extract(single) }
        }
        if (single != null) {
            labels += R.string.files_action_info to { showInfo(single) }
        }
        labels += R.string.files_action_delete to { confirmDelete(docs) }

        MaterialAlertDialogBuilder(this)
            .setTitle(single?.name ?: getString(R.string.files_selected_count, docs.size))
            .setItems(labels.map { getString(it.first) }.toTypedArray()) { _, idx ->
                labels[idx].second()
            }
            .show()
    }

    private fun openFile(doc: DocumentFile) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(doc.uri, doc.type ?: "*/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(intent) }
            .onFailure { toast(getString(R.string.files_no_app)) }
    }

    private fun sendViaWaveShare(docs: List<DocumentFile>) {
        val files = docs.filter { !it.isDirectory }
        if (files.isEmpty()) {
            toast(getString(R.string.files_failed, "폴더는 먼저 압축해 주세요"))
            return
        }
        val intent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_SEND_MULTIPLE
            type = "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files.map { it.uri }))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(intent)
    }

    private fun shareDocs(docs: List<DocumentFile>) {
        val files = docs.filter { !it.isDirectory }
        if (files.isEmpty()) {
            toast(getString(R.string.files_failed, "폴더는 먼저 압축해 주세요"))
            return
        }
        val intent = if (files.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = files[0].type ?: "*/*"
                putExtra(Intent.EXTRA_STREAM, files[0].uri)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files.map { it.uri }))
            }
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(intent, getString(R.string.files_action_share))) }
            .onFailure { toast(getString(R.string.files_no_app)) }
    }

    private fun setClipboard(docs: List<DocumentFile>, cut: Boolean) {
        clipboard = docs.map { it.uri }
        clipboardCut = cut
        binding.btnPaste.visibility = View.VISIBLE
        toast(
            getString(
                if (cut) R.string.files_cut_ready else R.string.files_clipboard_ready,
                docs.size
            )
        )
        selected.clear()
        renderSelection()
        adapter.notifyDataSetChanged()
    }

    private fun paste() {
        val dest = currentDir() ?: return
        val sources = clipboard
        val cut = clipboardCut
        if (sources.isEmpty()) return
        // Refuse pasting a folder into itself or its own subtree.
        val destKey = dest.uri.toString()
        if (sources.any { destKey.startsWith(it.toString()) }) {
            toast(getString(R.string.files_failed, "폴더를 자기 안에 붙여넣을 수 없어요"))
            return
        }
        runWork {
            var ok = 0
            for (uri in sources) {
                val src = docFrom(uri)
                if (copyInto(src, dest)) {
                    ok++
                    if (cut) deleteRecursive(src)
                }
            }
            ok
        }
        clipboard = emptyList()
        clipboardCut = false
    }

    private fun promptRename(doc: DocumentFile) {
        val input = EditText(this).apply {
            setText(doc.name ?: "")
            setSelection(text.length)
            minHeight = (48 * resources.displayMetrics.density).toInt()
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_rename_title)
            .setView(input)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val newName = FileNames.sanitizeNewName(input.text.toString())
                if (newName.isEmpty() || newName == doc.name) return@setPositiveButton
                runWork {
                    val renamed = runCatching {
                        DocumentsContract.renameDocument(contentResolver, doc.uri, newName)
                    }.getOrNull()
                    if (renamed != null || doc.renameTo(newName)) 1 else 0
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun promptNewFolder() {
        val dest = currentDir()
        if (dest == null) {
            rootPicker.launch(rootUri)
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

    private fun confirmDelete(docs: List<DocumentFile>) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_delete_title)
            .setMessage(getString(R.string.files_delete_message, docs.size))
            .setPositiveButton(R.string.files_action_delete) { _, _ ->
                runWork {
                    var ok = 0
                    for (doc in docs) if (deleteRecursive(doc)) ok++
                    ok
                }
                selected.clear()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showInfo(doc: DocumentFile) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.files_info_title)
            .setMessage(
                getString(
                    R.string.files_info_body,
                    doc.name ?: "",
                    if (doc.isDirectory) getString(R.string.files_folder_meta) else (doc.type ?: "-"),
                    if (doc.isDirectory) "-" else FileNames.formatSize(doc.length()),
                    formatDate(doc.lastModified())
                )
            )
            .setPositiveButton(R.string.help_close, null)
            .show()
    }

    private fun compress(docs: List<DocumentFile>) {
        val dest = currentDir() ?: return
        runWork {
            val base = if (docs.size == 1) {
                (docs[0].name ?: "archive").substringBeforeLast('.')
            } else {
                "WaveShare"
            }
            val zipName = FileNames.uniqueName(existingNames(dest), "$base.zip")
            val zipFile = dest.createFile("application/zip", zipName) ?: return@runWork 0
            val out = contentResolver.openOutputStream(zipFile.uri) ?: return@runWork 0
            ZipOutputStream(out.buffered()).use { zip ->
                for (doc in docs) addToZip(zip, doc, doc.name ?: "file")
            }
            1
        }
        selected.clear()
    }

    private fun addToZip(zip: ZipOutputStream, doc: DocumentFile, path: String) {
        if (doc.isDirectory) {
            zip.putNextEntry(ZipEntry("$path/"))
            zip.closeEntry()
            for (child in doc.listFiles()) {
                addToZip(zip, child, "$path/${child.name ?: "file"}")
            }
        } else {
            zip.putNextEntry(ZipEntry(path))
            contentResolver.openInputStream(doc.uri)?.use { it.copyTo(zip) }
            zip.closeEntry()
        }
    }

    private fun extract(doc: DocumentFile) {
        val dest = currentDir() ?: return
        runWork {
            val folderName = FileNames.uniqueName(
                existingNames(dest),
                (doc.name ?: "archive").substringBeforeLast('.').ifEmpty { "archive" }
            )
            val folder = dest.createDirectory(folderName) ?: return@runWork 0
            var count = 0
            val input = contentResolver.openInputStream(doc.uri) ?: return@runWork 0
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val segments = FileNames.safeZipEntrySegments(entry.name)
                    if (segments == null) {
                        zip.closeEntry()
                        continue // zip-slip attempt: skip the entry entirely
                    }
                    var dir = folder
                    var ok = true
                    for (segment in segments.dropLast(1)) {
                        dir = dir.findFile(segment)?.takeIf { it.isDirectory }
                            ?: dir.createDirectory(segment)
                            ?: run { ok = false; dir }
                        if (!ok) break
                    }
                    if (ok && !entry.isDirectory) {
                        val leaf = FileNames.uniqueName(existingNames(dir), segments.last())
                        val file = dir.createFile("application/octet-stream", leaf)
                        if (file != null) {
                            contentResolver.openOutputStream(file.uri)?.use { zip.copyTo(it) }
                            count++
                        }
                    }
                    zip.closeEntry()
                }
            }
            count
        }
    }

    // ---- SAF helpers (call on IO dispatcher) ----

    private fun existingNames(dir: DocumentFile): List<String> =
        dir.listFiles().mapNotNull { it.name }

    private fun copyInto(src: DocumentFile, destDir: DocumentFile): Boolean {
        val name = FileNames.uniqueName(existingNames(destDir), src.name ?: "file")
        return if (src.isDirectory) {
            val newDir = destDir.createDirectory(name) ?: return false
            src.listFiles().all { copyInto(it, newDir) }
        } else {
            val newFile = destDir.createFile(src.type ?: "application/octet-stream", name)
                ?: return false
            val input = contentResolver.openInputStream(src.uri) ?: return false
            val output = contentResolver.openOutputStream(newFile.uri) ?: return false
            input.use { i -> output.use { o -> i.copyTo(o) } }
            true
        }
    }

    private fun deleteRecursive(doc: DocumentFile): Boolean {
        if (doc.isDirectory) {
            doc.listFiles().forEach { deleteRecursive(it) }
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
                if (count > 0) toast(getString(R.string.files_done))
                else toast(getString(R.string.files_failed, ""))
            }.onFailure {
                toast(getString(R.string.files_failed, it.message ?: ""))
            }
            refresh()
        }
    }

    companion object {
        private const val PREFS = "waveshare_files"
        private const val KEY_ROOT = "files_root_uri"
        private const val KEY_SORT = "files_sort"
        private const val STATE_STACK = "state_stack"
        private const val STATE_SELECTED = "state_selected"
        private const val STATE_QUERY = "state_query"
    }
}
