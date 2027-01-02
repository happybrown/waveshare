package com.waveshare.app.viewer

import org.junit.Assert.assertEquals
import org.junit.Test

class ViewerKindTest {

    @Test
    fun routesImagesByMimeAndExtension() {
        assertEquals(ViewerKind.Kind.IMAGE, ViewerKind.kindOf("a.jpg", null))
        assertEquals(ViewerKind.Kind.IMAGE, ViewerKind.kindOf("photo.HEIC", "application/octet-stream"))
        assertEquals(ViewerKind.Kind.IMAGE, ViewerKind.kindOf("logo.svg", null))
        assertEquals(ViewerKind.Kind.IMAGE, ViewerKind.kindOf("noext", "image/png"))
    }

    @Test
    fun routesTextLikeFiles() {
        assertEquals(ViewerKind.Kind.TEXT, ViewerKind.kindOf("note.md", null))
        assertEquals(ViewerKind.Kind.TEXT, ViewerKind.kindOf("data.csv", null))
        assertEquals(ViewerKind.Kind.TEXT, ViewerKind.kindOf("Main.kt", null))
        assertEquals(ViewerKind.Kind.TEXT, ViewerKind.kindOf("readme", "text/plain"))
    }

    @Test
    fun routesDocumentsAndMedia() {
        assertEquals(ViewerKind.Kind.PDF, ViewerKind.kindOf("a.pdf", null))
        assertEquals(ViewerKind.Kind.EPUB, ViewerKind.kindOf("book.epub", null))
        assertEquals(ViewerKind.Kind.OFFICE, ViewerKind.kindOf("plan.xlsx", null))
        assertEquals(ViewerKind.Kind.FONT, ViewerKind.kindOf("font.ttf", null))
        assertEquals(ViewerKind.Kind.APK, ViewerKind.kindOf("app.apk", null))
        assertEquals(ViewerKind.Kind.VIDEO, ViewerKind.kindOf("clip.mp4", null))
        assertEquals(ViewerKind.Kind.AUDIO, ViewerKind.kindOf("song.mp3", null))
    }

    @Test
    fun unknownBinaryFallsBackToHexAndOfficeFormatsStayOut() {
        assertEquals(ViewerKind.Kind.HEX, ViewerKind.kindOf("blob.bin", null))
        assertEquals(ViewerKind.Kind.HEX, ViewerKind.kindOf("noext", null))
        assertEquals(ViewerKind.Kind.NONE, ViewerKind.kindOf("report.hwp", null))
        assertEquals(ViewerKind.Kind.NONE, ViewerKind.kindOf("pack.zip", null))
    }

    @Test
    fun typescriptRoutesToTextWhileVideoMimeStaysVideo() {
        assertEquals(ViewerKind.Kind.TEXT, ViewerKind.kindOf("index.ts", null))
        assertEquals(ViewerKind.Kind.TEXT, ViewerKind.kindOf("types.ts", "text/plain"))
        assertEquals(ViewerKind.Kind.VIDEO, ViewerKind.kindOf("stream.ts", "video/mp2t"))
        assertEquals(ViewerKind.Kind.VIDEO, ViewerKind.kindOf("clip.mp4", null))
    }

    @Test
    fun archiveEntriesOnlyOpenFromZipBasedArchives() {
        assertEquals(true, ViewerKind.canViewArchiveEntry("a.jpg", null, "dir/a.jpg", "photos.zip"))
        assertEquals(true, ViewerKind.canViewArchiveEntry("a.jpg", null, "dir/a.jpg", "app.apk"))
        assertEquals(false, ViewerKind.canViewArchiveEntry("a.jpg", null, "dir/a.jpg", "photos.tar"))
        assertEquals(false, ViewerKind.canViewArchiveEntry("a.jpg", null, "dir/a.jpg", "photos.tar.gz"))
        assertEquals(false, ViewerKind.canViewArchiveEntry("a.jpg", null, "dir/a.jpg", "photo.jpg.gz"))
        assertEquals(true, ViewerKind.canViewArchiveEntry("a.jpg", null, null, null))
        assertEquals(false, ViewerKind.canViewArchiveEntry("a.7z", null, null, null))
        assertEquals(false, ViewerKind.canViewArchiveEntry("a.jpg", null, "x/a.jpg", null))
    }

