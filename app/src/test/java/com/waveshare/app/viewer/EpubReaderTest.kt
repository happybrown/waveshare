package com.waveshare.app.viewer

import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpubReaderTest {

    private val containerXml =
        """<?xml version="1.0"?><container><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""

    private fun opf(title: String, chapterHrefs: List<String>): String {
        val items = chapterHrefs.mapIndexed { i, href ->
            """<item id="c${i + 1}" href="$href" media-type="application/xhtml+xml"/>"""
        }.joinToString("")
        val spine = chapterHrefs.indices.joinToString("") { """<itemref idref="c${it + 1}"/>""" }
        return """<?xml version="1.0"?><package><metadata><dc:title>$title</dc:title></metadata>
            <manifest>$items</manifest><spine>$spine</spine></package>"""
    }

    private fun writeEpub(
        container: String = containerXml,
        opf: String? = null,
        chapters: List<Pair<String, String>> = listOf(
            "OEBPS/ch1.xhtml" to """<html><body><h1>첫 챕터</h1><p>안녕하세요.</p><p>두 번째 문단입니다.</p></body></html>""",
            "OEBPS/text/ch2.xhtml" to """<html><body><h2>둘째 챕터</h2><p>여기는 두 번째 파일이에요.</p></body></html>"""
        ),
        binaries: List<Pair<String, ByteArray>> = emptyList()
    ): File {
        val f = File.createTempFile("sample", ".epub")
        ZipOutputStream(FileOutputStream(f)).use { zip ->
            fun put(name: String, body: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            put("META-INF/container.xml", container)
            put(
                "OEBPS/content.opf",
                opf ?: opf("테스트 책", listOf("ch1.xhtml", "text/ch2.xhtml"))
            )
            chapters.forEach { (name, body) -> put(name, body) }
            binaries.forEach { (name, body) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(body)
                zip.closeEntry()
            }
        }
        return f
    }

    private fun singleChapterEpub(
        chapterPath: String,
        chapterHtml: String,
        binaries: List<Pair<String, ByteArray>> = emptyList()
    ): File {
        val href = chapterPath.removePrefix("OEBPS/")
        return writeEpub(
            opf = opf("그림 책", listOf(href)),
            chapters = listOf(chapterPath to chapterHtml),
            binaries = binaries
        )
    }

    @Test
    fun parsesSpineChaptersInOrder() {
        val book = EpubReader.parse(writeEpub())
        assertNotNull(book)
        assertEquals("테스트 책", book!!.title)
        assertEquals(2, book.sections.size)
        assertEquals("첫 챕터", book.sections[0].title)
        assertTrue(book.sections[0].text.contains("안녕하세요."))
        assertTrue(book.sections[0].text.contains("두 번째 문단입니다."))
        assertEquals("둘째 챕터", book.sections[1].title)
        assertTrue(book.sections[1].text.contains("여기는 두 번째 파일이에요."))
        assertEquals(false, book.truncated)
    }

    @Test
    fun returnsNullForNonEpub() {
        val f = File.createTempFile("broken", ".epub")
        f.writeText("not a zip")
        assertEquals(null, EpubReader.parse(f))
    }

    @Test
    fun overEntryLimitChapterShowsPrefixAndBookIsMarkedTruncated() {
        val small = """<html><body><h1>작은 챕터</h1><p>들어 있어요.</p></body></html>"""
        val huge = "<html><body><p>" + "가".repeat(2000) + "</p></body></html>"
        val f = writeEpub(
            chapters = listOf(
                "OEBPS/ch1.xhtml" to small,
                "OEBPS/text/ch2.xhtml" to huge
            )
        )
        val book = EpubReader.parse(
            f,
            maxEntryBytes = 1500,
            maxTotalBytes = 10_000_000,
            maxTextChars = 100_000
        )
        assertNotNull(book)
        // The oversized chapter contributes its readable prefix instead of vanishing.
        assertEquals(2, book!!.sections.size)
        assertTrue(book.sections[0].text.contains("들어 있어요."))
        assertTrue(book.sections[1].text.contains("가가가"))
        assertTrue(book.truncated)
        assertTrue(book.sections.last().text.endsWith(SafeRead.TRUNCATION_NOTICE))
    }

    @Test
    fun oversizedMetadataEntryFailsSafely() {
        val f = writeEpub()
        assertNull(EpubReader.parse(f, maxEntryBytes = 32))
    }

    @Test
    fun cumulativeBudgetStopsReadingFurtherChapters() {
        val container = """<container><rootfile full-path="OEBPS/content.opf"/></container>"""
        val opf = """<package><metadata><dc:title>T</dc:title></metadata><manifest><item id="c1" href="ch1.xhtml"/><item id="c2" href="ch2.xhtml"/></manifest><spine><itemref idref="c1"/><itemref idref="c2"/></spine></package>"""
        val ch1 = "<html><body><p>AAAA</p></body></html>"
        val ch2 = "<html><body><p>BBBB</p></body></html>"
        val f = writeEpub(
            container = container,
            opf = opf,
            chapters = listOf("OEBPS/ch1.xhtml" to ch1, "OEBPS/ch2.xhtml" to ch2)
        )
        val usedThroughFirst = container.toByteArray().size + opf.toByteArray().size + ch1.toByteArray().size
        val book = EpubReader.parse(
            f,
            maxEntryBytes = 1000,
            maxTotalBytes = (usedThroughFirst + 4).toLong(),
            maxTextChars = 1000
        )
        assertNotNull(book)
        assertEquals(1, book!!.sections.size)
        assertTrue(book.sections[0].text.contains("AAAA"))
        assertTrue(book.truncated)
        assertTrue(book.sections.last().text.endsWith(SafeRead.TRUNCATION_NOTICE))
    }

    @Test
    fun totalTextCharsIsCappedWithNotice() {
        val chapter = "<html><body><p>" + "나".repeat(300) + "</p></body></html>"
        val f = writeEpub(
            chapters = listOf("OEBPS/ch1.xhtml" to chapter)
        )
        val book = EpubReader.parse(
            f,
            maxEntryBytes = 10_000,
            maxTotalBytes = 1_000_000,
            maxTextChars = 10
        )
        assertNotNull(book)
        assertEquals(1, book!!.sections.size)
        assertTrue(book.truncated)
        val text = book.sections[0].text
        assertTrue(text.startsWith("나".repeat(10)))
        assertTrue(text.endsWith(SafeRead.TRUNCATION_NOTICE))
        assertTrue(text.length < 300)
    }

    @Test
    fun extractTextSkipsScriptAndStyleAndSeparatesTableCells() {
        val chapter = """<html><head><style>.x { color: red; }</style></head><body>
            <script>var secret = 1;</script><p>본문</p>
            <table><tr><td>이름</td><td>값</td></tr></table></body></html>"""
        val f = writeEpub(chapters = listOf("OEBPS/ch1.xhtml" to chapter))
        val book = EpubReader.parse(f)
        assertNotNull(book)
        val text = book!!.sections[0].text
        assertTrue(text.contains("본문"))
        assertTrue(!text.contains("color"))
        assertTrue(!text.contains("secret"))
        assertTrue(text.contains("이름\t값"))
    }

    private fun blocksOf(section: EpubReader.Section): List<EpubReader.Block> = section.blocks

    @Test
    fun inlineImageKeepsOrderBetweenTextBlocks() {
        val chapter = """<html><body><h1>그림 챕터</h1><p>그림 앞 문장.</p>
            <img src="../images/pic1.jpg" alt="첫 그림"/><p>그림 뒤 문장.</p></body></html>"""
        val f = singleChapterEpub(
            "OEBPS/text/ch1.xhtml",
            chapter,
            listOf("OEBPS/images/pic1.jpg" to byteArrayOf(1, 2, 3, 4))
        )
        val book = EpubReader.parse(f)
        assertNotNull(book)
        val section = book!!.sections.single()
        val blocks = blocksOf(section)
        assertEquals(3, blocks.size)
        assertTrue((blocks[0] as EpubReader.Block.Text).value.contains("그림 앞 문장."))
        val image = blocks[1] as EpubReader.Block.Image
        assertEquals("OEBPS/images/pic1.jpg", image.entryPath)
        assertEquals("첫 그림", image.alt)
        assertTrue((blocks[2] as EpubReader.Block.Text).value.contains("그림 뒤 문장."))
        // Plain-text fallback still carries both text runs, and never the image path.
        assertTrue(section.text.contains("그림 앞 문장."))
        assertTrue(section.text.contains("그림 뒤 문장."))
        assertFalse(section.text.contains("pic1.jpg"))
    }

    @Test
    fun svgImageSupportsXlinkHrefAndPlainHref() {
        val chapter = """<html><body>
            <div><svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" viewBox="0 0 600 800">
            <image xlink:href="../images/cover.png" width="600" height="800"/></svg></div>
            <div><svg xmlns="http://www.w3.org/2000/svg"><image href="../images/page2.png"/></svg></div>
            <p>그림 아래 글.</p></body></html>"""
        val f = singleChapterEpub(
            "OEBPS/text/ch1.xhtml",
            chapter,
            listOf(
                "OEBPS/images/cover.png" to byteArrayOf(1),
                "OEBPS/images/page2.png" to byteArrayOf(2)
            )
        )
        val book = EpubReader.parse(f)
        assertNotNull(book)
        val blocks = blocksOf(book!!.sections.single())
        val images = blocks.filterIsInstance<EpubReader.Block.Image>()
        assertEquals(listOf("OEBPS/images/cover.png", "OEBPS/images/page2.png"), images.map { it.entryPath })
        assertTrue((blocks.last() as EpubReader.Block.Text).value.contains("그림 아래 글."))
    }

    @Test
    fun imageOnlyCoverChapterIsKept() {
        val cover = """<html><head><title>표지</title></head><body>
            <div><img src="cover.jpg"/></div></body></html>"""
        val textChapter = "<html><body><h1>본문</h1><p>첫 문단.</p></body></html>"
        val f = writeEpub(
            opf = opf("그림 책", listOf("cover.xhtml", "ch1.xhtml")),
            chapters = listOf(
                "OEBPS/cover.xhtml" to cover,
                "OEBPS/ch1.xhtml" to textChapter
            ),
            binaries = listOf("OEBPS/cover.jpg" to byteArrayOf(9, 8, 7))
        )
        val book = EpubReader.parse(f)
        assertNotNull(book)
        assertEquals(2, book!!.sections.size)
        val coverSection = book.sections[0]
        assertEquals("표지", coverSection.title)
        assertEquals("", coverSection.text)
        assertEquals(1, coverSection.blocks.size)
        val image = coverSection.blocks[0] as EpubReader.Block.Image
        assertEquals("OEBPS/cover.jpg", image.entryPath)
        assertTrue(book.sections[1].text.contains("첫 문단."))
        assertFalse(book.truncated)
    }

    @Test
    fun relativePathIsDecodedAndNormalized() {
        val chapter = """<html><body><p>그림</p>
            <img src="../images/a%20b.jpg"/><img src="../images/c+d.jpg"/></body></html>"""
        val f = singleChapterEpub(
            "OEBPS/text/ch1.xhtml",
            chapter,
            listOf(
                "OEBPS/images/a b.jpg" to byteArrayOf(1),
                "OEBPS/images/c+d.jpg" to byteArrayOf(2)
            )
        )
        val book = EpubReader.parse(f)
        assertNotNull(book)
        val images = blocksOf(book!!.sections.single()).filterIsInstance<EpubReader.Block.Image>()
        assertEquals(listOf("OEBPS/images/a b.jpg", "OEBPS/images/c+d.jpg"), images.map { it.entryPath })
        // Helper-level checks: `+` is literal and `..` resolves against the chapter directory.
        assertEquals("OEBPS/images/a b.jpg", EpubReader.resolveImagePath("OEBPS/text", "../images/a%20b.jpg"))
        assertEquals("OEBPS/images/c+d.jpg", EpubReader.resolveImagePath("OEBPS/text", "../images/c+d.jpg"))
    }

    @Test
    fun pathTraversalOutOfArchiveRootIsBlocked() {
        val chapter = """<html><body><p>탐색</p>
            <img src="../../../secret.jpg"/>
            <img src="%2e%2e/%2e%2e/%2e%2e/secret.jpg"/>
            <img src="../images/ok.jpg"/></body></html>"""
        val f = singleChapterEpub(
            "OEBPS/text/ch1.xhtml",
            chapter,
            listOf(
                "secret.jpg" to byteArrayOf(6),
                "OEBPS/images/ok.jpg" to byteArrayOf(7)
            )
        )
        val book = EpubReader.parse(f)
        assertNotNull(book)
        val images = blocksOf(book!!.sections.single()).filterIsInstance<EpubReader.Block.Image>()
        assertEquals(listOf("OEBPS/images/ok.jpg"), images.map { it.entryPath })
        assertNull(EpubReader.resolveImagePath("OEBPS/text", "../../../secret.jpg"))
        assertNull(EpubReader.resolveImagePath("OEBPS/text", "%2e%2e/%2e%2e/%2e%2e/secret.jpg"))
    }

    @Test
    fun externalAndDataUrisAreIgnored() {
        val chapter = """<html><body>
            <img src="http://example.com/a.jpg"/>
            <img src="https://cdn.example.com/b.png"/>
            <img src="data:image/png;base64,iVBORw0KGgo="/>
            <p>본문만 남아요.</p></body></html>"""
        val f = singleChapterEpub("OEBPS/text/ch1.xhtml", chapter)
        val book = EpubReader.parse(f)
        assertNotNull(book)
        val blocks = blocksOf(book!!.sections.single())
        assertTrue(blocks.none { it is EpubReader.Block.Image })
        assertTrue(blocks.single() is EpubReader.Block.Text)
        assertTrue(book.sections.single().text.contains("본문만 남아요."))
        assertNull(EpubReader.resolveImagePath("OEBPS/text", "http://example.com/a.jpg"))
        assertNull(EpubReader.resolveImagePath("OEBPS/text", "https://cdn.example.com/b.png"))
        assertNull(EpubReader.resolveImagePath("OEBPS/text", "data:image/png;base64,iVBORw0KGgo="))
    }

    @Test
    fun missingImageEntryIsDroppedWithoutLosingText() {
        val chapter = """<html><body><p>앞 글.</p><img src="../images/none.jpg"/><p>뒤 글.</p></body></html>"""
        val f = singleChapterEpub("OEBPS/text/ch1.xhtml", chapter)
        val book = EpubReader.parse(f)
        assertNotNull(book)
        val blocks = blocksOf(book!!.sections.single())
        assertTrue(blocks.none { it is EpubReader.Block.Image })
        assertTrue(blocks.filterIsInstance<EpubReader.Block.Text>().joinToString(" ") { it.value }
            .let { it.contains("앞 글.") && it.contains("뒤 글.") })
    }

    @Test
    fun readImageBytesEnforcesCapAndFindsEntryCaseInsensitively() {
        val payload = ByteArray(10) { it.toByte() }
        val f = singleChapterEpub(
            "OEBPS/text/ch1.xhtml",
            "<html><body><p>본문</p></body></html>",
            listOf("OEBPS/images/pic.jpg" to payload)
        )
        assertArrayEquals(payload, EpubReader.readImageBytes(f, "OEBPS/images/pic.jpg"))
        // Larger than the caller's cap → rejected outright (zip-bomb guard).
        assertNull(EpubReader.readImageBytes(f, "OEBPS/images/pic.jpg", maxBytes = 4))
        // Exactly at the cap is fine.
        assertArrayEquals(payload, EpubReader.readImageBytes(f, "OEBPS/images/pic.jpg", maxBytes = 10))
        // Case-insensitive fallback when the archive stores a different case.
        assertArrayEquals(payload, EpubReader.readImageBytes(f, "oebps/IMAGES/PIC.JPG"))
        assertNull(EpubReader.readImageBytes(f, "OEBPS/images/none.jpg"))
        val batch = EpubReader.readImages(f, listOf("OEBPS/images/pic.jpg", "OEBPS/images/none.jpg"))
        assertEquals(1, batch.size)
        assertArrayEquals(payload, batch["OEBPS/images/pic.jpg"])
    }

    @Test
    fun readImagesInBatchEnforcesCapPerEntry() {
        val big = ByteArray(100) { 1 }
        val small = ByteArray(5) { 2 }
        val f = singleChapterEpub(
            "OEBPS/text/ch1.xhtml",
            "<html><body><p>본문</p></body></html>",
            listOf(
                "OEBPS/images/big.jpg" to big,
                "OEBPS/images/small.jpg" to small
            )
        )
        val batch = EpubReader.readImages(
            f,
            listOf("OEBPS/images/big.jpg", "OEBPS/images/small.jpg"),
            maxBytes = 16
        )
        assertEquals(listOf("OEBPS/images/small.jpg"), batch.keys.toList())
        assertArrayEquals(small, batch["OEBPS/images/small.jpg"])
    }

    @Test
    fun textTruncationOnImageChapterStillEndsWithNotice() {
        val chapter = "<html><body><p>" + "나".repeat(300) + "</p><img src=\"../images/pic.jpg\"/></body></html>"
        val f = singleChapterEpub(
            "OEBPS/text/ch1.xhtml",
            chapter,
            listOf("OEBPS/images/pic.jpg" to byteArrayOf(1))
        )
        val book = EpubReader.parse(f, maxEntryBytes = 20_000, maxTotalBytes = 1_000_000, maxTextChars = 10)
        assertNotNull(book)
        val section = book!!.sections.single()
        assertTrue(book.truncated)
        assertTrue(section.text.startsWith("나".repeat(10)))
        assertTrue(section.text.endsWith(SafeRead.TRUNCATION_NOTICE))
        // Blocks stay consistent with the truncated text.
        val textBlocks = section.blocks.filterIsInstance<EpubReader.Block.Text>()
        assertTrue(textBlocks.joinToString("\n") { it.value } == section.text)
    }

    @Test
    fun readImagesEnforcesTotalCap() {
        val a = ByteArray(10) { 1 }
        val b = ByteArray(10) { 2 }
        val f = singleChapterEpub(
            "OEBPS/text/ch1.xhtml",
            "<html><body><p>본문</p></body></html>",
            listOf("OEBPS/images/a.jpg" to a, "OEBPS/images/b.jpg" to b)
        )
        val batch = EpubReader.readImages(
            f,
            listOf("OEBPS/images/a.jpg", "OEBPS/images/b.jpg"),
            maxBytes = 16,
            maxTotalBytes = 15
        )
        assertEquals(listOf("OEBPS/images/a.jpg"), batch.keys.toList())
        assertTrue(batch.values.sumOf { it.size } <= 15)
    }

    @Test
    fun imageBlocksAreCappedPerChapter() {
        val imgs = (1..EpubReader.MAX_IMAGE_BLOCKS + 10)
            .joinToString("") { "<img src=\"../images/pic$it.jpg\"/>" }
        val f = singleChapterEpub(
            "OEBPS/text/ch1.xhtml",
            "<html><body><p>본문</p>$imgs</body></html>",
            (1..EpubReader.MAX_IMAGE_BLOCKS + 10)
                .map { "OEBPS/images/pic$it.jpg" to byteArrayOf(1) }
        )
        val book = EpubReader.parse(f)
        assertNotNull(book)
        val images = book!!.sections.single().blocks
            .filterIsInstance<EpubReader.Block.Image>()
        assertEquals(EpubReader.MAX_IMAGE_BLOCKS, images.size)
    }

    @Test
    fun tinyParagraphFloodIsCappedInBlocks() {
        val body = org.jsoup.Jsoup.parse(
            "<html><body>" + "<p>x</p>".repeat(EpubReader.MAX_BLOCKS_PER_SECTION + 500) + "</body></html>"
        ).body()
        val blocks = EpubReader.extractBlocks(body, "")
        assertTrue(blocks.size <= EpubReader.MAX_BLOCKS_PER_SECTION)
    }

    @Test
    fun deepNestingDoesNotOverflow() {
        val html = "<html><body>" + "<div>".repeat(500) + "깊은 본문" + "</div>".repeat(500) + "</body></html>"
        val body = org.jsoup.Jsoup.parse(html).body()
        // Depth-capped walk returns instead of recursing without bound.
        EpubReader.extractBlocks(body, "")
    }
}
