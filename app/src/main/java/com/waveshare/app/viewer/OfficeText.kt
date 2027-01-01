package com.waveshare.app.viewer

import java.io.File
import java.util.zip.ZipFile
import org.jsoup.parser.Parser

/**
 * Extracts readable text from Office Open XML files (docx / xlsx / pptx) using only
 * java.util.zip and regexes — no POI, so the APK stays small and API 22 works.
 */
object OfficeText {

    fun extract(name: String, file: File): String? = runCatching {
        when (ViewerKind.extensionOf(name)) {
            "docx" -> extractDocx(file)
            "pptx" -> extractPptx(file)
            "xlsx" -> extractXlsx(file)
            else -> null
        }
    }.getOrNull()

    // ---- docx ----

    fun docx(xml: String): String {
        val sb = StringBuilder()
        val para = Regex("<w:p[ >].*?</w:p>|<w:p/>", RegexOption.DOT_MATCHES_ALL)
        val textTag = Regex("<w:t[^>]*>(.*?)</w:t>", RegexOption.DOT_MATCHES_ALL)
        for (m in para.findAll(xml)) {
            val line = textTag.findAll(m.value).joinToString("") { unescape(it.groupValues[1]) }
            if (line.isNotBlank()) sb.append(line).append('\n')
        }
        return sb.toString().trim()
    }

    private fun extractDocx(file: File): String? = ZipFile(file).use { zip ->
        val entry = zip.getEntry("word/document.xml") ?: return null
        val xml = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
        docx(xml).ifBlank { null }
    }

    // ---- pptx ----

    fun pptx(slides: List<Pair<String, String>>): String {
        val sb = StringBuilder()
        slides.forEachIndexed { i, (_, xml) ->
            val texts = Regex("<a:t[^>]*>(.*?)</a:t>", RegexOption.DOT_MATCHES_ALL)
                .findAll(xml)
                .map { unescape(it.groupValues[1]).trim() }
                .filter { it.isNotEmpty() }
                .toList()
            if (texts.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append("\n\n")
                sb.append("── 슬라이드 ${i + 1} ──\n")
                sb.append(texts.joinToString("\n"))
            }
        }
        return sb.toString().trim()
    }

    private fun extractPptx(file: File): String? = ZipFile(file).use { zip ->
        val slides = zip.entries().asSequence()
            .filter { it.name.matches(Regex("ppt/slides/slide\\d+\\.xml")) }
            .sortedBy { it.name.filter { ch -> ch.isDigit() }.toIntOrNull() ?: 0 }
            .map { e ->
                val xml = zip.getInputStream(e).bufferedReader(Charsets.UTF_8).use { it.readText() }
                e.name to xml
            }
            .toList()
        if (slides.isEmpty()) null else pptx(slides).ifBlank { null }
    }

    // ---- xlsx ----

    fun sharedStrings(xml: String?): List<String> {
        if (xml == null) return emptyList()
        val si = Regex("<si>(.*?)</si>", RegexOption.DOT_MATCHES_ALL)
        val t = Regex("<t[^>]*>(.*?)</t>", RegexOption.DOT_MATCHES_ALL)
        return si.findAll(xml).map { m ->
            t.findAll(m.groupValues[1]).joinToString("") { unescape(it.groupValues[1]) }
        }.toList()
    }

    fun xlsxSheet(xml: String, shared: List<String>): String {
        val sb = StringBuilder()
        val rowRe = Regex("<row[^>]*>(.*?)</row>", RegexOption.DOT_MATCHES_ALL)
        val cellRe = Regex("<c([^>]*)>(.*?)</c>", RegexOption.DOT_MATCHES_ALL)
        val typeRe = Regex("\\bt=\"(\\w+)\"")
        val vRe = Regex("<v>(.*?)</v>", RegexOption.DOT_MATCHES_ALL)
        val tRe = Regex("<t[^>]*>(.*?)</t>", RegexOption.DOT_MATCHES_ALL)
        for (rm in rowRe.findAll(xml)) {
            val cells = cellRe.findAll(rm.groupValues[1]).map { cm ->
                val attrs = cm.groupValues[1]
                val inner = cm.groupValues[2]
                when (typeRe.find(attrs)?.groupValues?.get(1)) {
                    "s" -> vRe.find(inner)?.groupValues?.get(1)?.toIntOrNull()
                        ?.let { shared.getOrNull(it) } ?: ""
                    "inlineStr" -> tRe.find(inner)?.groupValues?.get(1)?.let { unescape(it) } ?: ""
                    "str" -> vRe.find(inner)?.groupValues?.get(1)?.let { unescape(it) } ?: ""
                    else -> vRe.find(inner)?.groupValues?.get(1) ?: ""
                }
            }.toList()
            if (cells.any { it.isNotBlank() }) sb.append(cells.joinToString("\t")).append('\n')
        }
        return sb.toString().trimEnd()
    }

    private fun extractXlsx(file: File): String? = ZipFile(file).use { zip ->
        val sharedEntry = zip.getEntry("xl/sharedStrings.xml")
        val shared = sharedEntry?.let {
            sharedStrings(zip.getInputStream(it).bufferedReader(Charsets.UTF_8).use { r -> r.readText() })
        } ?: emptyList()
        val sheets = zip.entries().asSequence()
            .filter { it.name.matches(Regex("xl/worksheets/sheet\\d+\\.xml")) }
            .sortedBy { it.name.filter { ch -> ch.isDigit() }.toIntOrNull() ?: 0 }
            .toList()
        if (sheets.isEmpty()) return null
        val sb = StringBuilder()
        sheets.forEachIndexed { i, e ->
            val xml = zip.getInputStream(e).bufferedReader(Charsets.UTF_8).use { it.readText() }
            val body = xlsxSheet(xml, shared)
            if (body.isNotBlank()) {
                if (sb.isNotEmpty()) sb.append("\n\n")
                if (sheets.size > 1) sb.append("── 시트 ${i + 1} ──\n")
                sb.append(body)
            }
        }
        sb.toString().ifBlank { null }
    }

    private fun unescape(s: String): String = Parser.unescapeEntities(s, false)
}
