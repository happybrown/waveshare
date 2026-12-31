package com.waveshare.app.util

import java.net.URLDecoder

/**
 * Pure string rules for Storage Access Framework URIs. No android.net.Uri / framework calls
 * are needed, so the rules can be unit tested on the JVM.
 *
 * SAF document URIs look like:
 *  - tree URI:            content://<authority>/tree/<treeId>
 *  - tree document URI:   content://<authority>/tree/<treeId>/document/<docId>
 *  - single document URI: content://<authority>/document/<docId>
 *
 * A tree document URI is what [androidx.documentfile.provider.DocumentFile.listFiles] hands
 * out for every child: it keeps the tree prefix so the child can still be listed / renamed,
 * which only works when it is opened with `DocumentFile.fromTreeUri`. Any other content://
 * URI (MediaStore rows, FileProvider URIs, ...) is NOT a document URI.
 */
object SafUriRules {

    /** Decoded path segments of a content:// URI, or null when it is not a content URI. */
    private fun contentSegments(uri: String?): List<String>? {
        if (uri == null) return null
        val schemeEnd = uri.indexOf("://")
        if (schemeEnd <= 0) return null
        if (!uri.substring(0, schemeEnd).equals("content", ignoreCase = true)) return null
        val rest = uri.substring(schemeEnd + 3)
        val slash = rest.indexOf('/')
        if (slash < 0) return null
        val path = rest.substring(slash).substringBefore('?').substringBefore('#')
        if (path.length < 2) return null
        return path.substring(1).split('/').map { decodeSegment(it) }
    }

    /** Percent-decoding for one path segment; '+' stays a literal plus (unlike query forms). */
    private fun decodeSegment(segment: String): String =
        runCatching { URLDecoder.decode(segment.replace("+", "%2B"), "UTF-8") }
            .getOrDefault(segment)

    /** content://a/tree/<treeId> (a folder picked with the system tree picker). */
    fun isTreeUri(uri: String?): Boolean {
        val s = contentSegments(uri) ?: return false
        return s.size == 2 && s[0] == "tree"
    }

    /** content://a/tree/<treeId>/document/<docId> — children listed from a tree folder. */
    fun isTreeDocumentUri(uri: String?): Boolean {
        val s = contentSegments(uri) ?: return false
        return s.size >= 4 && s[0] == "tree" && s[2] == "document"
    }

    /** content://a/document/<docId> — a single document without any tree grant. */
    fun isSingleDocumentUri(uri: String?): Boolean {
        val s = contentSegments(uri) ?: return false
        return s.size >= 2 && s[0] == "document"
    }

    /** True for SAF documents (tree, tree document, single document); false for MediaStore etc. */
    fun isDocumentUri(uri: String?): Boolean =
        isTreeUri(uri) || isTreeDocumentUri(uri) || isSingleDocumentUri(uri)

    /**
     * True when the URI must be opened with `DocumentFile.fromTreeUri` (tree backed, so it can
     * list children and rename). False → `DocumentFile.fromSingleUri`.
     */
    fun isTreeBacked(uri: String?): Boolean = isTreeUri(uri) || isTreeDocumentUri(uri)

    /**
     * Document id of a SAF document: the part after `/document/` (decoded), or the tree id for
     * a tree URI (a tree root is itself a document). Null when [uri] is not a document URI.
     */
    fun documentIdOf(uri: String?): String? {
        val s = contentSegments(uri) ?: return null
        return when {
            s.size >= 4 && s[0] == "tree" && s[2] == "document" -> s.subList(3, s.size).joinToString("/")
            s.size >= 2 && s[0] == "document" -> s.subList(1, s.size).joinToString("/")
            s.size == 2 && s[0] == "tree" -> s[1]
            else -> null
        }
    }

    /** Tree id of a tree URI or tree document URI; null otherwise. */
    fun treeIdOf(uri: String?): String? {
        val s = contentSegments(uri) ?: return null
        return if (s.size >= 2 && s[0] == "tree") s[1] else null
    }

    fun normalizeDocumentId(id: String): String = id.trim().trimEnd('/')

    /**
     * True when [candidateId] is [parentId] itself or one of its descendants. Document ids nest
     * by path ("primary:Download" → "primary:Download/Sub"), so a boundary-aware prefix check
     * is enough and never matches "Download2" against "Download".
     */
    fun isSameOrDescendantId(parentId: String?, candidateId: String?): Boolean {
        if (parentId.isNullOrBlank() || candidateId.isNullOrBlank()) return false
        val parent = normalizeDocumentId(parentId)
        val candidate = normalizeDocumentId(candidateId)
        if (parent.isEmpty()) return false
        return candidate == parent || candidate.startsWith("$parent/")
    }

    /**
     * Paste/copy guard: would copying the folder [sourceUri] into [destUri] put a folder inside
     * itself (or one of its own descendants)? Compares normalized document ids rather than raw
     * URI strings, because '/' inside a document id is percent-encoded ("%2F") and a plain
     * string prefix test on the encoded URIs is not reliable. Only folder sources can contain
     * the destination, so a file source never matches.
     */
    fun wouldCopyFolderIntoItself(sourceUri: String?, sourceIsDirectory: Boolean, destUri: String?): Boolean {
        if (!sourceIsDirectory) return false
        val sourceId = documentIdOf(sourceUri) ?: return false
        val destId = documentIdOf(destUri) ?: return false
        return isSameOrDescendantId(sourceId, destId)
    }
}
