package com.waveshare.app.util

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate

/**
 * Single source of truth for WaveShare's user preferences: the name other devices see,
 * the Light / Dark / System theme, and whether nearby sharing (background receiving) is on.
 *
 * Values live in the same `"waveshare"` SharedPreferences file the app has always used, and
 * the legacy `device_alias` key keeps its old name (plus a `device_name` fallback read) so an
 * earlier install's saved device name keeps working without a migration.
 */
object AppPreferences {

    /** SharedPreferences file shared with TransferForegroundService / MainActivity. */
    const val PREFS_NAME = "waveshare"

    /** Legacy key that already stored the device's alias; kept for backward compatibility. */
    const val KEY_DEVICE_ALIAS = "device_alias"

    /** Older name for the same setting, still read when [KEY_DEVICE_ALIAS] is absent. */
    const val KEY_DEVICE_NAME_LEGACY = "device_name"

    const val KEY_THEME_MODE = "theme_mode"
    const val KEY_SHARE_ENABLED = "share_enabled"

    /** Whether hidden dot-files and dot-folders are listed. Single source of truth for files. */
    const val KEY_SHOW_HIDDEN = "show_hidden_files"

    /** Default for [KEY_SHOW_HIDDEN]: hidden files stay out of every listing until switched on. */
    const val DEFAULT_SHOW_HIDDEN = false

    /** FilesActivity used to keep the same toggle in its own preferences file under this key. */
    private const val LEGACY_FILES_PREFS_NAME = "waveshare_files"
    private const val LEGACY_KEY_SHOW_HIDDEN = "files_show_hidden"

    const val THEME_SYSTEM = "system"
    const val THEME_LIGHT = "light"
    const val THEME_DARK = "dark"

    /** Longest display name other devices can be shown (characters, not bytes). */
    const val MAX_DISPLAY_NAME_LENGTH = 40

    /** Last-resort name when neither a custom name nor a device model is available. */
    const val FALLBACK_MODEL_NAME = "Android"

    private val THEME_MODES = setOf(THEME_SYSTEM, THEME_LIGHT, THEME_DARK)

    // ---- Theme ----

    /** The saved theme mode, or [THEME_SYSTEM] when nothing (valid) is stored. */
    fun themeMode(context: Context): String =
        normalizeThemeMode(prefs(context).getString(KEY_THEME_MODE, null))

    /** Accepts `system` / `light` / `dark` (any case, trimmed); anything else is [THEME_SYSTEM]. */
    fun normalizeThemeMode(raw: String?): String =
        raw?.trim()?.lowercase()?.takeIf { it in THEME_MODES } ?: THEME_SYSTEM

    /**
     * Maps a theme mode to its [AppCompatDelegate] night-mode constant.
     * An unknown or blank value follows the system, so a bad preference never sticks.
     */
    fun nightModeFor(mode: String?): Int = when (normalizeThemeMode(mode)) {
        THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
        THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
        else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    }

    /** Persists [mode] (normalized) and applies it immediately to every activity. */
    fun setThemeMode(context: Context, mode: String) {
        val normalized = normalizeThemeMode(mode)
        prefs(context).edit().putString(KEY_THEME_MODE, normalized).apply()
        applyTheme(normalized)
    }

    /** Applies [mode] through [AppCompatDelegate] without touching the saved value. */
    fun applyTheme(mode: String?) {
        AppCompatDelegate.setDefaultNightMode(nightModeFor(mode))
    }

    // ---- Display name ----

    /** The user's own name when they set one; null when unset or cleared. */
    fun customDisplayName(context: Context): String? {
        val p = prefs(context)
        val raw = p.getString(KEY_DEVICE_ALIAS, null) ?: p.getString(KEY_DEVICE_NAME_LEGACY, null)
        return sanitizeDisplayName(raw)
    }

    /** True when the user saved their own name instead of relying on the device model. */
    fun hasCustomDisplayName(context: Context): Boolean = customDisplayName(context) != null

    /** The device model used when no custom name is set (Build.MODEL, never blank). */
    fun deviceModelName(): String {
        val model = runCatching { Build.MODEL }.getOrNull()?.trim().orEmpty()
        return model.ifEmpty { FALLBACK_MODEL_NAME }
    }

    /** What other devices see right now: the custom name if set, otherwise the device model. */
    fun effectiveDisplayName(context: Context): String =
        effectiveDisplayName(customDisplayName(context), deviceModelName())

    /**
     * Pure formatter for what other devices see.
     *
     * [customName] is sanitized (see [sanitizeDisplayName]) and returned when anything visible is
     * left; a null / blank / invisible-only name falls back to [modelName] and then to
     * [FALLBACK_MODEL_NAME].
     */
    fun effectiveDisplayName(customName: String?, modelName: String): String {
        sanitizeDisplayName(customName)?.let { return it }
        return sanitizeDisplayName(modelName) ?: FALLBACK_MODEL_NAME
    }

