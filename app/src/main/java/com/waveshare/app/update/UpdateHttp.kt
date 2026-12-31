package com.waveshare.app.update

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * HTTPS-only GET helper shared by the update check and the APK download.
 *
 * GitHub's answer and its release files are untrusted input, so every URL is checked against a
 * strict allowlist: https only, a GitHub host (API, site or release file servers), no userinfo
 * (`user@host`), no non-default port, no fragment or control characters. Redirects are followed
 * by hand so the same rules hold after GitHub's redirect to its file servers.
 */
internal object UpdateHttp {

    /** Hosts the updater may talk to: GitHub's API, its site and its release file servers. */
    val ALLOWED_HOSTS: Set<String> = setOf(
        "api.github.com",
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
    )

    private const val MAX_URL = 2048
    private const val MAX_REDIRECTS = 5
    private const val READ_CHUNK = 16 * 1024

    /**
     * Whether [raw] is an https URL on an allowed GitHub host and nothing else: no explicit
     * userinfo (user:pass@host), no non-default port, no whitespace, backslash, fragment or
     * control characters, and a host that matches an allowlisted name exactly.
     */
    fun isAllowedUrl(raw: String): Boolean {
        if (raw.isEmpty() || raw.length > MAX_URL) return false
        if (!raw.startsWith("https://", ignoreCase = true)) return false
        for (ch in raw) {
            if (ch.isWhitespace() || ch.code < 0x20 || ch.code == 0x7F) return false
            if (ch == '\\' || ch == '@' || ch == '#') return false
        }
        val afterScheme = raw.substring("https://".length)
        val authority = afterScheme.substringBefore('/').substringBefore('?')
        if (authority.isEmpty()) return false
        // No port: an explicit port (even :443) is not what GitHub's links look like.
        if (authority.contains(':')) return false
        val host = authority.lowercase()
        if (host !in ALLOWED_HOSTS) return false
        // Parse again with java.net.URL as a second guard against odd authority forms.
        val url = try {
            URL(raw)
        } catch (e: Exception) {
            return false
        }
        if (!url.protocol.equals("https", ignoreCase = true)) return false
        if (url.userInfo != null) return false
        if (url.port != -1 && url.port != 443) return false
        if (url.ref != null) return false
        return url.host.lowercase() in ALLOWED_HOSTS
    }

    /**
     * Where a redirect to [location] from [current] leads, or null when that leaves the policy:
     * the location is resolved against the current address (relative or absolute) and the result
     * must pass [allowed] (by default this file's GitHub HTTPS allowlist).
     */
    fun resolveRedirect(
        current: String,
        location: String,
        allowed: (String) -> Boolean = { isAllowedUrl(it) },
    ): String? {
        val next = try {
            URL(URL(current), location).toString()
        } catch (e: Exception) {
            return null
        }
        return next.takeIf { allowed(it) }
    }

    /**
     * The response's declared length as a long, or -1 when the server did not say.
     * HttpURLConnection.getContentLengthLong() is API 24+ (a NoSuchMethodError on the Galaxy
     * Tab A6 7.0, Android 5.1 / API 22), so the header is read directly and the int getter is
     * kept only as a fallback.
     */
    fun declaredLength(conn: HttpURLConnection): Long {
        val header = conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull()
        if (header != null) return header
        return conn.contentLength.toLong()
    }

    /**
     * Fetches [rawUrl] and returns its body, or null when anything is off: not an allowed URL,
     * a redirect off the allowlist, more than [maxRedirects] hops, a non-200 answer, more than
     * [maxBytes] bytes, a network error or a timeout. Never throws.
     */
    fun get(rawUrl: String, maxBytes: Int, timeoutMs: Int): ByteArray? {
        if (!isAllowedUrl(rawUrl)) return null
        var current = rawUrl
        var redirects = 0
        while (true) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "WaveShare-Android-Updater")
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location") ?: return null
                    if (++redirects > MAX_REDIRECTS) return null
                    current = resolveRedirect(current, location) ?: return null
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) return null
                val declared = declaredLength(conn)
                if (declared > maxBytes) return null
                val out = ByteArrayOutputStream()
                conn.inputStream.use { input ->
                    val buf = ByteArray(READ_CHUNK)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (out.size() + n > maxBytes) return null
                        out.write(buf, 0, n)
                    }
                }
                return out.toByteArray()
            } catch (e: Exception) {
                return null
            } finally {
                conn?.disconnect()
            }
        }
    }
}
