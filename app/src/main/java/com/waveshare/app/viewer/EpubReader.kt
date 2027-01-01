package com.waveshare.app.viewer

import java.io.File
import java.util.zip.ZipFile
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser

/**
 * Minimal EPUB reader: container.xml → OPF → spine → chapter XHTML text via jsoup.
 * No Android types; runs in JVM unit tests.
 *
 * Every entry read is bounded (per-entry bytes, cumulative bytes over the archive, and total
 * extracted characters) so a small zip-bomb EPUB cannot exhaust memory. When part of the book
 * is over a limit, what fits is returned with [Book.truncated] set and a notice appended.
 */
object EpubReader {

    data class Section(val title: String, val text: String)

    data class Book(val title: String, val sections: List<Section>, val truncated: Boolean = false)

    private val BLOCK_TAGS = setOf(
        "p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "li", "blockquote", "pre",
        "tr", "section", "article", "header", "footer", "figcaption", "dt", "dd"
    )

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
            Regex("<item\\b([^>]*)/?>").findAll(opf).forEach { m ->
                val attrs = m.groupValues[1]
                val id = attr(attrs, "id") ?: return@forEach
                val href = attr(attrs, "href") ?: return@forEach
                manifest[id] = href
            }
            val spine = Regex("<itemref\\b([^>]*)/?>").findAll(opf)
                .mapNotNull { attr(it.groupValues[1], "idref") }
                .toList()

            val sections = mutableListOf<Section>()
            var totalChars = 0
            var textTruncated = false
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
                var text = extractText(body)
                if (text.isBlank()) continue
                val room = maxTextChars - totalChars
                if (text.length > room) {
                    text = SafeRead.capText(text, room.coerceAtLeast(0))
                    totalChars = maxTextChars
                    textTruncated = true
                } else {
                    totalChars += text.length
                }
                sections += Section(heading.ifEmpty { "챕터 ${sections.size + 1}" }, text)
            }
            if (sections.isEmpty()) return@use null
            val truncated = reader.truncated || textTruncated
            val finished = if (truncated) withNotice(sections) else sections
            Book(title, finished, truncated)
        }
    }.getOrNull()

    /** Extracts readable text from an HTML/XHTML body, keeping block breaks. */
    fun extractText(root: Element): String {
        val sb = StringBuilder()
        fun walk(node: Node) {
            when (node) {
                is TextNode -> sb.append(node.text())
                is Element -> {
                    val tag = node.tagName().lowercase()
                    if (tag == "br") {
                        sb.append('\n')
                        return
                    }
                    // Never surface script/style source as book text.
                    if (tag == "script" || tag == "style" || tag == "noscript") return
                    if (tag == "td" || tag == "th") {
                        // Separator before each cell (not after) so rows have no trailing tab.
                        if (sb.isNotEmpty() && sb.last() != '\n' && sb.last() != '\t') sb.append('\t')
                        for (c in node.childNodes()) walk(c)
                        return
                    }
                    val block = tag in BLOCK_TAGS
                    if (block && sb.isNotEmpty() && sb.last() != '\n') sb.append('\n')
                    for (c in node.childNodes()) walk(c)
                    if (block && sb.isNotEmpty() && sb.last() != '\n') sb.append('\n')
                }
            }
        }
        for (c in root.childNodes()) walk(c)
        return sb.toString()
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    private fun withNotice(sections: List<Section>): List<Section> {
        if (sections.isEmpty()) return sections
        val last = sections.last()
        if (last.text.endsWith(SafeRead.TRUNCATION_NOTICE)) return sections
        return sections.dropLast(1) + last.copy(text = last.text + SafeRead.TRUNCATION_NOTICE)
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
            val candidates = listOf(name, name.replace("%20", " "))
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
