package com.waveshare.app.pairing

import com.waveshare.app.util.AppPreferences
import com.waveshare.app.util.NetworkUtils
import java.io.ByteArrayOutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Where a scanned QR code (or a typed address) tells WaveShare to connect.
 *
 * Only an endpoint: [deviceName] is a display label carried by the code and never stands in
 * for the handshake. The transfer still runs the full ECDH P-256 + HKDF + AES-256-GCM session
 * and the 6-digit SAS accept/reject flow.
 */
data class PairingTarget(
    val host: String,
    val port: Int,
    val deviceName: String? = null
)

/** Why a scanned / typed input was rejected (mapped to a friendly message in the UI). */
enum class QrReject {
    EMPTY,
    TOO_LONG,
    CONTROL_CHARS,
    BAD_SCHEME,
    MALFORMED,
    UNSUPPORTED_VERSION,
    MISSING_IP,
    INVALID_HOST,
    INVALID_PORT,
    INVALID_ENCODING,
    INVALID_NAME,
    INVALID_TOKEN
}

sealed class QrPairResult {
    data class Valid(val target: PairingTarget) : QrPairResult()
    data class Invalid(val reason: QrReject) : QrPairResult()
}

/**
 * Parser/encoder for WaveShare's pairing QR payload, kept free of Android types so it runs
 * in plain JVM unit tests:
 *
 *     waveshare://pair?v=1&ip=<ip>&port=<port>&name=<urlencoded>&t=<optional token>
 *
 * - Only `waveshare://pair` links and plain `host:port` / `[ipv6]:port` addresses (the
 *   existing manual-connect format) are accepted; any other scheme, control character,
 *   oversized input, bad port or non-IP host is rejected.
 * - The endpoint must be a private/link-local LAN address on a non-privileged port
 *   (1024..65535). A QR code is untrusted input: without this, a printed code could
 *   make the phone dial a public IP or an internal service port and send it a HELLO
 *   carrying the device name. WaveShare only ever talks to the same Wi-Fi.
 * - The optional `t` token is NOT a security element: it is format-checked and
 *   discarded, never bound into the handshake transcript. Pairing security comes
 *   from the SAS comparison alone; do not treat a token-bearing code as trusted.
 * - Text is percent-encoded as UTF-8 (space is `%20`, `+` is a literal plus) so Korean
 *   device names round-trip exactly.
 */
object QrPairingUri {
    const val SCHEME = "waveshare"
    const val HOST = "pair"
    const val VERSION = 1
    const val MAX_URI_LENGTH = 512
    const val MAX_NAME_CODE_POINTS = 64
    const val MAX_TOKEN_LENGTH = 128
    const val MAX_HOST_LENGTH = 64

    /** Receiver port when a link / address omits it (UdpDiscoveryEngine.DEFAULT_TRANSFER_PORT). */
    const val DEFAULT_PORT = 48556

    private const val PREFIX = "$SCHEME://$HOST"
    private const val NAME_PARAM_PREFIX = "&name="
    private const val HEX = "0123456789ABCDEF"
    private val IPV4_REGEX = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")
    private val IPV6_REGEX = Regex("^[0-9A-Fa-f:.]+(%[A-Za-z0-9_.-]+)?$")
    private val PARAM_KEY_REGEX = Regex("^[a-z][a-z0-9_]{0,15}$")
    private val TOKEN_REGEX = Regex("^[A-Za-z0-9._~-]{1,$MAX_TOKEN_LENGTH}$")

