package com.waveshare.app.viewer

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser

/**
 * Minimal EPUB reader: container.xml → OPF → spine → chapter XHTML text and images via jsoup.
 * No Android types; runs in JVM unit tests.
 *
 * Every entry read is bounded (per-entry bytes, cumulative bytes over the archive, and total
 * extracted characters) so a small zip-bomb EPUB cannot exhaust memory. When part of the book
 * is over a limit, what fits is returned with [Book.truncated] set and a notice appended.
 *
 * A chapter keeps its inline images in reading order as [Section.blocks] ([Block.Text] /
 * [Block.Image]). Only images stored inside the EPUB are referenced: `data:` URIs, remote
 * `http(s)://` URLs and other schemes are ignored so opening a book never makes a network
 * request, and relative paths may not climb out of the archive root (`..` traversal).
 */
object EpubReader {

    /** One ordered piece of a chapter: a run of text or an image stored in the EPUB. */
    sealed class Block {
        data class Text(val value: String) : Block()

        /** [entryPath] is the concrete ZIP entry name (case matched against the archive). */
        data class Image(val entryPath: String, val alt: String = "") : Block()
    }

    /**
     * [text] is kept for callers that only want the readable text (and for Office documents,
     * which build a single text section); [blocks] holds the same content interleaved with
     * images in reading order.
     */
    data class Section(
        val title: String,
        val text: String,
        val blocks: List<Block> = if (text.isEmpty()) emptyList() else listOf(Block.Text(text))
    )

    data class Book(val title: String, val sections: List<Section>, val truncated: Boolean = false)

    /** Per-image cap when reading an image entry out of an EPUB (8 MB). */
    const val MAX_IMAGE_BYTES = 8 * 1024 * 1024

    /** Total cap for a batch image read, so many entries cannot pile up in memory (32 MB). */
    const val MAX_TOTAL_IMAGE_BYTES = 32 * 1024 * 1024

    /** Most image blocks kept per chapter; extras are dropped instead of exploding views. */
    const val MAX_IMAGE_BLOCKS = 64

    // Structural caps: text/byte budgets alone do not stop a book made of tens
    // of thousands of one-character chapters or tiny <p> blocks, which would
    // explode section/block objects and the views built from them.
    const val MAX_SECTIONS = 2_000
    const val MAX_BLOCKS_PER_SECTION = 2_000
    const val MAX_MANIFEST_ITEMS = 10_000
    const val MAX_WALK_NODES = 200_000
    const val MAX_WALK_DEPTH = 64

    private val BLOCK_TAGS = setOf(
        "p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "li", "blockquote", "pre",
        "tr", "section", "article", "header", "footer", "figcaption", "dt", "dd"
    )

