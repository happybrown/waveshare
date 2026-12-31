package com.waveshare.app.util

import android.annotation.SuppressLint
import java.io.InputStream
import java.nio.charset.Charset
import java.text.Normalizer
import java.util.zip.ZipInputStream

/**
 * Pure ZIP filename charset detection & normalization helper.
 *
 * Windows-created Korean ZIP files typically store entry names in CP949/EUC-KR
 * without setting the UTF-8 flag (bit 11). Java/Android's default
 * [ZipInputStream] assumes UTF-8 and either throws [IllegalArgumentException]
 * ("MALFORMED") or emits U+FFFD replacement characters.
 */
object ZipEncoding {

    val FALLBACK_CHARSETS: List<String> = listOf("UTF-8", "CP949", "EUC-KR")

    /**
     * Normalizes macOS NFD decomposed Hangul filenames into NFC composed form.
     */
    fun normalizeEntryName(name: String): String =
        if (name.isEmpty()) name else Normalizer.normalize(name, Normalizer.Form.NFC)

    /** Returns true if a decoded entry name looks corrupted by a wrong charset. */
    fun looksGarbled(name: String): Boolean = name.indexOf('\uFFFD') >= 0

    /**
     * Opens a [ZipInputStream] with the given [charsetName] when the runtime
     * supports it (API 24+ on Android; always true on desktop JVM).
     *
     * Lint sees the API 24+ constructor without proving the guard: [sdkInt] is a parameter so
     * the check can be tested, and every caller passes Build.VERSION.SDK_INT.
     */
    @SuppressLint("NewApi")
    fun openZipStream(input: InputStream, charsetName: String, sdkInt: Int = Int.MAX_VALUE): ZipInputStream {
        val buffered = input.buffered()
        return if (sdkInt >= 24 && Charset.isSupported(charsetName)) {
            ZipInputStream(buffered, Charset.forName(charsetName))
        } else {
            ZipInputStream(buffered)
        }
    }

    /**
     * Detects the best charset for a ZIP archive by probing entry names using
     * [openInput]. Returns `"UTF-8"` if valid and clean, otherwise tries
     * `"CP949"` and `"EUC-KR"`.
     */
    fun detectCharset(
        openInput: () -> InputStream?,
        sdkInt: Int = Int.MAX_VALUE,
        maxProbeEntries: Int = 200
    ): String {
        if (sdkInt < 24) return "UTF-8"
        for (charsetName in FALLBACK_CHARSETS) {
            if (!Charset.isSupported(charsetName)) continue
            val input = openInput() ?: return "UTF-8"
            val clean = runCatching {
                openZipStream(input, charsetName, sdkInt).use { zip ->
                    var seen = 0
                    var hasGarbled = false
                    while (seen < maxProbeEntries) {
                        val entry = zip.nextEntry ?: break
                        seen++
                        if (looksGarbled(entry.name)) {
                            hasGarbled = true
                            break
                        }
                        zip.closeEntry()
                    }
                    !hasGarbled
                }
            }.getOrDefault(false)
            if (clean) return charsetName
        }
        return "UTF-8"
    }
}
