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

    // Structural caps: byte/char budgets do not stop a document built from
    // hundreds of thousands of empty elements (empty <si></si> shared strings,
    // one-character paragraphs), which would pile up list entries and regex
    // work. Past these counts the rest is dropped with the truncation notice.
    const val MAX_SHARED_STRINGS = 100_000
    const val MAX_PARAGRAPHS = 50_000
    const val MAX_SLIDES = 2_000
    const val MAX_SHEETS = 256
    const val MAX_ROWS = 100_000
    const val MAX_CELLS = 500_000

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
        var count = 0
        for (m in para.findAll(xml)) {
            if (++count > MAX_PARAGRAPHS) {
                sb.append(SafeRead.TRUNCATION_NOTICE)
                break
            }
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
            .take(MAX_SLIDES + 1)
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

    /** Excel's own per-cell character limit; a longer shared string is not a real cell. */
    const val MAX_CELL_CHARS = 32_767

    fun sharedStrings(xml: String?): List<String> =
        sharedStringsLimited(xml, SafeRead.MAX_TEXT_CHARS).first

    /**
     * Shared strings bounded three ways: each string is cut at [MAX_CELL_CHARS], the
     * cumulative kept characters at [maxTotalChars], and entries past that budget are
     * dropped (cells referencing them render blank). The per-string cap is applied
     * while joining an <si>'s <t> runs, not after. Returns the strings and whether
     * anything was cut, so the caller can show the truncation notice. Without the
     * cumulative cap a small sharedStrings.xml could still pin megabytes that every
     * referencing cell then multiplies into the sheet text.
     */
    private fun sharedStringsLimited(xml: String?, maxTotalChars: Int): Pair<List<String>, Boolean> {
        if (xml == null) return emptyList<String>() to false
        val si = Regex("<si>(.*?)</si>", RegexOption.DOT_MATCHES_ALL)
        val t = Regex("<t[^>]*>(.*?)</t>", RegexOption.DOT_MATCHES_ALL)
        val out = ArrayList<String>()
        var total = 0
        var cut = false
        for (m in si.findAll(xml)) {
            if (out.size >= MAX_SHARED_STRINGS) {
                cut = true
                break
            }
            val room = maxTotalChars - total
            if (room <= 0) {
                cut = true
                break
            }
            // Join under the cap, run by run: one <si> can hold arbitrarily many
            // <t> runs, so joining first and truncating after would still build
            // the whole oversized string. Stop scanning runs once the cap is
            // crossed; a run that exactly fills it is not a cut.
            val cap = minOf(MAX_CELL_CHARS, room)
            val joined = StringBuilder(minOf(cap, 8192))
            for (run in t.findAll(m.groupValues[1])) {
                val piece = unescape(run.groupValues[1])
                if (piece.isEmpty()) continue
                val remaining = cap - joined.length
                if (piece.length > remaining) {
                    if (remaining > 0) joined.append(piece, 0, remaining)
                    cut = true
                    break
                }
                joined.append(piece)
            }
            val kept = joined.toString()
            out.add(kept)
            total += kept.length
        }
        return out to cut
    }

    fun xlsxSheet(xml: String, shared: List<String>): String =
        xlsxSheetLimited(xml, shared, SafeRead.MAX_TEXT_CHARS).first

    /**
     * Sheet text bounded by a character budget that is checked as each cell is added,
     * not after the whole sheet is built: a sheet whose cells all reference one long
     * shared string would otherwise expand a few-KB entry into an unbounded
     * StringBuilder and OOM before any final cap could run. A cell that crosses the
     * budget is cut to the remaining room and the rest of the sheet is dropped.
     * Returns the text (at most [maxChars] characters) and whether it was cut.
     */
    private fun xlsxSheetLimited(
        xml: String,
        shared: List<String>,
        maxChars: Int
    ): Pair<String, Boolean> {
        if (maxChars <= 0) return "" to xml.contains("<c")
        val sb = StringBuilder(minOf(maxChars, 8192))
        val rowRe = Regex("<row[^>]*>(.*?)</row>", RegexOption.DOT_MATCHES_ALL)
        val cellRe = Regex("<c([^>]*)>(.*?)</c>", RegexOption.DOT_MATCHES_ALL)
        val typeRe = Regex("\\bt=\"(\\w+)\"")
        val vRe = Regex("<v>(.*?)</v>", RegexOption.DOT_MATCHES_ALL)
        val tRe = Regex("<t[^>]*>(.*?)</t>", RegexOption.DOT_MATCHES_ALL)
        var cutNotice = false
        var rowCount = 0
        var cellCount = 0
        for (rm in rowRe.findAll(xml)) {
            if (++rowCount > MAX_ROWS) return sb.toString().trimEnd() to true
            // The row is assembled separately (itself bounded by the remaining budget)
            // because an all-blank row is skipped entirely.
            val rowBudget = maxChars - sb.length
            if (rowBudget <= 0) return sb.toString().trimEnd() to true
            val row = StringBuilder(minOf(rowBudget, 1024))
            var rowHasText = false
            var firstCell = true
            var cellCut = false
            var budgetCut = false
            for (cm in cellRe.findAll(rm.groupValues[1])) {
                if (++cellCount > MAX_CELLS) {
                    budgetCut = true
                    break
                }
                val attrs = cm.groupValues[1]
                val inner = cm.groupValues[2]
                val raw = when (typeRe.find(attrs)?.groupValues?.get(1)) {
                    "s" -> vRe.find(inner)?.groupValues?.get(1)?.toIntOrNull()
                        ?.let { shared.getOrNull(it) } ?: ""
                    "inlineStr" -> tRe.find(inner)?.groupValues?.get(1)?.let { unescape(it) } ?: ""
                    "str" -> vRe.find(inner)?.groupValues?.get(1)?.let { unescape(it) } ?: ""
                    else -> vRe.find(inner)?.groupValues?.get(1) ?: ""
                }
                // Per-cell cap as well: inline strings bypass the shared-string limit.
                val cell = if (raw.length > MAX_CELL_CHARS) {
                    cellCut = true
                    raw.substring(0, MAX_CELL_CHARS)
                } else {
                    raw
                }
                if (cell.isNotBlank()) rowHasText = true
                val separator = if (firstCell) 0 else 1
                val room = rowBudget - row.length - separator
                if (room < 0 || cell.length > room) {
                    // Keep the prefix that fits, then stop: later cells/rows are dropped.
                    if (room > 0) {
                        if (!firstCell) row.append('\t')
                        row.append(cell, 0, room)
                        if (cell.substring(0, room).isNotBlank()) rowHasText = true
                    }
                    budgetCut = true
                    break
                }
                if (!firstCell) row.append('\t')
                row.append(cell)
                firstCell = false
            }
            if (rowHasText) {
                sb.append(row)
                if (budgetCut) return sb.toString().trimEnd() to true
                if (sb.length < maxChars) sb.append('\n')
            } else if (budgetCut) {
                return sb.toString().trimEnd() to true
            }
            if (cellCut) cutNotice = true
        }
        return sb.toString().trimEnd() to cutNotice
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
                // The kept shared strings can never usefully exceed the output budget.
                val (strings, cut) = sharedStringsLimited(res.text, maxTextChars)
                if (cut) dropped = true
                strings
            }
        }
        val sheets = zip.entries().asSequence()
            .filter { SHEET_RE.matches(it.name) }
            .sortedBy { e -> e.name.filter { ch -> ch.isDigit() }.toIntOrNull() ?: 0 }
            .take(MAX_SHEETS + 1)
            .toList()
        if (sheets.size > MAX_SHEETS) dropped = true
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
            val header = StringBuilder()
            if (sb.isNotEmpty()) header.append("\n\n")
            if (sheets.size > 1) header.append("── 시트 ${i + 1} ──\n")
            // Hand the sheet only the characters still left in the document budget so
            // cell expansion is stopped while building, not after it has ballooned.
            val bodyBudget = maxTextChars - sb.length - header.length
            if (bodyBudget <= 0) {
                dropped = true
                break
            }
            val (body, cut) = xlsxSheetLimited(res.text, shared, bodyBudget)
            if (cut) dropped = true
            if (body.isNotBlank()) {
                sb.append(header).append(body)
                if (cut) break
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