    /** `scheme:` prefix (http, https, data, file, javascript…): never a local EPUB entry. */
    private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.\\-]*:")

    fun parse(
        file: File,
        maxEntryBytes: Int = SafeRead.MAX_ENTRY_BYTES,
        maxTotalBytes: Long = SafeRead.MAX_TOTAL_BYTES,
        maxTextChars: Int = SafeRead.MAX_TEXT_CHARS
    ): Book? = runCatching {
        ZipFile(file).use { zip ->
            val reader = BudgetReader(SafeRead.ByteBudget(maxTotalBytes))
            val container = reader.read(zip, "META-INF/container.xml", maxEntryBytes) ?: return null
            val opfPath = Regex("<rootfile[^>]*full-path=\"([^\"]+)\"").find(container)?.groupValues?.get(1)
                ?: return null
            val opf = reader.read(zip, opfPath, maxEntryBytes) ?: return null
            val baseDir = opfPath.substringBeforeLast('/', "")
            val title = Regex("<dc:title[^>]*>(.*?)</dc:title>", RegexOption.DOT_MATCHES_ALL)
                .find(opf)?.groupValues?.get(1)?.let { unescape(it).trim() }
                ?.takeIf { it.isNotEmpty() } ?: file.name

            val manifest = HashMap<String, String>()
            var manifestTruncated = false
            Regex("<item\\b([^>]*)/?>").findAll(opf).forEach { m ->
                if (manifest.size >= MAX_MANIFEST_ITEMS) {
                    manifestTruncated = true
                    return@forEach
                }
                val attrs = m.groupValues[1]
                val id = attr(attrs, "id") ?: return@forEach
                val href = attr(attrs, "href") ?: return@forEach
                manifest[id] = href
            }
            val spineAll = Regex("<itemref\\b([^>]*)/?>").findAll(opf)
                .mapNotNull { attr(it.groupValues[1], "idref") }
                .toList()
            val spine = spineAll.take(MAX_SECTIONS)
            if (spineAll.size > MAX_SECTIONS) manifestTruncated = true

            val entries = EntryIndex(zip)
            val sections = mutableListOf<Section>()
            var totalChars = 0
            var textTruncated = false
            var blocksTruncated = false
            for (id in spine) {
                if (totalChars >= maxTextChars) {
                    textTruncated = true
                    break
                }
                val href = manifest[id] ?: continue
                val path = resolve(baseDir, href.substringBefore('#'))
                val html = reader.read(zip, path, maxEntryBytes) ?: continue
                val doc = Jsoup.parse(html)
                val body = doc.select("body").first() ?: doc
                val heading = doc.select("h1, h2, title").first()?.text()?.trim().orEmpty()
                val chapterDir = path.substringBeforeLast('/', "")
                // Keep only images that really exist in the archive (canonical entry name),
                // dropping external/data URIs, traversal attempts and missing files.
                var imageCount = 0
                val rawBlocks = extractBlocks(body, chapterDir)
                if (rawBlocks.size >= MAX_BLOCKS_PER_SECTION) blocksTruncated = true
                val blocks = rawBlocks.mapNotNull { b ->
                    when (b) {
                        is Block.Text -> b
                        is Block.Image -> entries.canonical(b.entryPath)?.let {
                            if (imageCount >= MAX_IMAGE_BLOCKS) null
                            else {
                                imageCount++
                                Block.Image(it, b.alt)
                            }
                        }
                    }
                }
                // Image-only chapters (cover, full-page illustrations) must survive.
                if (blocks.isEmpty()) continue
                val plain = blocksText(blocks)
                val room = maxTextChars - totalChars
                val finalBlocks: List<Block>
                if (plain.length > room) {
                    finalBlocks = capBlocks(blocks, room.coerceAtLeast(0))
                    totalChars = maxTextChars
                    textTruncated = true
                } else {
                    finalBlocks = blocks
                    totalChars += plain.length
                }
                val text = blocksText(finalBlocks)
                sections += Section(heading.ifEmpty { "챕터 ${sections.size + 1}" }, text, finalBlocks)
            }
            if (sections.isEmpty()) return@use null
            val truncated = reader.truncated || textTruncated || manifestTruncated || blocksTruncated
            val finished = if (truncated) withNotice(sections) else sections
            Book(title, finished, truncated)
        }
    }.getOrNull()

    /**
     * Reads a chapter body into ordered text and image blocks. [chapterDir] is the directory
     * of the chapter file inside the EPUB; relative image paths are resolved against it.
     */
    fun extractBlocks(root: Element, chapterDir: String = ""): List<Block> {
        val blocks = mutableListOf<Block>()
        val pending = StringBuilder()
        var nodesLeft = MAX_WALK_NODES

        fun flushText() {
            val cleaned = cleanText(pending.toString())
            pending.setLength(0)
            if (cleaned.isEmpty()) return
            if (blocks.size < MAX_BLOCKS_PER_SECTION) {
                blocks += Block.Text(cleaned)
            } else {
                // Past the block cap, fold further text into the last text block
                // (the caller's character budget still bounds its size) instead
                // of creating unbounded blocks/views.
                val last = blocks.lastOrNull()
                if (last is Block.Text) {
                    blocks[blocks.lastIndex] = Block.Text(last.value + "\n" + cleaned)
                }
            }
        }

        fun addImage(el: Element, src: String) {
            val resolved = resolveImagePath(chapterDir, src) ?: return
            val alt = el.attr("alt").trim()
            flushText()
            if (blocks.size < MAX_BLOCKS_PER_SECTION) blocks += Block.Image(resolved, alt)
        }

        fun walk(node: Node, depth: Int = 0) {
            if (depth > MAX_WALK_DEPTH || nodesLeft-- <= 0) return
            when (node) {
                is TextNode -> pending.append(node.text())
                is Element -> {
                    val tag = node.tagName().lowercase(Locale.ROOT)
                    if (tag == "br") {
                        pending.append('\n')
                        return
                    }
                    // Never surface script/style source as book text.
                    if (tag == "script" || tag == "style" || tag == "noscript") return
                    if (tag == "img") {
                        addImage(node, attrIgnoreCase(node, "src", "data-src"))
                        return
                    }
                    // SVG <image href="…"/> / <image xlink:href="…"/>
                    if (tag == "image") {
                        addImage(node, attrIgnoreCase(node, "xlink:href", "href"))
                        return
                    }
                    if (tag == "td" || tag == "th") {
                        // Separator before each cell (not after) so rows have no trailing tab.
                        if (pending.isNotEmpty() && pending.last() != '\n' && pending.last() != '\t') {
                            pending.append('\t')
                        }
                        for (c in node.childNodes()) walk(c, depth + 1)
                        return
                    }
                    val block = tag in BLOCK_TAGS
                    if (block && pending.isNotEmpty() && pending.last() != '\n') pending.append('\n')
                    for (c in node.childNodes()) walk(c, depth + 1)
                    if (block && pending.isNotEmpty() && pending.last() != '\n') pending.append('\n')
                }
            }
        }
        for (c in root.childNodes()) walk(c)
        flushText()
        return blocks
    }

    /** Extracts readable text from an HTML/XHTML body, keeping block breaks (images dropped). */
    fun extractText(root: Element): String = blocksText(extractBlocks(root, ""))

    /**
     * Resolves an image reference against the chapter's directory. Returns the archive path,
     * or null when the reference is external (`http`, `https`, `data:` …), empty, or climbs
     * out of the archive root via `..` (checked after percent-decoding, so `%2e%2e` cannot
     * smuggle a traversal through).
     */
    fun resolveImagePath(chapterDir: String, src: String): String? {
        val raw = src.trim()
        if (raw.isEmpty()) return null
        if (SCHEME.containsMatchIn(raw)) return null
        val bare = raw.substringBefore('#').substringBefore('?')
        if (bare.isEmpty()) return null
        val decoded = percentDecode(bare).replace('\\', '/')
        if ('\u0000' in decoded) return null
        val parts = ArrayList<String>()
        if (chapterDir.isNotEmpty()) {
            for (seg in chapterDir.split('/')) {
                if (seg.isNotEmpty() && seg != ".") parts.add(seg)
            }
        }
        for (seg in decoded.split('/')) {
            when (seg) {
                "", "." -> {}
                ".." -> {
                    if (parts.isEmpty()) return null
                    parts.removeAt(parts.size - 1)
                }
                else -> parts.add(seg)
            }
        }
        if (parts.isEmpty()) return null
        return parts.joinToString("/")
    }

    /**
     * Reads one image entry from an EPUB file, bounded to [maxBytes] (zip-bomb guard).
     * Returns null when the entry is missing, a directory, or larger than the cap.
     */
    fun readImageBytes(file: File, entryPath: String, maxBytes: Int = MAX_IMAGE_BYTES): ByteArray? =
        runCatching {
            ZipFile(file).use { zip -> readImageEntry(zip, entryPath, maxBytes) }
        }.getOrNull()

    /**
     * Reads several image entries keeping one [ZipFile] open (a chapter can hold many
     * illustrations). Each entry is still bounded to [maxBytes]; unreadable ones are omitted.
     */
    fun readImages(
        file: File,
        entryPaths: List<String>,
        maxBytes: Int = MAX_IMAGE_BYTES,
        maxTotalBytes: Int = MAX_TOTAL_IMAGE_BYTES
    ): Map<String, ByteArray> = runCatching {
        val out = LinkedHashMap<String, ByteArray>()
        var total = 0
        ZipFile(file).use { zip ->
            for (p in entryPaths) {
                if (p in out) continue
                if (total >= maxTotalBytes) break
                val room = minOf(maxBytes, maxTotalBytes - total)
                readImageEntry(zip, p, room)?.let {
                    out[p] = it
                    total += it.size
                }
            }
        }
        out
    }.getOrDefault(emptyMap())

    private fun readImageEntry(zip: ZipFile, entryPath: String, maxBytes: Int): ByteArray? {
        if (maxBytes <= 0) return null
        if (entryPath.isEmpty()) return null
        val entry = zip.getEntry(entryPath) ?: findEntryIgnoreCase(zip, entryPath) ?: return null
        if (entry.isDirectory) return null
        if (entry.size > maxBytes) return null
        return runCatching {
            zip.getInputStream(entry).use { input -> SafeRead.readBytesLimited(input, maxBytes) }
        }.getOrNull()
    }

    private fun findEntryIgnoreCase(zip: ZipFile, path: String): ZipEntry? {
        val target = normalizeEntryKey(path)
        val decoded = normalizeEntryKey(percentDecode(path))
        val e = zip.entries()
        while (e.hasMoreElements()) {
            val candidate = e.nextElement()
            if (candidate.isDirectory) continue
            val key = normalizeEntryKey(candidate.name)
            if (key == target || key == decoded) return candidate
        }
        return null
    }

    private fun normalizeEntryKey(name: String): String =
        name.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT)

    /** Decodes %XX escapes as UTF-8; `+` stays a literal plus (unlike form decoding). */
    internal fun percentDecode(input: String): String {
        if ('%' !in input) return input
        val out = ByteArrayOutputStream(input.length)
        var i = 0
        while (i < input.length) {
            val c = input[i]
            if (c == '%' && i + 2 < input.length) {
                val hi = Character.digit(input[i + 1], 16)
                val lo = Character.digit(input[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val cp = input.codePointAt(i)
            val bytes = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
            out.write(bytes, 0, bytes.size)
            i += Character.charCount(cp)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun blocksText(blocks: List<Block>): String =
        blocks.filterIsInstance<Block.Text>().joinToString("\n") { it.value }

    /**
     * Fits the text of [blocks] into [room] characters: keeps blocks in order until the text
     * budget runs out, cuts the overflowing text block with the truncation notice, and drops
     * whatever followed it.
     */
    private fun capBlocks(blocks: List<Block>, room: Int): List<Block> {
        val out = ArrayList<Block>()
        var used = 0
        var textBlocks = 0
        var imageBlocks = 0
        for (b in blocks) {
            when (b) {
                is Block.Image -> if (imageBlocks < MAX_IMAGE_BLOCKS) {
                    out += b
                    imageBlocks++
                }
                is Block.Text -> {
                    // Joined text puts one newline between consecutive text blocks.
                    val sep = if (textBlocks > 0) 1 else 0
                    val needed = sep + b.value.length
                    if (used + needed <= room) {
                        out += b
                        used += needed
                        textBlocks++
                    } else {
                        val allowed = (room - used - sep).coerceAtLeast(0)
                        val capped = SafeRead.capText(b.value, allowed)
                        if (capped.isNotEmpty()) out += Block.Text(capped)
                        return out
                    }
                }
            }
        }
        return out
    }

    private fun cleanText(raw: String): String = raw
        .lines()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .joinToString("\n")

    private fun attrIgnoreCase(el: Element, vararg names: String): String {
        for (name in names) {
            for (a in el.attributes()) {
                if (a.key.equals(name, ignoreCase = true)) {
                    val v = a.value.trim()
                    if (v.isNotEmpty()) return v
                }
            }
        }
        return ""
    }

    private fun withNotice(sections: List<Section>): List<Section> {
        if (sections.isEmpty()) return sections
        val last = sections.last()
        if (last.text.endsWith(SafeRead.TRUNCATION_NOTICE)) return sections
        val newText = last.text + SafeRead.TRUNCATION_NOTICE
        val newBlocks = last.blocks.toMutableList()
        val lastBlock = newBlocks.lastOrNull()
        if (lastBlock is Block.Text) {
            newBlocks[newBlocks.lastIndex] = Block.Text(lastBlock.value + SafeRead.TRUNCATION_NOTICE)
        } else {
            newBlocks += Block.Text(SafeRead.TRUNCATION_NOTICE)
        }
        return sections.dropLast(1) + last.copy(text = newText, blocks = newBlocks)
    }

    /** Case-insensitive ZIP entry lookup used to match `<img src>` paths to real entries. */
    private class EntryIndex(zip: ZipFile) {
        private val exact = HashSet<String>()
        private val folded = HashMap<String, String>()

        init {
            val e = zip.entries()
            while (e.hasMoreElements()) {
                val entry = e.nextElement()
                if (entry.isDirectory) continue
                val name = entry.name
                exact += name
                val key = normalizeEntryKey(name)
                if (key !in folded) folded[key] = name
                val decoded = normalizeEntryKey(percentDecode(name))
                if (decoded !in folded) folded[decoded] = name
            }
        }

        fun canonical(path: String): String? {
            if (path in exact) return path
            return folded[normalizeEntryKey(path)]
        }
    }

    /** Reads archive entries while enforcing the per-entry cap and the shared total budget. */
    private class BudgetReader(private val budget: SafeRead.ByteBudget) {
        var truncated = false
            private set

        fun read(zip: ZipFile, name: String, maxEntryBytes: Int): String? {
            if (budget.remaining <= 0L) {
                truncated = true
                return null
            }
            // Never read more than the remaining archive budget, even for an oversized entry.
            val allowed = minOf(maxEntryBytes.toLong(), budget.remaining).toInt()
            val candidates = listOf(name, name.replace("%20", " "), percentDecode(name)).distinct()
            for (c in candidates) {
                val e = zip.getEntry(c) ?: continue
                val res = zip.getInputStream(e).use { input ->
                    SafeRead.readTextLimited(input, allowed)
                }
                // Keep the readable prefix of an oversized entry (jsoup tolerates the
                // cut-off markup) so a large chapter shows what fits instead of
                // disappearing; the book is marked truncated either way.
                if (res.truncated) truncated = true
                if (!budget.canConsume(res.bytes.toLong())) {
                    truncated = true
                    return null
                }
                budget.consume(res.bytes.toLong())
                return res.text
            }
            return null
        }
    }

    private fun resolve(baseDir: String, href: String): String {
        val parts = (if (baseDir.isEmpty()) mutableListOf() else baseDir.split('/').toMutableList())
        for (seg in href.split('/')) {
            when (seg) {
                "", "." -> {}
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts.add(seg)
            }
        }
        return parts.joinToString("/")
    }

    private fun attr(attrs: String, name: String): String? =
        Regex("\\b$name=\"([^\"]*)\"").find(attrs)?.groupValues?.get(1)

    private fun unescape(s: String): String = Parser.unescapeEntities(s, false)
}
