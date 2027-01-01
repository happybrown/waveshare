package com.waveshare.app.viewer

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import org.jsoup.parser.Parser

/**
 * Extracts readable text from Office Open XML files (docx / xlsx / pptx) using only
 * java.util.zip and regexes — no POI, so the APK stays small and API 22 works.
 *
 * Entry reads are bounded (per-entry bytes, cumulative bytes, total characters) so a zip-bomb
 * document cannot exhaust memory; when part of a document is over a limit the rest is dropped
 * and a notice is appended.
 */
object OfficeText {

    private val SLIDE_RE = Regex("ppt/slides/slide\\d+\\.xml")
    private val SHEET_RE = Regex("xl/worksheets/sheet\\d+\\.xml")

    fun extract(
        name: String,
        file: File,
        maxEntryBytes: Int = SafeRead.MAX_ENTRY_BYTES,
        maxTotalBytes: Long = SafeRead.MAX_TOTAL_BYTES,
        maxTextChars: Int = SafeRead.MAX_TEXT_CHARS
    ): String? = runCatching {
        when (ViewerKind.extensionOf(name)) {
            "docx" -> extractDocx(file, maxEntryBytes, maxTotalBytes, maxTextChars)
            "pptx" -> extractPptx(file, maxEntryBytes, maxTotalBytes, maxTextChars)
            "xlsx" -> extractXlsx(file, maxEntryBytes, maxTotalBytes, maxTextChars)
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

    private fun extractDocx(
        file: File,
        maxEntryBytes: Int,
        maxTotalBytes: Long,
        maxTextChars: Int
    ): String? = ZipFile(file).use { zip ->
        val entry = zip.getEntry("word/document.xml") ?: return@use null
        val budget = SafeRead.ByteBudget(maxTotalBytes)
        val res = readLimited(zip, entry, maxEntryBytes, budget) ?: return@use null
        val text = docx(res.text).ifBlank { null } ?: return@use null
        finish(text, res.truncated, maxTextChars)
    }

    // ---- pptx ----

    fun pptx(slides: List<Pair<String, String>>): String = pptxLimited(slides, Int.MAX_VALUE).first

    /** Returns the text and whether it was cut at [maxChars]. */
    private fun pptxLimited(slides: List<Pair<String, String>>, maxChars: Int): Pair<String, Boolean> {
        val sb = StringBuilder()
        var cut = false
        slides.forEachIndexed { i, (_, xml) ->
            val texts = Regex("<a:t[^>]*>(.*?)</a:t>", RegexOption.DOT_MATCHES_ALL)
                .findAll(xml)
                .map { unescape(it.groupValues[1]).trim() }
                .filter { it.isNotEmpty() }
                .toList()
            if (texts.isNotEmpty()) {
                val chunk = StringBuilder()
                if (sb.isNotEmpty()) chunk.append("\n\n")
                chunk.append("── 슬라이드 ${i + 1} ──\n")
                chunk.append(texts.joinToString("\n"))
                val room = maxChars - sb.length
                if (chunk.length > room) {
                    if (room > 0) sb.append(chunk.substring(0, room))
                    cut = true
                    return sb.toString().trim() to true
                }
                sb.append(chunk)
            }
        }
        return sb.toString().trim() to cut
    }

    private fun extractPptx(
        file: File,
        maxEntryBytes: Int,
        maxTotalBytes: Long,
        maxTextChars: Int
    ): String? = ZipFile(file).use { zip ->
        val budget = SafeRead.ByteBudget(maxTotalBytes)
        var dropped = false
        val slides = zip.entries().asSequence()
            .filter { SLIDE_RE.matches(it.name) }
            .sortedBy { e -> e.name.filter { ch -> ch.isDigit() }.toIntOrNull() ?: 0 }
            .map { e ->
                val res = readLimited(zip, e, maxEntryBytes, budget)
                if (res == null) {
                    dropped = true
                    null
                } else {
                    if (res.truncated) dropped = true
                    e.name to res.text
                }
            }
            .filterNotNull()
            .toList()
        if (slides.isEmpty()) return@use null
        val (text, cut) = pptxLimited(slides, maxTextChars)
        if (text.isBlank()) return@use null
        finish(text, dropped || cut, maxTextChars)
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

    private fun extractXlsx(
        file: File,
        maxEntryBytes: Int,
        maxTotalBytes: Long,
        maxTextChars: Int
    ): String? = ZipFile(file).use { zip ->
        val budget = SafeRead.ByteBudget(maxTotalBytes)
        var dropped = false
        val sharedEntry = zip.getEntry("xl/sharedStrings.xml")
        val shared = if (sharedEntry == null) {
            emptyList()
        } else {
            val res = readLimited(zip, sharedEntry, maxEntryBytes, budget)
            if (res == null) {
                dropped = true
                emptyList()
            } else {
                if (res.truncated) dropped = true
                sharedStrings(res.text)
            }
        }
        val sheets = zip.entries().asSequence()
            .filter { SHEET_RE.matches(it.name) }
            .sortedBy { e -> e.name.filter { ch -> ch.isDigit() }.toIntOrNull() ?: 0 }
            .toList()
        if (sheets.isEmpty()) return@use null
        val sb = StringBuilder()
        for ((i, e) in sheets.withIndex()) {
            if (sb.length >= maxTextChars) {
                dropped = true
                break
            }
            val res = readLimited(zip, e, maxEntryBytes, budget)
            if (res == null) {
                dropped = true
                continue
            }
            if (res.truncated) dropped = true
            val body = xlsxSheet(res.text, shared)
            if (body.isNotBlank()) {
                val chunk = StringBuilder()
                if (sb.isNotEmpty()) chunk.append("\n\n")
                if (sheets.size > 1) chunk.append("── 시트 ${i + 1} ──\n")
                chunk.append(body)
                val room = maxTextChars - sb.length
                if (chunk.length > room) {
                    if (room > 0) sb.append(chunk.substring(0, room))
                    dropped = true
                    break
                }
                sb.append(chunk)
            }
        }
        if (sb.isEmpty()) return@use null
        finish(sb.toString().trim(), dropped, maxTextChars)
    }

    private fun finish(text: String, truncated: Boolean, maxTextChars: Int): String {
        var out = SafeRead.capText(text, maxTextChars)
        if (truncated && !out.endsWith(SafeRead.TRUNCATION_NOTICE)) {
            out += SafeRead.TRUNCATION_NOTICE
        }
        return out
    }

    private fun readLimited(
        zip: ZipFile,
        entry: ZipEntry,
        maxEntryBytes: Int,
        budget: SafeRead.ByteBudget
    ): SafeRead.TextResult? {
        if (budget.remaining <= 0L) return null
        // Never read more than the remaining archive budget, even for an oversized entry.
        val allowed = minOf(maxEntryBytes.toLong(), budget.remaining).toInt()
        val res = runCatching {
            zip.getInputStream(entry).use { SafeRead.readTextLimited(it, allowed) }
        }.getOrNull() ?: return null
        // A truncated entry still yields its readable prefix: the regex extractors only
        // match complete elements, so a large legitimate document shows what fits
        // (with a truncation notice) instead of failing to open at all.
        if (!budget.canConsume(res.bytes.toLong())) return null
        budget.consume(res.bytes.toLong())
        return res
    }

    private fun unescape(s: String): String = Parser.unescapeEntities(s, false)
}
