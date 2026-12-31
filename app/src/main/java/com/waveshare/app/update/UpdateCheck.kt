package com.waveshare.app.update

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Whether a newer WaveShare is out, mirroring hush-browser's in-app update:
 *
 * WaveShare is installed from its GitHub release page, not a store, so it would never hear of a
 * new version on its own. On launch it silently asks GitHub's API for the latest release, at
 * most once per [CHECK_INTERVAL_MS] (12 hours); a network error is ignored. From Settings the
 * user can ask right away: that check always runs and reports "up to date" or the failure.
 *
 * A newer version is told of once, with a bottom sheet (UpdateSheet) that shows what it brings
 * and downloads the signed APK (UpdateDownload) for the user to install. A version the user
 * chose to skip is not announced again.
 *
 * GitHub's answer is untrusted input: capped in size, parsed strictly, its page accepted only
 * on this repository's release path, its files only at this repository's download address over
 * https on GitHub's hosts, and its notes taken as plain text, capped. State (last check time,
 * newest version seen, skipped version) lives in [PREFS_NAME].
 */
object UpdateCheck {

    const val PREFS_NAME = "waveshare_update"
    const val REPO = "happybrown/waveshare"

    private const val KEY_CHECKED_AT = "update_checked_at"
    private const val KEY_ANSWERED_AT = "update_answered_at"
    private const val KEY_LATEST = "update_latest"
    private const val KEY_TOLD = "update_told"
    private const val KEY_SKIPPED = "update_skipped"

    private const val API_LATEST = "https://api.github.com/repos/$REPO/releases/latest"
    private const val PAGES = "https://github.com/$REPO/releases/"
    private const val DOWNLOADS = "https://github.com/$REPO/releases/download/"

    /** A release with notes and assets comes to a few tens of kilobytes; past this is not it. */
    private const val MAX_BYTES = 256 * 1024
    private const val TIMEOUT_MS = 10_000

    /** How often the silent launch check may ask GitHub. A check asked for in Settings runs now. */
    const val CHECK_INTERVAL_MS = 12 * 60 * 60 * 1000L

    /** An APK past this is no WaveShare release (about 2.5 MB today). */
    const val MAX_APK_BYTES = 64L * 1024 * 1024

    /** A release's APK, as the release workflow attaches it. */
    class Apk(
        val name: String,
        val url: String,
        val size: Long,
        val sha256: String? = null,
        val sha256Url: String? = null,
    )

    /** A release newer than the running one: its page, date, notes lines and APK. */
    class Release(
        val version: String,
        val page: String,
        val publishedAt: String? = null,
        val apk: Apk? = null,
        val notes: List<String> = emptyList(),
    )

    /** What a check the user asked for found ([checkNow]): each result is shown to them. */
    sealed class Result {
        class Newer(val release: Release) : Result()
        object Latest : Result()
        /** No answer, or one that is not a release: offline, GitHub down, a broken reply. */
        object Failed : Result()
    }

    /** What Settings shows of the last answer, kept on the device. */
    class State(val answeredAt: Long, val latest: String?, val skipped: String?)

    fun state(prefs: SharedPreferences): State = State(
        prefs.getLong(KEY_ANSWERED_AT, 0L),
        prefs.getString(KEY_LATEST, null),
        prefs.getString(KEY_SKIPPED, null),
    )

    /**
     * The version this build reports, from PackageManager (CI passes the release tag's version
     * into the build), with a safe fallback when the package manager has no answer.
     */
    @Suppress("DEPRECATION")
    fun installedVersion(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
            ?.substringBefore('-')?.trim()?.takeIf { it.isNotEmpty() } ?: "0.0.0"
    } catch (e: Exception) {
        "0.0.0"
    }

    /**
     * Asks GitHub now, as the user asked in Settings, and hands [onResult] (on the main thread)
     * what it found, whether or not that version was told of or skipped before: they asked. Once
     * GitHub answers, the silent check's 12-hour wait starts over from then; a failed request
     * leaves it alone so the next launch tries again.
     */
    fun checkNow(
        prefs: SharedPreferences,
        scope: CoroutineScope,
        current: String,
        korean: Boolean,
        onResult: (Result) -> Unit,
    ) {
        scope.launch {
            val answer = withContext(Dispatchers.IO) {
                UpdateHttp.get(API_LATEST, MAX_BYTES, TIMEOUT_MS)
            }?.let { String(it, Charsets.UTF_8) }
            if (answer == null || !isRelease(answer)) {
                onResult(Result.Failed)
                return@launch
            }
            val release = parse(answer, current, korean)
            // Only an answer GitHub actually gave counts: the silent launch check's wait
            // starts over from here (see checkIfDue).
            answered(prefs, answer)
            onResult(release?.let { Result.Newer(it) } ?: Result.Latest)
        }
    }

