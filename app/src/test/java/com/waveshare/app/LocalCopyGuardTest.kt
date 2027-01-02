package com.waveshare.app

import com.waveshare.app.util.LocalCopyGuard
import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LocalCopyGuardTest {

    private fun tempDir(): File = Files.createTempDirectory("waveshare-copyguard-").toFile()

    private fun write(file: File, text: String): File {
        file.parentFile?.mkdirs()
        file.writeText(text)
        return file
    }

    // ---- Overlap checks (paste must refuse before any overwrite delete) ----

    @Test
    fun samePathOverlaps() {
        val dir = tempDir()
        val file = write(File(dir, "a.txt"), "data")
        assertTrue(LocalCopyGuard.overlaps(file, File(dir, "a.txt")))
        assertTrue(LocalCopyGuard.overlaps(dir, dir))
    }

    @Test
    fun targetInsideSourceOverlaps() {
        val dir = tempDir()
        val source = File(dir, "folder").apply { mkdirs() }
        assertTrue(LocalCopyGuard.overlaps(source, File(source, "copy")))
        assertTrue(LocalCopyGuard.isSameOrInside(source, File(source, "sub/file.txt")))
    }

    @Test
    fun sourceInsideTargetOverlaps() {
        val dir = tempDir()
        // Overwriting "folder" would recursively delete the source living inside it.
        val target = File(dir, "folder").apply { mkdirs() }
        val source = File(target, "inner").apply { mkdirs() }
        assertTrue(LocalCopyGuard.overlaps(source, target))
    }

    @Test
    fun rootContainsEverything() {
        assertTrue(LocalCopyGuard.isSameOrInside(File("/"), File("/storage/emulated/0")))
        assertTrue(LocalCopyGuard.overlaps(File("/storage"), File("/")))
    }

    @Test
    fun siblingWithSharedPrefixDoesNotOverlap() {
        val dir = tempDir()
        val source = File(dir, "foo").apply { mkdirs() }
        val target = File(dir, "foo2").apply { mkdirs() }
        assertFalse(LocalCopyGuard.overlaps(source, target))
        assertFalse(LocalCopyGuard.isSameOrInside(source, File(dir, "foo2/file.txt")))
    }

    @Test
    fun symlinkToSameFolderOverlaps() {
        val dir = tempDir()
        val real = File(dir, "real").apply { mkdirs() }
        val link = File(dir, "link")
        val created = runCatching {
            Files.createSymbolicLink(link.toPath(), real.toPath())
        }.isSuccess
        assumeTrue(created)
        // A plain absolutePath comparison would miss this; canonical paths must not.
        assertTrue(LocalCopyGuard.overlaps(File(real, "a.txt"), File(link, "a.txt")))
        assertTrue(LocalCopyGuard.overlaps(real, File(link, "copy")))
    }

    @Test
    fun hardLinkToSourceOverlaps() {
        val dir = tempDir()
        val source = write(File(dir, "a.txt"), "data")
        val link = File(dir, "b.txt")
        val created = runCatching {
            Files.createLink(link.toPath(), source.toPath())
        }.isSuccess
        assumeTrue(created)
        assertTrue(LocalCopyGuard.overlaps(source, link))
        assertFalse(LocalCopyGuard.copyLocal(source, link))
        assertEquals("data", source.readText())
    }

    // ---- Verified local copy ----

    @Test
    fun copyFileVerifiesBytes() {
        val dir = tempDir()
        val source = write(File(dir, "src.bin"), "hello waveshare")
        val target = File(dir, "dst.bin")
        assertTrue(LocalCopyGuard.copyLocal(source, target))
        assertEquals("hello waveshare", target.readText())
        assertTrue(LocalCopyGuard.verifyCopy(source, target))
    }

    @Test
    fun copyTreeKeepsStructureCountsAndEmptyFolders() {
        val dir = tempDir()
        val source = File(dir, "src")
        write(File(source, "a.txt"), "aaa")
        write(File(source, "sub/b.txt"), "bbbbb")
        File(source, "empty").mkdirs()
        val target = File(dir, "dst")
        assertTrue(LocalCopyGuard.copyLocal(source, target))
        assertEquals(
            LocalCopyGuard.TreeStats(fileCount = 2, dirCount = 3, totalBytes = 8L),
            LocalCopyGuard.treeStats(target)
        )
        assertTrue(File(target, "empty").isDirectory)
        assertTrue(LocalCopyGuard.verifyCopy(source, target))
    }

    @Test
    fun copyOntoItselfIsRefusedAndSourceIntact() {
        val dir = tempDir()
        val source = write(File(dir, "a.txt"), "original")
        assertFalse(LocalCopyGuard.copyLocal(source, File(dir, "a.txt")))
        assertEquals("original", source.readText())
    }

    @Test
    fun copyIntoOwnSubfolderIsRefused() {
        val dir = tempDir()
        val source = File(dir, "folder")
        write(File(source, "a.txt"), "data")
        assertFalse(LocalCopyGuard.copyLocal(source, File(source, "copy")))
        assertEquals("data", File(source, "a.txt").readText())
        assertFalse(File(source, "copy").exists())
    }

    @Test
    fun copyOntoAncestorIsRefusedAndSourceIntact() {
        val dir = tempDir()
        val ancestor = File(dir, "folder")
        val source = File(ancestor, "inner")
        write(File(source, "a.txt"), "data")
        assertFalse(LocalCopyGuard.copyLocal(source, ancestor))
        assertEquals("data", File(source, "a.txt").readText())
    }

    @Test
    fun copyFailsWhenTargetFolderCannotBeCreated() {
        val dir = tempDir()
        val source = File(dir, "src")
        write(File(source, "a.txt"), "data")
        // The target's parent is a regular file, so mkdirs() cannot succeed.
        val blocker = write(File(dir, "blocker"), "x")
        assertFalse(LocalCopyGuard.copyLocal(source, File(blocker, "dst")))
    }

    @Test
    fun copyFolderOntoExistingFileFails() {
        val dir = tempDir()
        val source = File(dir, "src").apply { mkdirs() }
        val target = write(File(dir, "dst"), "i am a file")
        assertFalse(LocalCopyGuard.copyLocal(source, target))
        assertEquals("i am a file", target.readText())
    }

    @Test
    fun unreadableFolderCopyFailsInsteadOfCopyingNothing() {
        val dir = tempDir()
        val source = File(dir, "src")
        write(File(source, "a.txt"), "data")
        source.setReadable(false, false)
        try {
            // Root (and some CI setups) can still list it; only assert when listing fails.
            assumeTrue(source.listFiles() == null)
            assertNull(LocalCopyGuard.treeStats(source))
            assertFalse(LocalCopyGuard.copyLocal(source, File(dir, "dst")))
        } finally {
            source.setReadable(true, false)
        }
    }

    @Test
    fun verifyCopyRejectsMissingExtraAndResizedFiles() {
        val dir = tempDir()
        val source = File(dir, "src")
        write(File(source, "a.txt"), "aaa")
        write(File(source, "b.txt"), "bb")
        val target = File(dir, "dst")
        assertTrue(LocalCopyGuard.copyLocal(source, target))

        File(target, "b.txt").delete()
        assertFalse(LocalCopyGuard.verifyCopy(source, target))

        write(File(target, "b.txt"), "bb")
        write(File(target, "extra.txt"), "x")
        assertFalse(LocalCopyGuard.verifyCopy(source, target))

        File(target, "extra.txt").delete()
        write(File(target, "a.txt"), "aaaa")
        assertFalse(LocalCopyGuard.verifyCopy(source, target))
    }

    @Test
    fun treeStatsOfMissingPathIsNull() {
        val dir = tempDir()
        assertNull(LocalCopyGuard.treeStats(File(dir, "nope")))
        assertFalse(LocalCopyGuard.copyLocal(File(dir, "nope"), File(dir, "dst")))
    }

    // ---- SAF document-id mapping / overlap ----

    @Test
    fun safPrimaryIdMapsUnderExternalStorage() {
        val root = File("/storage/emulated/0")
        assertEquals(
            File(root, "Download/a.txt"),
            LocalCopyGuard.safDocumentIdToLocalFile("primary:Download/a.txt", root)
        )
        assertEquals(root, LocalCopyGuard.safDocumentIdToLocalFile("primary:", root))
    }

    @Test
    fun safVolumeAndRawIdsMapToLocalPaths() {
        val root = File("/storage/emulated/0")
        assertEquals(
            File("/storage/1234-ABCD/Movies/a.mp4"),
            LocalCopyGuard.safDocumentIdToLocalFile("1234-ABCD:Movies/a.mp4", root)
        )
        assertEquals(
            File("/storage/emulated/0/Download/a.txt"),
            LocalCopyGuard.safDocumentIdToLocalFile("raw:/storage/emulated/0/Download/a.txt", root)
        )
    }

    @Test
    fun unknownSafIdsDoNotMap() {
        val root = File("/storage/emulated/0")
        assertNull(LocalCopyGuard.safDocumentIdToLocalFile("msf:12345", root))
        assertNull(LocalCopyGuard.safDocumentIdToLocalFile("home:Documents/a.txt", root))
        assertNull(LocalCopyGuard.safDocumentIdToLocalFile(null, root))
        assertNull(LocalCopyGuard.safDocumentIdToLocalFile("", root))
    }

    @Test
    fun safTargetIdAndOverlapRules() {
        assertEquals(
            "primary:Download/a.txt",
            LocalCopyGuard.safTargetDocumentId("primary:Download", "a.txt")
        )
        assertNull(LocalCopyGuard.safTargetDocumentId(null, "a.txt"))
        assertNull(LocalCopyGuard.safTargetDocumentId("primary:Download", "sub/a.txt"))

        // Same document, target inside source, source inside target.
        assertTrue(
            LocalCopyGuard.documentIdsOverlap("primary:Download/a.txt", "primary:Download/a.txt")
        )
        assertTrue(
            LocalCopyGuard.documentIdsOverlap("primary:Download", "primary:Download/sub/a.txt")
        )
        assertTrue(
            LocalCopyGuard.documentIdsOverlap("primary:Download/sub/a.txt", "primary:Download")
        )
        // Sibling with a shared prefix and a different volume do not overlap.
        assertFalse(
            LocalCopyGuard.documentIdsOverlap("primary:Download", "primary:Download2/a.txt")
        )
        assertFalse(
            LocalCopyGuard.documentIdsOverlap("primary:Download/a.txt", "1234-ABCD:Download/a.txt")
        )
        assertFalse(LocalCopyGuard.documentIdsOverlap(null, "primary:Download"))
    }

    // ---- Trash ids ----

    @Test
    fun newUniqueIdRegeneratesOnCollision() {
        val candidates = ArrayDeque(listOf("taken", "also-taken", "free"))
        val id = LocalCopyGuard.newUniqueId(
            exists = { it != "free" },
            generate = { candidates.removeFirst() }
        )
        assertEquals("free", id)
    }

    @Test
    fun newUniqueIdDefaultsToUuid() {
        val id = LocalCopyGuard.newUniqueId(exists = { false })
        // Parses as a UUID (throws otherwise) and round-trips.
        assertEquals(id, UUID.fromString(id).toString())
    }

    // ---- Atomic destination reservation ----

    @Test
    fun reserveUniqueFileCreatesPlaceholderAndSkipsTakenNames() {
        val dir = Files.createTempDirectory("waveshare-reserve-").toFile()
        try {
            val first = LocalCopyGuard.reserveUniqueFile(dir, "a.txt")
            assertEquals("a.txt", first?.name)
            assertTrue(first!!.exists())
            // A concurrent commit of the same name gets the next name, never the
            // placeholder the first session reserved.
            val second = LocalCopyGuard.reserveUniqueFile(dir, "a.txt")
            assertEquals("a (1).txt", second?.name)
            val third = LocalCopyGuard.reserveUniqueFile(dir, "a.txt")
            assertEquals("a (2).txt", third?.name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun reserveUniqueFileReturnsNullWhenNamesExhausted() {
        val dir = Files.createTempDirectory("waveshare-reserve-full-").toFile()
        try {
            File(dir, "a.txt").createNewFile()
            for (i in 1 until 999) File(dir, "a ($i).txt").createNewFile()
            // Never hands back an existing file to overwrite.
            assertNull(LocalCopyGuard.reserveUniqueFile(dir, "a.txt"))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- Recursive copy budget ----

    @Test
    fun copyBudgetBoundsDepthAndItems() {
        val budget = LocalCopyGuard.CopyBudget(maxItems = 3, maxDepth = 2)
        assertTrue(budget.tryEnter(0))
        assertTrue(budget.tryEnter(2))
        assertFalse(budget.tryEnter(3)) // too deep
        assertTrue(budget.tryEnter(1))
        assertFalse(budget.tryEnter(1)) // item budget exhausted
    }
}