    /**
     * Saves [raw] as the custom display name after sanitizing it. A blank value clears the
     * setting so the device model is shown again. Returns the saved name, or null when cleared.
     */
    fun setCustomDisplayName(context: Context, raw: String?): String? {
        val sanitized = sanitizeDisplayName(raw)
        val editor = prefs(context).edit()
        if (sanitized == null) {
            editor.remove(KEY_DEVICE_ALIAS).remove(KEY_DEVICE_NAME_LEGACY)
        } else {
            editor.putString(KEY_DEVICE_ALIAS, sanitized).remove(KEY_DEVICE_NAME_LEGACY)
        }
        editor.apply()
        return sanitized
    }

    /**
     * Cleans a name that other people will see:
     *  - whitespace (including ideographic / no-break spaces) becomes a single space and is trimmed;
     *  - control characters and invisible formatting marks (bidi overrides, zero-width joiners,
     *    the BOM, etc.) are stripped so a name cannot spoof or hide text on a peer's screen;
     *  - the result is capped at [MAX_DISPLAY_NAME_LENGTH] code points (never splitting an emoji),
     *    with trailing spaces removed after the cut.
     *
     * Returns null when nothing visible is left.
     */
    fun sanitizeDisplayName(raw: String?): String? {
        if (raw == null) return null
        val out = StringBuilder(raw.length)
        // Code-point walk by hand: String.codePoints() is API 24+, and Galaxy Tab A6 7.0
        // (Android 5.1, API 22) would crash with NoSuchMethodError on every name save.
        var index = 0
        while (index < raw.length) {
            val cp = Character.codePointAt(raw, index)
            index += Character.charCount(cp)
            when {
                Character.isWhitespace(cp) || Character.isSpaceChar(cp) -> out.append(' ')
                isDisplayable(cp) -> out.appendCodePoint(cp)
                else -> Unit // strip control characters, bidi overrides, zero-width marks
            }
        }
        val collapsed = out.toString().replace(MULTI_SPACE, " ").trim()
        if (collapsed.isEmpty()) return null
        val capped = capCodePoints(collapsed, MAX_DISPLAY_NAME_LENGTH).trimEnd()
        return capped.ifEmpty { null }
    }

    // ---- Nearby sharing / background receiving ----

    /** Whether nearby sharing (which keeps the receiver service running) is switched on. */
    fun isSharingEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SHARE_ENABLED, false)

    fun setSharingEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SHARE_ENABLED, enabled).apply()
    }

    // ---- Hidden files ----

    /** Whether files and folders whose name starts with "." are shown (default: off). */
    fun isShowHiddenFiles(context: Context): Boolean {
        val p = prefs(context)
        if (p.contains(KEY_SHOW_HIDDEN)) {
            return showHiddenFromStored(p.getBoolean(KEY_SHOW_HIDDEN, DEFAULT_SHOW_HIDDEN))
        }
        // Carry over the toggle an earlier install saved in FilesActivity's own preferences file,
        // once, so the setting has a single home from now on.
        val legacy = runCatching {
            context.applicationContext.getSharedPreferences(LEGACY_FILES_PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull()
        val carried = legacy?.takeIf { it.contains(LEGACY_KEY_SHOW_HIDDEN) }
            ?.getBoolean(LEGACY_KEY_SHOW_HIDDEN, DEFAULT_SHOW_HIDDEN)
        if (carried != null) {
            p.edit().putBoolean(KEY_SHOW_HIDDEN, carried).apply()
        }
        return showHiddenFromStored(carried)
    }

    /** Pure resolver for the stored toggle: unset (null) falls back to [DEFAULT_SHOW_HIDDEN]. */
    fun showHiddenFromStored(stored: Boolean?): Boolean = stored ?: DEFAULT_SHOW_HIDDEN

    fun setShowHiddenFiles(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean(KEY_SHOW_HIDDEN, show).apply()
    }

    private fun capCodePoints(text: String, max: Int): String {
        if (text.codePointCount(0, text.length) <= max) return text
        val end = text.offsetByCodePoints(0, max)
        return text.substring(0, end)
    }

    private fun isDisplayable(cp: Int): Boolean = when (Character.getType(cp).toByte()) {
        Character.CONTROL,
        Character.FORMAT,
        Character.LINE_SEPARATOR,
        Character.PARAGRAPH_SEPARATOR,
        Character.SURROGATE,
        Character.PRIVATE_USE,
        Character.UNASSIGNED -> false
        else -> true
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val MULTI_SPACE = Regex(" +")
}