    /**
     * When the wait has passed, asks off the main thread and hands [onNewer] (on the main
     * thread) a release newer than [current] that has not been told of yet nor skipped. Its
     * caller tells of it and then calls [told]. Any network failure is silently ignored.
     */
    fun checkIfDue(
        prefs: SharedPreferences,
        scope: CoroutineScope,
        current: String,
        korean: Boolean,
        onNewer: (Release) -> Unit,
    ) {
        val now = System.currentTimeMillis()
        val last = prefs.getLong(KEY_CHECKED_AT, 0L)
        // A clock set back counts as due rather than leaving the check stuck for the difference.
        if (now - last in 0 until CHECK_INTERVAL_MS) return
        // KEY_CHECKED_AT is written only once GitHub answers (see answered()): recording it
        // before the request meant one offline launch silenced the check for 12 hours.
        scope.launch {
            val answer = withContext(Dispatchers.IO) {
                UpdateHttp.get(API_LATEST, MAX_BYTES, TIMEOUT_MS)
            }?.let { String(it, Charsets.UTF_8) }?.takeIf { isRelease(it) } ?: return@launch
            answered(prefs, answer)
            val release = parse(answer, current, korean) ?: return@launch
            val told = prefs.getString(KEY_TOLD, null)
            if (told != null && compare(release.version, told) <= 0) return@launch
            if (release.version == prefs.getString(KEY_SKIPPED, null)) return@launch
            onNewer(release)
        }
    }

    /**
     * Notes an answer for Settings' state line: when it came, and the newest version it named.
     * The silent check's 12-hour wait ([KEY_CHECKED_AT]) starts over only here, after a real
     * answer from GitHub, so a launch without a network is retried on the next one.
     */
    private fun answered(prefs: SharedPreferences, answer: String) {
        val newest = parse(answer, "0", korean = false)?.version
        val now = System.currentTimeMillis()
        prefs.edit()
            .putLong(KEY_CHECKED_AT, now)
            .putLong(KEY_ANSWERED_AT, now)
            .putString(KEY_LATEST, newest)
            .apply()
    }

    /** [release] was told of; a later silent check stays quiet about it. */
    fun told(prefs: SharedPreferences, release: Release) {
        prefs.edit().putString(KEY_TOLD, release.version).apply()
    }

    /** The user skipped [release]: no notice tells of it, though Settings can still check for it. */
    fun skip(prefs: SharedPreferences, release: Release) {
        prefs.edit().putString(KEY_SKIPPED, release.version).putString(KEY_TOLD, release.version).apply()
    }

    /** Whether [json] is a release at all, newer or not. */
    fun isRelease(json: String): Boolean = parse(json, "0") != null

    /**
     * The release in GitHub's answer [json] for the latest release, if it is one to tell of:
     * published (not a draft), a final version (not a prerelease), tagged vX.Y.Z, newer than
     * [current], with its page on this repository's release path over https. Anything else --
     * broken JSON, a field of the wrong kind, a tag that is not a version -- is no release.
     */
    fun parse(json: String, current: String, korean: Boolean = false): Release? {
        val o = try {
            JSONObject(json)
        } catch (e: JSONException) {
            return null
        }
        if (o.optBoolean("draft", false) || o.optBoolean("prerelease", false)) return null
        val tag = o.opt("tag_name") as? String ?: return null
        val version = tag.removePrefix("v").takeIf { VERSION.matches(it) } ?: return null
        val page = (o.opt("html_url") as? String)
            ?.takeIf { it.startsWith(PAGES) && it.length <= MAX_PAGE && UpdateHttp.isAllowedUrl(it) }
            ?: return null
        if (compare(version, current) <= 0) return null
        val body = o.opt("body") as? String ?: ""
        val notes = parseNotes(body, korean)
        val apk = pickApk(o.opt("assets") as? JSONArray, version, body)
        return Release(
            version = version,
            page = page,
            publishedAt = o.opt("published_at") as? String,
            apk = apk,
            notes = notes,
        )
    }

