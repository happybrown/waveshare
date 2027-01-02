package com.waveshare.app

import com.waveshare.app.pairing.QrPairResult
import com.waveshare.app.pairing.QrPairingUri
import com.waveshare.app.pairing.QrReject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrPairingUriTest {

    private fun valid(raw: String?, defaultPort: Int = QrPairingUri.DEFAULT_PORT) =
        (QrPairingUri.parse(raw, defaultPort) as? QrPairResult.Valid)?.target

    private fun reject(raw: String?): QrReject =
        (QrPairingUri.parse(raw) as QrPairResult.Invalid).reason

    // ---- encode / parse round trips ----

    @Test
    fun encodeBuildsVersionedPairLink() {
        val link = QrPairingUri.encode("192.168.0.12", 48556, "명진의 갤럭시")
        assertTrue(link.startsWith("waveshare://pair?v=1&ip=192.168.0.12&port=48556&name="))
        // Only ASCII, no raw spaces or control characters in the payload.
        assertTrue(link.all { it.code in 0x21..0x7E })
    }

    @Test
    fun ipv4RoundTripKeepsHostPortAndName() {
        val link = QrPairingUri.encode("192.168.0.12", 48556, "명진의 갤럭시")
        val target = valid(link)!!
        assertEquals("192.168.0.12", target.host)
        assertEquals(48556, target.port)
        assertEquals("명진의 갤럭시", target.deviceName)
    }

    @Test
    fun ipv6RoundTrip() {
        val link = QrPairingUri.encode("fe80::1", 49000, "탭 A6")
        val target = valid(link)!!
        assertEquals("fe80::1", target.host)
        assertEquals(49000, target.port)
        assertEquals("탭 A6", target.deviceName)
    }

    @Test
    fun fullIpv6AndBracketedIpAccepted() {
        assertEquals("fd00::8a2e:370:7334", valid(QrPairingUri.encode("fd00::8a2e:370:7334", 48556))!!.host)
        // Bracketed form (the way an address is typed / copied) is tolerated in the ip field.
        val bracketed = "waveshare://pair?v=1&ip=%5Bfe80::1%5D&port=48556"
        assertEquals("fe80::1", valid(bracketed)!!.host)
    }

    @Test
    fun scopedLinkLocalIpv6Accepted() {
        val link = QrPairingUri.encode("fe80::1%wlan0", 48556)
        assertEquals("fe80::1%wlan0", valid(link)!!.host)
    }

    @Test
    fun koreanSpacesAndSpecialCharactersInNameRoundTrip() {
        val name = "조 명진 & 탭 #1 + 100% (거실) ~_-.@/\u00e9"
        val link = QrPairingUri.encode("10.0.0.5", 48556, name)
        val target = valid(link)!!
        assertEquals(name, target.deviceName)
        // Space is encoded as %20 (never '+') and '+' stays a literal plus.
        assertTrue(link.contains("name="))
        assertFalse(link.substringAfter("name=").contains('+'))
        assertTrue(link.contains("%20"))
    }

    @Test
    fun plusInQueryIsLiteralPlus() {
        val target = valid("waveshare://pair?v=1&ip=10.0.0.5&port=48556&name=A+B")!!
        assertEquals("A+B", target.deviceName)
    }

    @Test
    fun emojiNameRoundTrips() {
        val target = valid(QrPairingUri.encode("10.0.0.5", 48556, "엄마 폰 📱"))!!
        assertEquals("엄마 폰 📱", target.deviceName)
    }

    @Test
    fun tokenIsOptionalAndValidated() {
        // A link may carry `t`; it is validated but is not part of the dialed target.
        val link = QrPairingUri.encode("10.0.0.5", 48556, "폰", token = "abc_123-XYZ.~")
        val target = valid(link)!!
        assertEquals("10.0.0.5", target.host)
        assertEquals(48556, target.port)
        assertEquals("폰", target.deviceName)
        assertEquals(QrReject.INVALID_TOKEN, reject("waveshare://pair?v=1&ip=10.0.0.5&port=48556&t=has%20space"))
        assertEquals(QrReject.INVALID_TOKEN, reject("waveshare://pair?v=1&ip=10.0.0.5&port=48556&t=" + "a".repeat(129)))
    }

    // ---- encode always produces a link parse() accepts (MAX_URI_LENGTH budget) ----

    @Test
    fun fortyEmojiNameIsCutToStayWithinTheUriLimitAndStillParsesValid() {
        // 40 emoji is the display-name cap, but 4 UTF-8 bytes each become 12 percent-encoded
        // chars: 40 x 12 + fixed parts = 533 > MAX_URI_LENGTH. encode() must cut the name on
        // whole code points so the finished link still round-trips as Valid.
        val emoji = "\uD83D\uDCF1" // 📱
        val link = QrPairingUri.encode("192.168.0.12", 48556, emoji.repeat(40))
        assertTrue("link was ${link.length} chars", link.length <= QrPairingUri.MAX_URI_LENGTH)
        val target = valid(link)
        assertNotNull(target)
        val name = target!!.deviceName!!
        // Even UTF-16 length and a repetition of the same pair: no lone surrogate half left.
        assertEquals(0, name.length % 2)
        assertEquals(emoji.repeat(name.length / 2), name)
        assertEquals(38, name.codePointCount(0, name.length))
        assertEquals("192.168.0.12", target.host)
        assertEquals(48556, target.port)
    }

    @Test
    fun fortyKoreanCharsNameStillFitsInFull() {
        // 3 UTF-8 bytes -> 9 encoded chars each: 40 x 9 + fixed parts = 413, inside the limit.
        val name = "가".repeat(40)
        val link = QrPairingUri.encode("192.168.0.12", 48556, name)
        assertTrue(link.length <= QrPairingUri.MAX_URI_LENGTH)
        assertEquals(name, valid(link)!!.deviceName)
    }

    @Test
    fun tokenLengthComesOutOfTheNameBudget() {
        val emoji = "\uD83D\uDCF1"
        val token = "t".repeat(120)
        val link = QrPairingUri.encode("192.168.0.12", 48556, emoji.repeat(40), token)
        assertTrue("link was ${link.length} chars", link.length <= QrPairingUri.MAX_URI_LENGTH)
        val target = valid(link)
        assertNotNull(target)
        val name = target!!.deviceName!!
        assertTrue(name.isNotEmpty())
        assertEquals(emoji.repeat(name.length / 2), name)
        assertEquals("192.168.0.12", target.host)
    }

    @Test
    fun longIpv6HostAndEmojiNameRoundTrip() {
        val emoji = "\uD83D\uDCF1"
        val host = "fd12:3456:85a3::8a2e:370:7334"
        val link = QrPairingUri.encode(host, 65535, emoji.repeat(40))
        assertTrue("link was ${link.length} chars", link.length <= QrPairingUri.MAX_URI_LENGTH)
        val target = valid(link)!!
        assertEquals(host, target.host)
        assertEquals(65535, target.port)
        val name = target.deviceName!!
        assertEquals(emoji.repeat(name.length / 2), name)
    }

    @Test
    fun portAndNameOmittedFallBackToDefaults() {
        val target = valid("waveshare://pair?v=1&ip=10.0.0.5")!!
        assertEquals(48556, target.port)
        assertNull(target.deviceName)
        assertEquals(45455, valid("waveshare://pair?v=1&ip=10.0.0.5", 45455)!!.port)
    }

    @Test
    fun schemeAndTargetAreCaseInsensitive() {
        val target = valid("WaveShare://PAIR?v=1&ip=10.0.0.5&port=48556")!!
        assertEquals("10.0.0.5", target.host)
    }

    @Test
    fun unknownQueryKeysAreIgnoredForForwardCompatibility() {
        val target = valid("waveshare://pair?v=1&ip=10.0.0.5&port=48556&future=1")!!
        assertEquals("10.0.0.5", target.host)
    }

    @Test
    fun outerWhitespaceFromScannerIsTrimmed() {
        val link = QrPairingUri.encode("10.0.0.5", 48556, "폰")
        assertEquals("10.0.0.5", valid("  $link\n")!!.host)
    }

    // ---- rejections ----

    @Test
    fun blankInputIsRejected() {
        assertEquals(QrReject.EMPTY, reject(null))
        assertEquals(QrReject.EMPTY, reject(""))
        assertEquals(QrReject.EMPTY, reject("   "))
    }

    @Test
    fun wrongSchemeIsRejected() {
        assertEquals(QrReject.BAD_SCHEME, reject("http://192.168.0.12:48556"))
        assertEquals(QrReject.BAD_SCHEME, reject("https://pair?v=1&ip=192.168.0.12&port=48556"))
        assertEquals(QrReject.BAD_SCHEME, reject("waveshare:pair?v=1&ip=192.168.0.12"))
        assertEquals(QrReject.BAD_SCHEME, reject("waveshare://other?v=1&ip=192.168.0.12&port=48556"))
    }

    @Test
    fun unsupportedOrMissingVersionIsRejected() {
        assertEquals(QrReject.UNSUPPORTED_VERSION, reject("waveshare://pair?v=2&ip=192.168.0.12&port=48556"))
        assertEquals(QrReject.UNSUPPORTED_VERSION, reject("waveshare://pair?v=0&ip=192.168.0.12&port=48556"))
        assertEquals(QrReject.MALFORMED, reject("waveshare://pair?ip=192.168.0.12&port=48556"))
        assertEquals(QrReject.MALFORMED, reject("waveshare://pair?v=one&ip=192.168.0.12&port=48556"))
    }

    @Test
    fun outOfRangeOrNonNumericPortsAreRejected() {
        assertEquals(QrReject.INVALID_PORT, reject("waveshare://pair?v=1&ip=192.168.0.12&port=0"))
        assertEquals(QrReject.INVALID_PORT, reject("waveshare://pair?v=1&ip=192.168.0.12&port=70000"))
        assertEquals(QrReject.INVALID_PORT, reject("waveshare://pair?v=1&ip=192.168.0.12&port=65536"))
        assertEquals(QrReject.INVALID_PORT, reject("waveshare://pair?v=1&ip=192.168.0.12&port=abc"))
        assertEquals(QrReject.INVALID_PORT, reject("waveshare://pair?v=1&ip=192.168.0.12&port=-1"))
        assertEquals(QrReject.INVALID_PORT, reject("waveshare://pair?v=1&ip=192.168.0.12&port=48556x"))
        assertEquals(QrReject.INVALID_PORT, reject("waveshare://pair?v=1&ip=192.168.0.12&port="))
        assertEquals(QrReject.INVALID_PORT, reject("waveshare://pair?v=1&ip=192.168.0.12&port=%2B48556"))
        // Boundaries that are valid.
        assertEquals(1024, valid("waveshare://pair?v=1&ip=192.168.0.12&port=1024")!!.port)
        assertEquals(65535, valid("waveshare://pair?v=1&ip=192.168.0.12&port=65535")!!.port)
    }

    @Test
    fun emptyOrMissingIpIsRejected() {
        assertEquals(QrReject.MISSING_IP, reject("waveshare://pair?v=1&port=48556"))
        assertEquals(QrReject.MISSING_IP, reject("waveshare://pair?v=1&ip=&port=48556"))
        assertEquals(QrReject.MISSING_IP, reject("waveshare://pair?v=1&ip=%20&port=48556"))
        assertEquals(QrReject.MISSING_IP, reject("waveshare://pair?v=1&ip=%5B%5D&port=48556"))
    }

    @Test
    fun hostNamesAndMalformedIpsAreRejected() {
        assertEquals(QrReject.INVALID_HOST, reject("waveshare://pair?v=1&ip=evil.example.com&port=48556"))
        assertEquals(QrReject.INVALID_HOST, reject("waveshare://pair?v=1&ip=localhost&port=48556"))
        assertEquals(QrReject.INVALID_HOST, reject("waveshare://pair?v=1&ip=192.168.0.256&port=48556"))
        assertEquals(QrReject.INVALID_HOST, reject("waveshare://pair?v=1&ip=999.999.1.1&port=48556"))
        assertEquals(QrReject.INVALID_HOST, reject("waveshare://pair?v=1&ip=1.2.3&port=48556"))
        assertEquals(QrReject.INVALID_HOST, reject("waveshare://pair?v=1&ip=192.168.0.1%20x&port=48556"))
        assertEquals(QrReject.INVALID_HOST, reject("waveshare://pair?v=1&ip=gggg::1&port=48556"))
        assertEquals(QrReject.INVALID_HOST, reject("waveshare://pair?v=1&ip=192.168.0.12;rm&port=48556"))
    }

    @Test
    fun oversizedInputIsRejected() {
        val long = "waveshare://pair?v=1&ip=192.168.0.12&port=48556&name=" + "a".repeat(QrPairingUri.MAX_URI_LENGTH)
        assertEquals(QrReject.TOO_LONG, reject(long))
    }

    @Test
    fun controlCharactersAreRejected() {
        assertEquals(QrReject.CONTROL_CHARS, reject("waveshare://pair?v=1&ip=192.168.0.12&port=48556\u0007"))
        assertEquals(QrReject.CONTROL_CHARS, reject("192.168.0.12\u0000:48556"))
        // %00 decodes to NUL inside the name -> rejected, not silently truncated.
        assertEquals(QrReject.CONTROL_CHARS, reject("waveshare://pair?v=1&ip=192.168.0.12&port=48556&name=abc%00def"))
        assertEquals(QrReject.CONTROL_CHARS, reject("waveshare://pair?v=1&ip=192.168.0.12&port=48556&name=a%0Ab"))
    }

    @Test
    fun malformedPercentEncodingIsRejected() {
        assertEquals(QrReject.INVALID_ENCODING, reject("waveshare://pair?v=1&ip=192.168.0.12&port=48556&name=%ZZ"))
        assertEquals(QrReject.INVALID_ENCODING, reject("waveshare://pair?v=1&ip=192.168.0.12&port=48556&name=%E0%A4"))
        assertEquals(QrReject.INVALID_ENCODING, reject("waveshare://pair?v=1&ip=192.168.0.12&port=48556&name=abc%2"))
        assertEquals(QrReject.INVALID_ENCODING, reject("waveshare://pair?v=1&ip=192.168.0.12&port=48556&name=한글"))
    }

    @Test
    fun overlyLongNameIsRejected() {
        // 65 ASCII characters stay well inside MAX_URI_LENGTH, so the name cap itself is what refuses it.
        val name = "a".repeat(QrPairingUri.MAX_NAME_CODE_POINTS + 1)
        val link = "waveshare://pair?v=1&ip=192.168.0.12&port=48556&name=$name"
        assertTrue(link.length < QrPairingUri.MAX_URI_LENGTH)
        assertEquals(QrReject.INVALID_NAME, reject(link))
    }

    @Test
    fun malformedQueriesAreRejected() {
        assertEquals(QrReject.MALFORMED, reject("waveshare://pair"))
        assertEquals(QrReject.MALFORMED, reject("waveshare://pair?"))
        assertEquals(QrReject.MALFORMED, reject("waveshare://pair?v=1&ip=192.168.0.12&port=48556&flag"))
        assertEquals(QrReject.MALFORMED, reject("waveshare://pair?v=1&ip=192.168.0.12&ip=10.0.0.1&port=48556"))
        assertEquals(QrReject.MALFORMED, reject("waveshare://pair?v=1&IP=192.168.0.12&port=48556"))
        assertEquals(QrReject.BAD_SCHEME, reject("waveshare://pair/?v=1&ip=192.168.0.12&port=48556"))
        assertEquals(QrReject.MALFORMED, reject("waveshare://pair?v=1&ip=192.168.0.12&port=48556&bad-key=1"))
    }

    @Test
    fun bidiOverrideInNameIsStrippedNotShown() {
        val target = valid("waveshare://pair?v=1&ip=192.168.0.12&port=48556&name=%E2%80%AEabc")!!
        assertEquals("abc", target.deviceName)
    }

    // ---- existing direct-connection (manual address) compatibility ----

    @Test
    fun legacyHostPortAddressesStillParse() {
        val v4 = valid("192.168.0.12:48556")!!
        assertEquals("192.168.0.12", v4.host)
        assertEquals(48556, v4.port)
        assertNull(v4.deviceName)

        val v4Default = valid("192.168.0.12")!!
        assertEquals("192.168.0.12", v4Default.host)
        assertEquals(QrPairingUri.DEFAULT_PORT, v4Default.port)

        val v6 = valid("[fe80::1]:49000")!!
        assertEquals("fe80::1", v6.host)
        assertEquals(49000, v6.port)

        val v6Bare = valid("fe80::1")!!
        assertEquals("fe80::1", v6Bare.host)
        assertEquals(QrPairingUri.DEFAULT_PORT, v6Bare.port)
    }

    @Test
    fun legacyAddressRejectionsUseTheSameStrictRules() {
        assertEquals(QrReject.INVALID_PORT, reject("192.168.0.12:0"))
        assertEquals(QrReject.INVALID_PORT, reject("192.168.0.12:70000"))
        assertEquals(QrReject.INVALID_PORT, reject("192.168.0.12:abc"))
        assertEquals(QrReject.INVALID_PORT, reject("[fe80::1]:0"))
        assertEquals(QrReject.INVALID_PORT, reject("[fe80::1]:"))
        assertEquals(QrReject.INVALID_HOST, reject("999.0.0.1"))
        assertEquals(QrReject.INVALID_HOST, reject("1.2.3"))
        assertEquals(QrReject.INVALID_HOST, reject("[fe80::1"))
        assertEquals(QrReject.INVALID_HOST, reject("router.local:48556"))
        assertEquals(QrReject.INVALID_HOST, reject("192.168.000.12"))
    }

    @Test
    fun publicLoopbackAndPrivilegedPortRejected() {
        // A QR code is untrusted: it must not dial public IPs, loopback, or
        // privileged service ports and leak the device name in a HELLO.
        assertEquals(QrReject.INVALID_HOST, reject("waveshare://pair?v=1&ip=8.8.8.8&port=48556"))
        assertEquals(QrReject.INVALID_HOST, reject("waveshare://pair?v=1&ip=127.0.0.1&port=48556"))
        assertEquals(QrReject.INVALID_HOST, reject("waveshare://pair?v=1&ip=2001:db8::1&port=48556"))
        assertEquals(QrReject.INVALID_HOST, reject("8.8.8.8:48556"))
        assertEquals(QrReject.INVALID_PORT, reject("waveshare://pair?v=1&ip=192.168.0.12&port=80"))
        assertEquals(QrReject.INVALID_PORT, reject("192.168.0.12:22"))
        // Private ranges still work.
        assertEquals("172.16.0.9", valid("172.16.0.9:48556")!!.host)
        assertEquals("169.254.1.2", valid("169.254.1.2")!!.host)
    }
}