    /**
     * Builds the pairing link for the device at [host]:[port]. [name] is sanitized the same
     * way the display name other devices see is (whitespace collapsed, control/bidi marks
     * stripped, capped at 40 code points). Throws [IllegalArgumentException] for a bad host,
     * port or token.
     *
     * The finished link never exceeds [MAX_URI_LENGTH] — [parse] refuses anything longer, so a
     * name that cannot fit in percent-encoded form (40 emoji take 480 chars) is cut on code
     * point boundaries until the whole link fits; the budget is what is left after the fixed
     * parts, host and token included.
     */
    fun encode(host: String, port: Int, name: String? = null, token: String? = null): String {
        val cleanHost = host.trim()
        require(cleanHost.isNotEmpty() && isValidHost(cleanHost) && isLanHost(cleanHost)) {
            "invalid host: $host"
        }
        require(port in 1024..65535) { "invalid port: $port" }
        val sb = StringBuilder()
        sb.append(PREFIX).append("?v=").append(VERSION)
        sb.append("&ip=").append(percentEncode(cleanHost))
        sb.append("&port=").append(port)
        val cleanToken = token?.trim().orEmpty()
        if (cleanToken.isNotEmpty()) {
            require(TOKEN_REGEX.matches(cleanToken)) { "invalid token" }
            sb.append("&t=").append(percentEncode(cleanToken))
        }
        val cleanName = AppPreferences.sanitizeDisplayName(name)
        if (!cleanName.isNullOrEmpty()) {
            val nameBudget = MAX_URI_LENGTH - sb.length - NAME_PARAM_PREFIX.length
            val fittedName = fitName(cleanName, nameBudget)
            if (fittedName.isNotEmpty()) {
                sb.append(NAME_PARAM_PREFIX).append(percentEncode(fittedName))
            }
        }
        return sb.toString()
    }

    /**
     * The longest prefix of [name] whose percent-encoded form is at most [maxEncodedLength]
     * characters. Cuts on code point boundaries so a surrogate pair (emoji) is never split into
     * an invalid half, and trims spaces the cut may have left at the end.
     */
    private fun fitName(name: String, maxEncodedLength: Int): String {
        if (maxEncodedLength <= 0) return ""
        val out = StringBuilder(name.length)
        var index = 0
        while (index < name.length) {
            val cp = Character.codePointAt(name, index)
            out.appendCodePoint(cp)
            if (percentEncode(out.toString()).length > maxEncodedLength) {
                out.setLength(out.length - Character.charCount(cp))
                break
            }
            index += Character.charCount(cp)
        }
        return out.toString().trimEnd()
    }

    /**
     * Parses scanned QR text (or a typed address). Returns [QrPairResult.Valid] with the
     * endpoint to dial, or [QrPairResult.Invalid] with the reason it was refused.
     */
    fun parse(raw: String?, defaultPort: Int = DEFAULT_PORT): QrPairResult {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return QrPairResult.Invalid(QrReject.EMPTY)
        if (trimmed.length > MAX_URI_LENGTH) return QrPairResult.Invalid(QrReject.TOO_LONG)
        if (containsControlChar(trimmed)) return QrPairResult.Invalid(QrReject.CONTROL_CHARS)
        val lower = trimmed.lowercase(Locale.ROOT)
        return when {
            lower.startsWith("$SCHEME://") -> parsePairUri(trimmed, defaultPort)
            lower.startsWith("$SCHEME:") -> QrPairResult.Invalid(QrReject.BAD_SCHEME)
            trimmed.contains("://") -> QrPairResult.Invalid(QrReject.BAD_SCHEME)
            else -> parseDirectAddress(trimmed, defaultPort)
        }
    }

    private fun parsePairUri(raw: String, defaultPort: Int): QrPairResult {
        val rest = raw.substring("$SCHEME://".length)
        val qIdx = rest.indexOf('?')
        val authority = if (qIdx >= 0) rest.substring(0, qIdx) else rest
        // Only the `pair` target is a pairing link; `waveshare://pair/...` or another host is not.
        if (!authority.equals(HOST, ignoreCase = true)) {
            return QrPairResult.Invalid(QrReject.BAD_SCHEME)
        }
        if (qIdx < 0) return QrPairResult.Invalid(QrReject.MALFORMED)
        val query = rest.substring(qIdx + 1)
        if (query.isEmpty()) return QrPairResult.Invalid(QrReject.MALFORMED)

        val params = HashMap<String, String>()
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            if (eq <= 0) return QrPairResult.Invalid(QrReject.MALFORMED)
            val key = part.substring(0, eq)
            if (!PARAM_KEY_REGEX.matches(key)) return QrPairResult.Invalid(QrReject.MALFORMED)
            // A repeated key could show one address and dial another: refuse it outright.
            if (params.containsKey(key)) return QrPairResult.Invalid(QrReject.MALFORMED)
            params[key] = part.substring(eq + 1)
        }