    /**
     * Picks the release's installable APK from its assets: the signed `WaveShare-<version>-release.apk`
     * first, then any `WaveShare-*.apk`, then any other `.apk` -- always excluding `unsigned` and
     * `debug` builds -- at exactly the repository's download address for this version, of a
     * plausible size. Also reads its SHA-256 from the asset's `digest` field (`sha256:<hex>`),
     * a sibling `.sha256` asset, or the release notes body, where the release publishes one.
     */
    fun pickApk(assets: JSONArray?, version: String, body: String = ""): Apk? {
        if (assets == null) return null
        val base = "${DOWNLOADS}v$version/"
        val expected = "WaveShare-$version-release.apk"
        var bestRank = Int.MAX_VALUE
        var best: JSONObject? = null
        var shaUrl: String? = null
        for (i in 0 until minOf(assets.length(), MAX_ASSETS)) {
            val a = assets.opt(i) as? JSONObject ?: continue
            val name = a.opt("name") as? String ?: continue
            val url = a.opt("browser_download_url") as? String ?: continue
            // The name becomes a file name in the cache: whitelist it so a crafted asset
            // name ("../../x.apk", "a/b.apk") can never escape the update folder, even
            // though the URL check below already pins it under this release's path.
            if (!isSafeAssetName(name)) continue
            if (url != base + name || !UpdateHttp.isAllowedUrl(url)) continue
            if (name.endsWith(".sha256", ignoreCase = true)) {
                if (shaUrl == null) shaUrl = url
                continue
            }
            val lower = name.lowercase()
            if (!lower.endsWith(".apk")) continue
            if (lower.contains("unsigned") || lower.contains("debug")) continue
            val size = (a.opt("size") as? Number)?.toLong() ?: 0L
            if (size !in 1..MAX_APK_BYTES) continue
            val rank = when {
                name == expected -> 0
                name.startsWith("WaveShare-") -> 1
                else -> 2
            }
            if (rank < bestRank) {
                bestRank = rank
                best = a
            }
        }
        val chosen = best ?: return null
        val name = chosen.opt("name") as String
        val url = chosen.opt("browser_download_url") as String
        val size = (chosen.opt("size") as Number).toLong()
        val digest = (chosen.opt("digest") as? String)?.let { parseDigest(it) }
            ?: sha256FromBody(body)
        // A .sha256 asset beside this APK, fetched when downloading.
        val shaAsset = if (digest == null) assetsUrl(assets, base + "$name.sha256") ?: shaUrl else null
        return Apk(name, url, size, digest, shaAsset)
    }

    /**
     * Whether a release asset [name] is safe to use as a plain file name: letters, digits,
     * dot, dash and underscore only, starting alphanumeric, no "..", capped in length.
     * Covers `WaveShare-<version>-release.apk` and its `.apk.sha256` sibling; anything with
     * a path separator, backslash, space or control character is rejected.
     */
    fun isSafeAssetName(name: String): Boolean =
        name.length in 1..MAX_ASSET_NAME && !name.contains("..") && ASSET_NAME.matches(name)

    private fun assetsUrl(assets: JSONArray, wantedUrl: String): String? {
        for (i in 0 until minOf(assets.length(), MAX_ASSETS)) {
            val a = assets.opt(i) as? JSONObject ?: continue
            val url = a.opt("browser_download_url") as? String ?: continue
            if (url == wantedUrl && UpdateHttp.isAllowedUrl(url)) return url
        }
        return null
    }

    /**
     * The SHA-256 in a GitHub release asset `digest` field ("sha256:<hex>"), in lowercase hex,
     * or null when it names another algorithm or is not 64 hex digits.
     */
    fun parseDigest(raw: String): String? {
        val v = raw.trim()
        if (!v.startsWith("sha256:", ignoreCase = true)) return null
        val hex = v.substringAfter(':').trim().lowercase()
        return hex.takeIf { HEX64.matches(it) }
    }

    /** A SHA-256 published in the release notes body ("SHA-256: <64 hex>"), if any. */
    fun sha256FromBody(body: String): String? =
        SHA_IN_BODY.find(body.take(MAX_BODY))?.groupValues?.get(1)?.lowercase()

    /**
     * The SHA-256 in a `.sha256` file ([text], "<hex>  WaveShare-<version>-release.apk"), in
     * lowercase hex, or null when it is not one: the first word 64 hex digits, and the file it
     * names, if any, must be [apkName].
     */
    fun sha256Of(text: String, apkName: String): String? {
        val words = text.trim().split(Regex("""\s+"""))
        val hex = words.firstOrNull()?.takeIf { HEX64.matches(it) } ?: return null
        val named = words.getOrNull(1)?.removePrefix("*")
        if (named != null && named.isNotEmpty() && named != apkName) return null
        return hex.lowercase()
    }

