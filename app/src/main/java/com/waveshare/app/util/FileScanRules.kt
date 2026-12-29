package com.waveshare.app.util

/**
 * Pure rules for the raw-filesystem scans used when "all files access" is
 * granted (Download / Documents / recent). Kept free of Android imports so
 * they are unit-testable on the JVM.
 */
object FileScanRules {
    /** Recursion limit below the scan roots. */
    const val MAX_DEPTH = 4

    /** Hard cap on files collected by one scan. */
    const val MAX_FILES = 1500

    /** True when a directory encountered at [depth] (0 = direct child of a scan root) must be skipped. */
    fun shouldSkipDirectory(name: String, depth: Int, showHidden: Boolean): Boolean {
        if (!showHidden && FileNames.isHiddenName(name)) return true
        if (depth == 0 && name.equals("Android", ignoreCase = true)) return true
        return false
    }

    /** True when a file name belongs to the "문서" category (PDF, HWP, DOCX, XLSX, PPTX, TXT…). */
    fun isDocumentName(name: String): Boolean = FileNames.categoryOf(name, null) == "document"

    /** Keeps only document-category names, preserving order. */
    fun filterDocumentNames(names: List<String>): List<String> = names.filter { isDocumentName(it) }

    /** Hidden dot-files are shown only when the user toggled them on. */
    fun shouldIncludeFile(name: String, showHidden: Boolean): Boolean =
        showHidden || !FileNames.isHiddenName(name)
}

/** One slice of the segmented storage breakdown bar. */
data class StorageSegment(val key: String, val count: Int, val fraction: Float)

/**
 * Turns category counts into normalised bar segments. Zero / missing
 * categories are dropped; an empty list means "nothing known yet", which
 * lets the bar fall back to the plain used/total fill.
 */
object StorageBreakdown {
    val KEYS = listOf("image", "video", "audio", "document", "other")

    fun segments(
        image: Int?,
        video: Int?,
        audio: Int?,
        document: Int?,
        other: Int?
    ): List<StorageSegment> {
        val raw = listOf(
            "image" to image,
            "video" to video,
            "audio" to audio,
            "document" to document,
            "other" to other
        ).mapNotNull { (key, value) ->
            value?.takeIf { it > 0 }?.let { key to it }
        }
        val total = raw.sumOf { it.second }
        if (total <= 0) return emptyList()
        return raw.map { (key, value) ->
            StorageSegment(key, value, value.toFloat() / total.toFloat())
        }
    }
}
