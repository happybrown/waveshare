package com.waveshare.app.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaOpenTargetTest {

    @Test
    fun roundTripsContentUriAndName() {
        val encoded = MediaOpenTarget.encode(
            uri = "content://com.android.externalstorage.documents/document/primary%3AMusic%2Fsong.mp3",
            name = "song.mp3"
        )
        val target = MediaOpenTarget.parse(encoded)!!
        assertEquals("content://com.android.externalstorage.documents/document/primary%3AMusic%2Fsong.mp3", target.uri)
        assertEquals("song.mp3", target.name)
        assertNull(target.zipEntry)
        assertNull(target.archiveUri)
        assertNull(target.filePath)
    }

    @Test
    fun keepsZipEntryArchiveAndFilePath() {
        val encoded = MediaOpenTarget.encode(
            uri = "content://archive/1",
            name = "track.flac",
            zipEntry = "music/track.flac",
            archiveUri = "content://archive/1",
            filePath = "/storage/emulated/0/Music/track.flac"
        )
        val target = MediaOpenTarget.parse(encoded)!!
        assertEquals("music/track.flac", target.zipEntry)
        assertEquals("content://archive/1", target.archiveUri)
        assertEquals("/storage/emulated/0/Music/track.flac", target.filePath)
    }

    @Test
    fun keepsNamesWithPipesAndSpaces() {
        val encoded = MediaOpenTarget.encode(uri = "file:///a.mp3", name = "01 | 인트로.mp3")
        assertEquals("01 | 인트로.mp3", MediaOpenTarget.parse(encoded)!!.name)
    }

    @Test
    fun rejectsMissingOrMalformedIds() {
        assertNull(MediaOpenTarget.parse(null))
        assertNull(MediaOpenTarget.parse(""))
        assertNull(MediaOpenTarget.parse("only-a-uri"))
        assertNull(MediaOpenTarget.parse("\u0001name-without-uri"))
    }
}