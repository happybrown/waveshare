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
 */
object EpubReader {

    data class Section(val title: String, val text: String)

    data class Book(val title: String, val sections: List<Section>)

    private val BLOCK_TAGS = setOf(
        "p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "li", "blockquote", "pre",
        "tr", "section", "article", "header", "footer", "figcaption", "dt", "dd"
    )

    fun parse(file: File): Book? = runCatching {
        ZipFile(file).use { zip ->
            val container = readEntry(zip, "META-INF/container.xml") ?: return null
            val opfPath = Regex("<rootfile[^>]*full-path=\"([^\"]+)\"").find(container)?.groupValues?.get(1)
                ?: return null
            val opf = readEntry(zip, opfPath) ?: return null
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
            spine.forEach { id ->
                val href = manifest[id] ?: return@forEach
                val path = resolve(baseDir, href.substringBefore('#'))
                val html = readEntry(zip, path) ?: return@forEach
                val doc = Jsoup.parse(html)
                val body = doc.select("body").first() ?: doc
                val heading = doc.select("h1, h2, title").first()?.text()?.trim().orEmpty()
                val text = extractText(body)
                if (text.isNotBlank()) {
                    sections += Section(heading.ifEmpty { "챕터 ${sections.size + 1}" }, text)
                }
            }
            if (sections.isEmpty()) null else Book(title, sections)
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

    private fun readEntry(zip: ZipFile, name: String): String? {
        val candidates = listOf(name, name.replace("%20", " "))
        for (c in candidates) {
            val e = zip.getEntry(c) ?: continue
            return zip.getInputStream(e).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        return null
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
