package com.waveshare.app.update

import java.util.Locale

/**
 * Reads the bundled CHANGELOG.md (Keep a Changelog format) for the settings changelog.
 *
 * [parse] turns the markdown into structured version entries ([VersionEntry]) with sections
 * ([Category]) and nested bullets, so the changelog sheet can draw version cards, coloured
 * Korean category chips and collapsible history instead of one wall of text. [format] keeps the
 * old plain-text rendering for anything that still wants a single string. Pure JVM so it is
 * unit-tested.
 */
internal object ChangelogText {

    const val UNRELEASED = "Unreleased"

    /** Keep a Changelog section headings with the Korean chip label shown in the app. */
    enum class Category(val heading: String, val label: String) {
        ADDED("Added", "추가"),
        FIXED("Fixed", "수정"),
        CHANGED("Changed", "변경"),
        SECURITY("Security", "보안"),
        REMOVED("Removed", "제거"),
        DEPRECATED("Deprecated", "지원 중단"),
        OTHER("", "기타");

        companion object {
            /** Maps a `### Added`-style heading to a category; unknown headings become [OTHER]. */
            fun of(heading: String): Category {
                val key = heading.trim().trimEnd(':').trim().lowercase(Locale.US)
                return entries.firstOrNull { it.heading.isNotEmpty() && it.heading.lowercase(Locale.US) == key }
                    ?: OTHER
            }
        }
    }

    /** One bullet of a section. [depth] 0 is a top-level item, 1+ is a nested sub-item. */
    data class Line(val text: String, val depth: Int)

    data class Section(val category: Category, val heading: String, val lines: List<Line>)

    /** One released version: `## [0.27.0] - 2027-01-01` and everything under it. */
    data class VersionEntry(
        val version: String,
        val date: String?,
        val sections: List<Section>,
    ) {
        val isUnreleased: Boolean get() = version.equals(UNRELEASED, ignoreCase = true)

        /** "v0.27.0" (or "출시 예정" for the Unreleased heading). */
        val label: String
            get() = when {
                isUnreleased -> "출시 예정"
                version.startsWith("v", ignoreCase = true) -> version
                else -> "v$version"
            }

        /** Number of top-level bullet items across all sections. */
        val itemCount: Int get() = sections.sumOf { section -> section.lines.count { it.depth == 0 } }
    }

    private val VERSION_HEADING = Regex("""^##\s+\[([^\]]+)](?:\s*-\s*(.+))?\s*$""")

    /**
     * Parses Keep a Changelog markdown into version entries in file order (newest first), with
     * inline markdown (`**`, backticks, `[text](url)`) stripped from the item text.
     */
    fun parse(markdown: String): List<VersionEntry> {
        val versions = mutableListOf<VersionEntry>()
        var version: String? = null
        var date: String? = null
        var sections = mutableListOf<Section>()
        var heading: String? = null
        var lines = mutableListOf<Line>()

        fun flushSection() {
            val h = heading
            if (h != null) {
                sections.add(Section(Category.of(h), h, lines.toList()))
            }
            lines = mutableListOf()
            heading = null
        }

        fun flushVersion() {
            flushSection()
            val v = version
            if (v != null) {
                versions.add(VersionEntry(v, date, sections.toList()))
            }
            sections = mutableListOf()
        }

        for (raw in markdown.lineSequence()) {
            val line = raw.trimEnd()
            val trimmed = line.trim()
            val match = VERSION_HEADING.matchEntire(trimmed)
            when {
                match != null -> {
                    flushVersion()
                    version = match.groupValues[1].trim()
                    date = match.groupValues.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
                }
                version == null -> Unit // title and format notes before the first version
                trimmed.startsWith("### ") -> {
                    flushSection()
                    heading = trimmed.removePrefix("### ").trim()
                }
                trimmed.isEmpty() -> Unit
                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                    val indent = line.length - line.trimStart().length
                    val depth = if (indent >= 2) 1 else 0
                    lines.add(Line(clean(trimmed.substring(2).trim()), depth))
                }
                lines.isNotEmpty() -> {
                    // A wrapped continuation line belongs to the bullet above it.
                    val last = lines.removeAt(lines.lastIndex)
                    lines.add(last.copy(text = last.text + " " + clean(trimmed)))
                }
                heading != null -> lines.add(Line(clean(trimmed), 0))
                else -> Unit
            }
        }
        flushVersion()
        return versions
    }

    /** Turns the bundled CHANGELOG.md into plain text (kept for simple text-only callers). */
    fun format(markdown: String): String {
        val out = StringBuilder()
        var inHistory = false
        for (raw in markdown.lineSequence()) {
            val line = raw.trimEnd()
            when {
                line.startsWith("## [") -> {
                    inHistory = true
                    if (out.isNotEmpty()) out.append('\n')
                    out.append(line.removePrefix("## ").trim()).append('\n')
                }
                !inHistory -> Unit // title and format notes before the first version
                line.startsWith("### ") -> out.append(line.removePrefix("### ").trim()).append('\n')
                line.isBlank() -> Unit
                else -> out.append(clean(line.trim())).append('\n')
            }
        }
        return out.toString().trim()
    }

    /** Strips inline markdown: bold, code ticks and [text](url) links. */
    private fun clean(line: String): String =
        line.replace("**", "")
            .replace("`", "")
            .replace(Regex("\\[([^]]+)]\\([^)]*\\)"), "$1")
}