    @Test
    fun extensionForMimeCoversAssociationTypes() {
        assertEquals("pdf", ViewerKind.extensionForMime("application/pdf"))
        assertEquals("epub", ViewerKind.extensionForMime("application/epub+zip"))
        assertEquals(
            "docx",
            ViewerKind.extensionForMime(
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            )
        )
        assertEquals(
            "xlsx",
            ViewerKind.extensionForMime(
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            )
        )
        assertEquals("apk", ViewerKind.extensionForMime("application/vnd.android.package-archive"))
        assertEquals("zip", ViewerKind.extensionForMime("application/zip"))
        assertEquals("ttf", ViewerKind.extensionForMime("font/ttf"))
        assertEquals("jpg", ViewerKind.extensionForMime("image/jpeg"))
        assertEquals("png", ViewerKind.extensionForMime("image/png"))
        assertEquals("svg", ViewerKind.extensionForMime("image/svg+xml"))
        assertEquals("txt", ViewerKind.extensionForMime("text/plain; charset=utf-8"))
        assertEquals("", ViewerKind.extensionForMime("application/octet-stream"))
        assertEquals("", ViewerKind.extensionForMime(null))
    }

    @Test
    fun resolveDisplayNamePrefersDisplayNameAndFillsExtension() {
        assertEquals(
            "photo.jpg",
            ViewerKind.resolveDisplayName("photo.jpg", "12345", "image/jpeg")
        )
        assertEquals(
            "12345.jpg",
            ViewerKind.resolveDisplayName(null, "12345", "image/jpeg")
        )
        assertEquals(
            "report.pdf",
            ViewerKind.resolveDisplayName("report", null, "application/pdf")
        )
        assertEquals(
            "file.epub",
            ViewerKind.resolveDisplayName(null, null, "application/epub+zip")
        )
        assertEquals("file", ViewerKind.resolveDisplayName("", "", null))
        // Peer-controlled names: path and bidi/control characters are stripped.
        assertEquals(
            "evil.pdf",
            ViewerKind.resolveDisplayName("../../evil.pdf", null, "application/pdf")
        )
        assertEquals(
            "ab.txt",
            ViewerKind.resolveDisplayName("a\u202Eb.txt", null, "text/plain")
        )
    }

    @Test
    fun archiveAssociationRoutesArchivesButNotZipBasedDocuments() {
        assertEquals(true, ViewerKind.isArchiveAssociation("pack.zip", "application/zip"))
        assertEquals(true, ViewerKind.isArchiveAssociation("pack", "application/zip"))
        assertEquals(true, ViewerKind.isArchiveAssociation("backup.tar.gz", null))
        assertEquals(true, ViewerKind.isArchiveAssociation("photo.jpg.gz", "application/gzip"))
        assertEquals(false, ViewerKind.isArchiveAssociation("app.apk", "application/vnd.android.package-archive"))
        assertEquals(false, ViewerKind.isArchiveAssociation("book.epub", "application/epub+zip"))
        assertEquals(
            false,
            ViewerKind.isArchiveAssociation(
                "plan.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            )
        )
        assertEquals(false, ViewerKind.isArchiveAssociation("photo.jpg", "image/jpeg"))
    }

    @Test
    fun extensionOfHandlesDotsAndCase() {
        assertEquals("jpg", ViewerKind.extensionOf("A.JPG"))
        assertEquals("", ViewerKind.extensionOf("noext"))
        assertEquals("", ViewerKind.extensionOf(".hidden"))
        assertEquals("tar", ViewerKind.extensionOf("a.b.tar"))
    }
}
