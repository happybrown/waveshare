package com.waveshare.app

import com.waveshare.app.update.UpdateCheck
import com.waveshare.app.update.UpdateDownload
import com.waveshare.app.update.UpdateHttp
import java.io.File
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckTest {

    private val digestHex = "1cbdebc3989eb8eb6be52d76469c70eeee257af451f7f03122b871df2cddba1c"
    private val base = "https://github.com/happybrown/waveshare/releases/download/v0.12.3/"

    private fun asset(
        name: String,
        size: Long = 2_481_686L,
        digest: String? = "sha256:$digestHex",
        url: String? = null,
    ): JSONObject = JSONObject().apply {
        put("name", name)
        put("size", size)
        put("browser_download_url", url ?: (base + name))
        if (digest != null) put("digest", digest)
    }

    private fun releaseJson(
        tag: String = "v0.12.3",
        htmlUrl: String = "https://github.com/happybrown/waveshare/releases/tag/v0.12.3",
        draft: Boolean = false,
        prerelease: Boolean = false,
        body: String = "## What's Changed\n* fix: something by @happybrown in https://github.com/happybrown/waveshare/pull/1\n",
        assets: JSONArray = JSONArray(),
    ): String = JSONObject().apply {
        put("tag_name", tag)
        put("html_url", htmlUrl)
        put("draft", draft)
        put("prerelease", prerelease)
        put("published_at", "2026-12-29T08:13:22Z")
        put("body", body)
        put("assets", assets)
    }.toString()

    // ---- SemVer comparison ----

    @Test
    fun compareOrdersVersionsPartByPart() {
        assertTrue(UpdateCheck.compare("0.12.2", "0.12.3") < 0)
        assertTrue(UpdateCheck.compare("0.12.3", "0.12.2") > 0)
        assertTrue(UpdateCheck.compare("0.12.9", "0.12.10") < 0)
        assertTrue(UpdateCheck.compare("0.13.0", "0.12.9") > 0)
        assertTrue(UpdateCheck.compare("1.0.0", "0.99.99") > 0)
        assertEquals(0, UpdateCheck.compare("0.12.2", "0.12.2"))
    }

    @Test
    fun compareIgnoresPrefixMissingPartsAndBuildSuffix() {
        assertEquals(0, UpdateCheck.compare("v0.12.3", "0.12.3"))
        assertEquals(0, UpdateCheck.compare("0.12.3-release", "0.12.3"))
        assertEquals(0, UpdateCheck.compare("0.12.3-debug", "0.12.3"))
        assertEquals(0, UpdateCheck.compare("0.12", "0.12.0"))
        // A part that is not a number counts as 0, so a malformed version never ranks above a real one.
        assertEquals(0, UpdateCheck.compare("0.12.x", "0.12.0"))
        assertTrue(UpdateCheck.compare("0.12.x", "0.12.1") < 0)
    }

    // ---- Release JSON parsing ----

    @Test
    fun parsePicksSignedReleaseApkAndDigest() {
        val assets = JSONArray()
            .put(asset("WaveShare-0.12.3.apk", digest = null))
            .put(asset("WaveShare-0.12.3-unsigned.apk"))
            .put(asset("WaveShare-0.12.3-debug.apk"))
            .put(asset("WaveShare-0.12.3-release.apk"))

        val release = UpdateCheck.parse(releaseJson(assets = assets), "0.12.2", korean = true)
        assertNotNull(release)
        assertEquals("0.12.3", release!!.version)
        assertEquals("https://github.com/happybrown/waveshare/releases/tag/v0.12.3", release.page)
        assertEquals("2026-12-29T08:13:22Z", release.publishedAt)
        val apk = release.apk
        assertNotNull(apk)
        assertEquals("WaveShare-0.12.3-release.apk", apk!!.name)
        assertEquals(base + "WaveShare-0.12.3-release.apk", apk.url)
        assertEquals(2_481_686L, apk.size)
        assertEquals(digestHex, apk.sha256)
        assertNull("no separate checksum file needed when the digest is published", apk.sha256Url)
        assertEquals(listOf("fix: something"), release.notes)
    }

    @Test
    fun parseSkipsUnsignedAndDebugApksOnly() {
        val assets = JSONArray()
            .put(asset("WaveShare-0.12.3-unsigned.apk"))
            .put(asset("WaveShare-0.12.3-debug.apk"))
            .put(asset("WaveShare-0.12.3-release.apk.sha256", digest = null))
            .put(JSONObject().apply {
                put("name", "waveshare-source.zip")
                put("size", 100L)
                put("browser_download_url", base + "waveshare-source.zip")
            })

        val release = UpdateCheck.parse(releaseJson(assets = assets), "0.12.2")
        assertNotNull("the release itself is still valid", release)
        assertNull("nothing installable among debug/unsigned assets", release!!.apk)
    }

    @Test
    fun parseFallsBackToAnotherNonDebugApk() {
        val assets = JSONArray()
            .put(asset("WaveShare-0.12.3-unsigned.apk", digest = null))
            .put(asset("other-build.apk", digest = null))

        val release = UpdateCheck.parse(releaseJson(assets = assets), "0.12.2")
        assertEquals("other-build.apk", release?.apk?.name)
    }

    @Test
    fun parseIgnoresApksWithWrongHostUrlOrSize() {
        val hijacked = JSONArray().put(
            asset("WaveShare-0.12.3-release.apk", url = "https://evil.example/WaveShare-0.12.3-release.apk")
        )
        assertNull(UpdateCheck.parse(releaseJson(assets = hijacked), "0.12.2")?.apk)

        val httpUrl = JSONArray().put(
            asset("WaveShare-0.12.3-release.apk", url = "http://github.com/happybrown/waveshare/releases/download/v0.12.3/WaveShare-0.12.3-release.apk")
        )
        assertNull(UpdateCheck.parse(releaseJson(assets = httpUrl), "0.12.2")?.apk)

        val zeroSize = JSONArray().put(asset("WaveShare-0.12.3-release.apk", size = 0L))
        assertNull(UpdateCheck.parse(releaseJson(assets = zeroSize), "0.12.2")?.apk)

        val otherVersion = JSONArray().put(
            asset("WaveShare-0.12.3-release.apk", url = "https://github.com/happybrown/waveshare/releases/download/v0.12.1/WaveShare-0.12.3-release.apk")
        )
        assertNull(UpdateCheck.parse(releaseJson(assets = otherVersion), "0.12.2")?.apk)
    }

    @Test
    fun parseRejectsDraftPrereleaseOldAndMalformedReleases() {
        assertNull(UpdateCheck.parse(releaseJson(draft = true), "0.12.2"))
        assertNull(UpdateCheck.parse(releaseJson(prerelease = true), "0.12.2"))
        assertNull("same version is not newer", UpdateCheck.parse(releaseJson(tag = "v0.12.2"), "0.12.2"))
        assertNull("older is not newer", UpdateCheck.parse(releaseJson(tag = "v0.11.9"), "0.12.2"))
        assertNull("a suffixed tag is not a final version", UpdateCheck.parse(releaseJson(tag = "v0.12.3-beta"), "0.12.2"))
        assertNull("broken JSON", UpdateCheck.parse("{not json", "0.12.2"))
        assertNull(
            "page not on the repository's release path",
            UpdateCheck.parse(releaseJson(htmlUrl = "https://evil.example/happybrown/waveshare/releases/tag/v0.12.3"), "0.12.2")
        )
        // A tag without the "v" prefix is still a version.
        assertEquals("0.12.3", UpdateCheck.parse(releaseJson(tag = "0.12.3"), "0.12.2")?.version)
    }

    @Test
    fun isReleaseTellsAnAnswerFromNoAnswer() {
        assertTrue(UpdateCheck.isRelease(releaseJson(tag = "v0.12.2")))
        assertFalse(UpdateCheck.isRelease("{\"message\":\"Not Found\"}"))
        assertFalse(UpdateCheck.isRelease("not json"))
    }

    @Test
    fun digestComesFromShaAssetOrBodyWhenAssetHasNone() {
        val shaName = "WaveShare-0.12.3-release.apk.sha256"
        val assets = JSONArray()
            .put(asset("WaveShare-0.12.3-release.apk", digest = null))
            .put(asset(shaName, size = 90L, digest = null))
        val release = UpdateCheck.parse(releaseJson(assets = assets), "0.12.2")
        val apk = release?.apk
        assertNotNull(apk)
        assertNull(apk!!.sha256)
        assertEquals(base + shaName, apk.sha256Url)

        val bodyWithSha = "## What's Changed\n* fix: y\n\nSHA-256: $digestHex\n"
        val fromBody = UpdateCheck.parse(releaseJson(body = bodyWithSha, assets = JSONArray().put(asset("WaveShare-0.12.3-release.apk", digest = null))), "0.12.2")
        assertEquals(digestHex, fromBody?.apk?.sha256)

        // An unknown digest algorithm is ignored, falling back to the notes / checksum file.
        val unknownAlgo = JSONArray().put(asset("WaveShare-0.12.3-release.apk", digest = "sha512:abcd"))
        assertNull(UpdateCheck.parse(releaseJson(assets = unknownAlgo), "0.12.2")?.apk?.sha256)
    }

    // ---- Asset-name whitelist ----

    @Test
    fun safeAssetNameRejectsTraversalAndSeparators() {
        assertTrue(UpdateCheck.isSafeAssetName("WaveShare-0.12.3-release.apk"))
        assertTrue(UpdateCheck.isSafeAssetName("WaveShare-0.12.3-release.apk.sha256"))
        assertFalse(UpdateCheck.isSafeAssetName("../../evil.apk"))
        assertFalse(UpdateCheck.isSafeAssetName("..%2Fevil.apk".replace("%2F", "/")))
        assertFalse(UpdateCheck.isSafeAssetName("a/b.apk"))
        assertFalse(UpdateCheck.isSafeAssetName("a\\b.apk"))
        assertFalse(UpdateCheck.isSafeAssetName("WaveShare 0.12.3.apk"))
        assertFalse(UpdateCheck.isSafeAssetName(".hidden.apk"))
        assertFalse(UpdateCheck.isSafeAssetName("WaveShare..apk"))
        assertFalse(UpdateCheck.isSafeAssetName(""))
        assertFalse(UpdateCheck.isSafeAssetName("a".repeat(129) + ".apk"))
    }

    @Test
    fun parseSkipsApkWithTraversalAssetName() {
        val assets = JSONArray().put(asset("../../evil.apk", digest = null))
        assertNull(UpdateCheck.parse(releaseJson(assets = assets), "0.12.2")?.apk)
    }

    @Test
    fun fileInDirStaysInsideCacheFolder() {
        val dir = Files.createTempDirectory("waveshare-updates-").toFile()
        val inside = UpdateDownload.fileInDir(dir, "WaveShare-0.12.3-release.apk")
        assertNotNull(inside)
        assertEquals(dir.canonicalFile, inside!!.canonicalFile.parentFile)
        assertNotNull(UpdateDownload.fileInDir(dir, "WaveShare-0.12.3-release.apk.part"))
        assertNull(UpdateDownload.fileInDir(dir, "../../evil.apk"))
        assertNull(UpdateDownload.fileInDir(dir, "sub/evil.apk"))
        assertNull(UpdateDownload.fileInDir(dir, File(dir, "x.apk").absolutePath))
        dir.deleteRecursively()
    }

    // ---- Checksums ----

    @Test
    fun sha256OfReadsAMatchingChecksumFile() {
        assertEquals(digestHex, UpdateCheck.sha256Of("$digestHex  WaveShare-0.12.3-release.apk\n", "WaveShare-0.12.3-release.apk"))
        assertEquals(digestHex, UpdateCheck.sha256Of("${digestHex.uppercase()} *WaveShare-0.12.3-release.apk", "WaveShare-0.12.3-release.apk"))
        assertEquals(digestHex, UpdateCheck.sha256Of(digestHex, "WaveShare-0.12.3-release.apk"))
        assertNull("names another file", UpdateCheck.sha256Of("$digestHex  WaveShare-0.12.2-release.apk", "WaveShare-0.12.3-release.apk"))
        assertNull("not 64 hex", UpdateCheck.sha256Of("abc123  WaveShare-0.12.3-release.apk", "WaveShare-0.12.3-release.apk"))
        assertNull("empty", UpdateCheck.sha256Of("", "WaveShare-0.12.3-release.apk"))
    }

    @Test
    fun parseDigestAcceptsOnlySha256Hex() {
        assertEquals(digestHex, UpdateCheck.parseDigest("sha256:$digestHex"))
        assertEquals(digestHex, UpdateCheck.parseDigest("SHA256:${digestHex.uppercase()}"))
        assertNull(UpdateCheck.parseDigest("sha512:$digestHex"))
        assertNull(UpdateCheck.parseDigest("sha256:nothex"))
    }

    // ---- Release notes ----

    @Test
    fun notesPreferKoreanSectionWhenAsked() {
        val body = "## English\n- English line\n\n## 한국어\n- 한국어 줄\n"
        assertEquals(listOf("한국어 줄"), UpdateCheck.parseNotes(body, korean = true))
        assertEquals(listOf("English line"), UpdateCheck.parseNotes(body, korean = false))
    }

    @Test
    fun notesCleanGitHubAutoGeneratedChangelog() {
        val body = """
            ## What's Changed
            * fix(files): 카테고리 뒤로가기 복귀 by @happybrown in https://github.com/happybrown/waveshare/pull/28
            * **feat(update)**: 인앱 업데이트 추가 by @happybrown in https://github.com/happybrown/waveshare/pull/29

            **Full Changelog**: https://github.com/happybrown/waveshare/compare/v0.12.2...v0.12.3
        """.trimIndent()
        assertEquals(
            listOf("fix(files): 카테고리 뒤로가기 복귀", "feat(update): 인앱 업데이트 추가"),
            UpdateCheck.parseNotes(body, korean = true)
        )
    }

    @Test
    fun notesFallBackToPlainLinesWithoutBullets() {
        val body = "## Notes\n- first item\n  continued here\n- second\n"
        assertEquals(listOf("first item continued here", "second"), UpdateCheck.parseNotes(body, korean = true))
        assertEquals(emptyList<String>(), UpdateCheck.parseNotes("", korean = true))
    }

    // ---- URL allowlist ----

    @Test
    fun allowedHostsAcceptGitHubHttpsUrls() {
        assertTrue(UpdateHttp.isAllowedUrl("https://api.github.com/repos/happybrown/waveshare/releases/latest"))
        assertTrue(UpdateHttp.isAllowedUrl(base + "WaveShare-0.12.3-release.apk"))
        assertTrue(UpdateHttp.isAllowedUrl("https://objects.githubusercontent.com/github-production-release-asset/1/2?X-Amz-Signature=abc"))
        assertTrue(UpdateHttp.isAllowedUrl("https://release-assets.githubusercontent.com/github-production-release-asset/1/2"))
    }

    @Test
    fun allowedHostsRejectHttpOtherHostsAndTricks() {
        assertFalse(UpdateHttp.isAllowedUrl("http://api.github.com/repos/happybrown/waveshare/releases/latest"))
        assertFalse(UpdateHttp.isAllowedUrl("https://evil.example/releases/latest"))
        assertFalse(UpdateHttp.isAllowedUrl("https://api.github.com.evil.example/releases/latest"))
        assertFalse(UpdateHttp.isAllowedUrl("https://github.com.evil.example/x"))
        assertFalse("userinfo trick", UpdateHttp.isAllowedUrl("https://api.github.com@evil.example/x"))
        assertFalse("userinfo before host", UpdateHttp.isAllowedUrl("https://evil.example@api.github.com/x"))
        assertFalse("explicit port", UpdateHttp.isAllowedUrl("https://api.github.com:8443/x"))
        assertFalse("explicit 443", UpdateHttp.isAllowedUrl("https://api.github.com:443/x"))
        assertFalse("fragment", UpdateHttp.isAllowedUrl("https://api.github.com/x#frag"))
        assertFalse("backslash trick", UpdateHttp.isAllowedUrl("https://api.github.com\\@evil.example/x"))
        assertFalse("whitespace", UpdateHttp.isAllowedUrl("https://api.github.com/repos/ happy"))
        assertFalse("ftp", UpdateHttp.isAllowedUrl("ftp://api.github.com/x"))
        assertFalse("empty", UpdateHttp.isAllowedUrl(""))
        assertFalse("not a url", UpdateHttp.isAllowedUrl("javascript:alert(1)"))
    }
}
