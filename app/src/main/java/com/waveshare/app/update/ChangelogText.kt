package com.waveshare.app.update

/**
 * Turns the bundled CHANGELOG.md (Keep a Changelog format) into plain text for the
 * settings dialog: version headings stand out, markdown decoration is removed, and
 * the file's preamble is dropped. Pure JVM so it is unit-tested.
 */
internal object ChangelogText {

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
