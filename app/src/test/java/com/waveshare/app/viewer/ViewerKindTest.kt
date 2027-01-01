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
    fun extensionOfHandlesDotsAndCase() {
        assertEquals("jpg", ViewerKind.extensionOf("A.JPG"))
        assertEquals("", ViewerKind.extensionOf("noext"))
        assertEquals("", ViewerKind.extensionOf(".hidden"))
        assertEquals("tar", ViewerKind.extensionOf("a.b.tar"))
    }
}