        val version = params["v"] ?: return QrPairResult.Invalid(QrReject.MALFORMED)
        if (version != VERSION.toString()) {
            return QrPairResult.Invalid(
                if (version.isNotEmpty() && version.all { it in '0'..'9' }) {
                    QrReject.UNSUPPORTED_VERSION
                } else {
                    QrReject.MALFORMED
                }
            )
        }

        val rawIp = params["ip"] ?: return QrPairResult.Invalid(QrReject.MISSING_IP)
        val decodedIp = decodePercent(rawIp) ?: return QrPairResult.Invalid(QrReject.INVALID_ENCODING)
        var host = decodedIp.trim()
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length - 1)
        if (host.isEmpty()) return QrPairResult.Invalid(QrReject.MISSING_IP)
        if (!isValidHost(host) || !isLanHost(host)) return QrPairResult.Invalid(QrReject.INVALID_HOST)

        val port: Int = if (!params.containsKey("port")) {
            defaultPort
        } else {
            val decodedPort = decodePercent(params.getValue("port"))
                ?: return QrPairResult.Invalid(QrReject.INVALID_ENCODING)
            parsePort(decodedPort) ?: return QrPairResult.Invalid(QrReject.INVALID_PORT)
        }
        if (port !in 1024..65535) return QrPairResult.Invalid(QrReject.INVALID_PORT)

        var deviceName: String? = null
        params["name"]?.let { rawName ->
            val decoded = decodePercent(rawName) ?: return QrPairResult.Invalid(QrReject.INVALID_ENCODING)
            if (containsControlChar(decoded)) return QrPairResult.Invalid(QrReject.CONTROL_CHARS)
            if (codePointCount(decoded) > MAX_NAME_CODE_POINTS) {
                return QrPairResult.Invalid(QrReject.INVALID_NAME)
            }
            deviceName = AppPreferences.sanitizeDisplayName(decoded)
        }

        // `t` is an optional hint carried by the link format: validate it when present (a
        // malformed value refuses the whole code) but the target does not keep it.
        params["t"]?.let { rawToken ->
            val decoded = decodePercent(rawToken) ?: return QrPairResult.Invalid(QrReject.INVALID_ENCODING)
            if (!TOKEN_REGEX.matches(decoded)) return QrPairResult.Invalid(QrReject.INVALID_TOKEN)
        }

        return QrPairResult.Valid(PairingTarget(host = host, port = port, deviceName = deviceName))
    }

    /** The existing manual-connect format (`192.168.0.12`, `192.168.0.12:48556`, `[fe80::1]:48556`). */
    private fun parseDirectAddress(raw: String, defaultPort: Int): QrPairResult {
        val parsed = NetworkUtils.parseHostPort(raw, defaultPort)
            ?: return QrPairResult.Invalid(
                if (looksLikeBadPort(raw)) QrReject.INVALID_PORT else QrReject.INVALID_HOST
            )
        if (!isValidHost(parsed.host) || !isLanHost(parsed.host)) {
            return QrPairResult.Invalid(QrReject.INVALID_HOST)
        }
        if (parsed.port !in 1024..65535) return QrPairResult.Invalid(QrReject.INVALID_PORT)
        return QrPairResult.Valid(PairingTarget(host = parsed.host, port = parsed.port))
    }

    private fun looksLikeBadPort(raw: String): Boolean {
        return if (raw.startsWith("[")) {
            val close = raw.indexOf(']')
            close > 1 && raw.length > close + 1 && raw[close + 1] == ':'
        } else {
            raw.count { it == ':' } == 1
        }
    }

    /** Digits only, 1024..65535 (non-privileged); rejects `0`, `80`, `70000`, `-1`, `abc`. */
    private fun parsePort(raw: String): Int? {
        if (raw.isEmpty() || raw.length > 5) return null
        if (!raw.all { it in '0'..'9' }) return null
        val value = raw.toIntOrNull() ?: return null
        return if (value in 1024..65535) value else null
    }

    /**
     * Private / link-local LAN addresses only: RFC1918 IPv4, IPv4 link-local
     * (169.254/16), IPv6 link-local (fe80::/10) and unique-local (fc00::/7).
     * Loopback and public addresses are refused.
     */
    internal fun isLanHost(host: String): Boolean {
        if (host.contains(':')) {
            val addr = runCatching { InetAddress.getByName(host.substringBefore('%')) }
                .getOrNull() as? Inet6Address ?: return false
            // isSiteLocalAddress covers the deprecated fec0::/10, not ULA, so
            // check fc00::/7 by hand.
            val first = addr.address.firstOrNull()?.toInt()?.and(0xFF) ?: return false
            return addr.isLinkLocalAddress || (first and 0xFE) == 0xFC
        }
        val parts = host.split('.').map { it.toIntOrNull() ?: return false }
        if (parts.size != 4) return false
        val (a, b) = parts[0] to parts[1]
        return a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 169 && b == 254)
    }

    /** An IPv4 literal (four 0..255 octets) or an IPv6 literal; host names are not dialed. */
    private fun isValidHost(host: String): Boolean {
        if (host.isEmpty() || host.length > MAX_HOST_LENGTH) return false
        if (host.any { it.isWhitespace() || it.isISOControl() }) return false
        if (host.contains(':')) return isValidIpv6(host)
        if (!host.contains('.')) return false
        val match = IPV4_REGEX.matchEntire(host) ?: return false
        return match.groupValues.drop(1).all { part ->
            // Reject leading-zero octets (some resolvers read 010 as octal).
            (part.length == 1 || !part.startsWith("0")) && (part.toIntOrNull() ?: 256) in 0..255
        }
    }

    private fun isValidIpv6(host: String): Boolean {
        if (!IPV6_REGEX.matches(host)) return false
        val base = host.substringBefore('%')
        if (base.length < 2 || !base.contains(':')) return false
        // A string with ':' is parsed as an IPv6 literal by InetAddress, never looked up via DNS.
        return runCatching { InetAddress.getByName(base) is Inet6Address }.getOrDefault(false)
    }

    private fun containsControlChar(text: String): Boolean {
        for (i in text.indices) {
            val c = text[i]
            if (c.isISOControl() || c == '\u007F') return true
        }
        return false
    }

    private fun codePointCount(text: String): Int = text.codePointCount(0, text.length)

    private fun percentEncode(value: String): String {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        val sb = StringBuilder(bytes.size * 3)
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            val ch = c.toChar()
            if (c < 0x80 && (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in "-._~")) {
                sb.append(ch)
            } else {
                sb.append('%').append(HEX[c shr 4]).append(HEX[c and 0x0F])
            }
        }
        return sb.toString()
    }

    /**
     * Percent-decodes as strict UTF-8: a malformed `%` escape, a stray control byte or an
     * invalid UTF-8 sequence returns null. `+` stays a literal plus (not a space).
     */
    private fun decodePercent(value: String): String? {
        val out = ByteArrayOutputStream(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '%') {
                if (i + 2 >= value.length) return null
                val hi = Character.digit(value[i + 1], 16)
                val lo = Character.digit(value[i + 2], 16)
                if (hi < 0 || lo < 0) return null
                out.write((hi shl 4) or lo)
                i += 3
            } else {
                if (ch.code < 0x20 || ch.code >= 0x7F) return null
                out.write(ch.code)
                i++
            }
        }
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(out.toByteArray()))
                .toString()
        } catch (e: CharacterCodingException) {
            null
        }
    }
}