    /**
     * The lines of a release's notes ([body]: bullets under "## English" / "## 한국어", or
     * GitHub's own "## What's Changed" list) in Korean where [korean] and the notes have it,
     * else in English, or whichever list there is. Plain text: emphasis marks, code marks and
     * links' addresses taken out, characters that are not plain text dropped, each line and
     * their number capped.
     */
    fun parseNotes(body: String, korean: Boolean): List<String> {
        val lines = body.take(MAX_BODY).lines()
        val sections = LinkedHashMap<String, MutableList<String>>()
        var section = ""
        for (line in lines) {
            val heading = HEADING.find(line.trim())
            if (heading != null) {
                section = (heading.groups[1] ?: heading.groups[2])!!.value.trim().lowercase()
                continue
            }
            sections.getOrPut(section) { mutableListOf() }.add(line)
        }
        val chosen = (if (korean) sections["한국어"] else null)
            ?: sections["english"]
            ?: sections.values.firstOrNull { s -> s.any { bullet(it) != null } }
            ?: sections.values.firstOrNull { s -> s.any { it.isNotBlank() } }
            ?: return emptyList()
        val out = mutableListOf<String>()
        for (line in chosen) {
            val item = bullet(line)
            when {
                item != null -> out.add(item)
                // A wrapped line goes on the bullet before it.
                line.isNotBlank() && line.startsWith(" ") && out.isNotEmpty() ->
                    out[out.size - 1] = out.last() + " " + line.trim()
            }
        }
        val bullets = out.map(::plain).filter { it.isNotEmpty() }
        if (bullets.isNotEmpty()) return bullets.take(MAX_LINES)
        // No bullets at all (hand-written notes): take the plain lines of the section.
        return chosen.map { plain(it) }.filter { it.isNotEmpty() }.take(MAX_LINES)
    }

    private fun bullet(line: String): String? {
        val t = line.trimStart()
        return if (t.startsWith("- ") || t.startsWith("* ")) t.substring(2) else null
    }

    /**
     * [raw] as plain text: link words kept, markdown marks out, GitHub's "by @user in <url>"
     * attribution dropped, only printable characters, capped.
     */
    private fun plain(raw: String): String {
        val text = raw
            .replace(Regex("""\[([^\]]*)]\([^)]*\)"""), "$1")
            .replace(Regex("""\s+by @[A-Za-z0-9_.-]+ in https?://\S+"""), "")
            .replace("**", "").replace("__", "").replace("`", "")
        val out = StringBuilder(text.length)
        // Code-point walk by hand: String.codePoints() is API 24+, and the Galaxy Tab A6 7.0
        // (Android 5.1, API 22) would crash with NoSuchMethodError while parsing notes.
        var index = 0
        while (index < text.length) {
            val cp = Character.codePointAt(text, index)
            index += Character.charCount(cp)
            out.appendCodePoint(if (printable(cp)) cp else ' '.code)
        }
        val clean = out.toString().replace(Regex("""\s+"""), " ").trim()
        return if (clean.length <= MAX_LINE) clean else clean.take(MAX_LINE - 1).trimEnd() + "…"
    }

    private fun printable(cp: Int): Boolean = when (Character.getType(cp).toByte()) {
        Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
        Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED -> false
        else -> true
    }

    /**
     * Orders dotted versions by number, part by part ("0.12.10" after "0.12.9"), a missing part
     * as 0. A leading "v" and what follows a dash or plus (build suffix) are left out, so
     * "v0.12.2-release" is 0.12.2; a part that is not a number counts as 0, so a malformed
     * version never ranks above a real one.
     */
    fun compare(a: String, b: String): Int {
        val x = parts(a)
        val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val c = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
            if (c != 0) return c
        }
        return 0
    }

    private fun parts(v: String): List<Int> =
        v.trim().removePrefix("v").substringBefore('-').substringBefore('+').split('.')
            .map { p -> p.toIntOrNull()?.takeIf { it >= 0 } ?: 0 }

    private val VERSION = Regex("""\d{1,4}(\.\d{1,4}){0,3}""")
    private val ASSET_NAME = Regex("""[A-Za-z0-9][A-Za-z0-9._-]*""")
    private const val MAX_ASSET_NAME = 128
    private val HEX64 = Regex("""[0-9a-fA-F]{64}""")
    private val SHA_IN_BODY = Regex("""(?i)sha-?256[^0-9a-fA-F]{0,48}([0-9a-fA-F]{64})""")
    /** A heading in a release's notes: "## English" as written, "**English**" as published. */
    private val HEADING = Regex("""^(?:#{1,3}\s+(.+)|[*]{2}([^*]+)[*]{2})$""")
    private const val MAX_PAGE = 200
    private const val MAX_ASSETS = 20
    private const val MAX_BODY = 16 * 1024
    private const val MAX_LINES = 20
    private const val MAX_LINE = 400
}
