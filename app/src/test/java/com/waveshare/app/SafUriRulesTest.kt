package com.waveshare.app

import com.waveshare.app.util.SafUriRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafUriRulesTest {

    private val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ADownload"
    private val treeDownloadUri =
        "content://com.android.externalstorage.documents/tree/primary%3ADownload/document/primary%3ADownload"
    private val treeFolderAUri =
        "content://com.android.externalstorage.documents/tree/primary%3ADownload/document/primary%3ADownload%2FA"
    private val treeFolderAChildUri =
        "content://com.android.externalstorage.documents/tree/primary%3ADownload/document/primary%3ADownload%2FA%2FSub"
    private val singleDocUri =
        "content://com.android.externalstorage.documents/document/primary%3ADownload%2Ffile.txt"
    private val mediaStoreUri = "content://media/external/images/media/123"
    private val fileProviderUri = "content://com.waveshare.app.fileprovider/files/Download/a.txt"
    private val localFileUri = "file:///storage/emulated/0/Download/a.txt"

    @Test
    fun treeUriIsRecognized() {
        assertTrue(SafUriRules.isTreeUri(treeUri))
        assertTrue(SafUriRules.isTreeBacked(treeUri))
        assertTrue(SafUriRules.isDocumentUri(treeUri))
        assertEquals("primary:Download", SafUriRules.treeIdOf(treeUri))
        // A tree root is itself a document: its document id is the tree id.
        assertEquals("primary:Download", SafUriRules.documentIdOf(treeUri))
    }

    @Test
    fun treeDocumentUriIsTreeBacked() {
        // This is the URI DocumentFile.listFiles() hands out for every child of a picked folder.
        assertTrue(SafUriRules.isTreeDocumentUri(treeFolderAUri))
        assertTrue(SafUriRules.isTreeBacked(treeFolderAUri))
        assertTrue(SafUriRules.isDocumentUri(treeFolderAUri))
        assertFalse(SafUriRules.isTreeUri(treeFolderAUri))
        assertEquals("primary:Download/A", SafUriRules.documentIdOf(treeFolderAUri))
        assertEquals("primary:Download", SafUriRules.treeIdOf(treeFolderAUri))
    }

    @Test
    fun deeplyNestedTreeDocumentIdIsDecodedAsOneId() {
        val uri = "content://com.android.externalstorage.documents/tree/primary%3ADownload/" +
            "document/primary%3ADownload%2FA%2FB%2FC"
        assertTrue(SafUriRules.isTreeDocumentUri(uri))
        assertEquals("primary:Download/A/B/C", SafUriRules.documentIdOf(uri))
    }

    @Test
    fun singleDocumentUriIsNotTreeBacked() {
        assertTrue(SafUriRules.isSingleDocumentUri(singleDocUri))
        assertTrue(SafUriRules.isDocumentUri(singleDocUri))
        assertFalse(SafUriRules.isTreeBacked(singleDocUri))
        assertEquals("primary:Download/file.txt", SafUriRules.documentIdOf(singleDocUri))
        assertNull(SafUriRules.treeIdOf(singleDocUri))
    }

    @Test
    fun nonSafContentUrisAreNotDocuments() {
        // MediaStore rows and FileProvider URIs go through ContentResolver, never DocumentFile.
        for (uri in listOf(mediaStoreUri, fileProviderUri, localFileUri)) {
            assertFalse(uri, SafUriRules.isDocumentUri(uri))
            assertFalse(uri, SafUriRules.isTreeBacked(uri))
            assertFalse(uri, SafUriRules.isTreeUri(uri))
            assertFalse(uri, SafUriRules.isTreeDocumentUri(uri))
            assertFalse(uri, SafUriRules.isSingleDocumentUri(uri))
            assertNull(uri, SafUriRules.documentIdOf(uri))
        }
        assertFalse(SafUriRules.isDocumentUri(null))
        assertFalse(SafUriRules.isDocumentUri(""))
        assertFalse(SafUriRules.isDocumentUri("not a uri"))
    }

    @Test
    fun plusSignInDocumentIdStaysLiteral() {
        val uri = "content://provider.example/tree/root/document/root%2FR%2BB.mp3"
        assertEquals("root/R+B.mp3", SafUriRules.documentIdOf(uri))
    }

    @Test
    fun sameOrDescendantIdUsesPathBoundaries() {
        assertTrue(SafUriRules.isSameOrDescendantId("primary:Download/A", "primary:Download/A"))
        assertTrue(SafUriRules.isSameOrDescendantId("primary:Download/A", "primary:Download/A/Sub"))
        assertTrue(SafUriRules.isSameOrDescendantId("primary:Download/A/", "primary:Download/A/Sub"))
        assertTrue(SafUriRules.isSameOrDescendantId("primary:Download", "primary:Download/A/B"))
        // Boundary aware: a sibling whose name only starts with the same characters is not inside.
        assertFalse(SafUriRules.isSameOrDescendantId("primary:Download/A", "primary:Download/AB"))
        assertFalse(SafUriRules.isSameOrDescendantId("primary:Download/A", "primary:Download/Archive"))
        // The parent is not a descendant of its child.
        assertFalse(SafUriRules.isSameOrDescendantId("primary:Download/A/Sub", "primary:Download/A"))
        assertFalse(SafUriRules.isSameOrDescendantId(null, "primary:Download/A"))
        assertFalse(SafUriRules.isSameOrDescendantId("primary:Download/A", null))
        assertFalse(SafUriRules.isSameOrDescendantId("", "primary:Download/A"))
    }

    @Test
    fun pasteGuardBlocksFolderIntoItselfAndDescendants() {
        val sourceIsDir = true
        // Folder A pasted into A itself (same tree document URI).
        assertTrue(SafUriRules.wouldCopyFolderIntoItself(treeFolderAUri, sourceIsDir, treeFolderAUri))
        // Folder A pasted into A/Sub (a descendant shown as another tree document URI).
        assertTrue(SafUriRules.wouldCopyFolderIntoItself(treeFolderAUri, sourceIsDir, treeFolderAChildUri))
        // Folder A pasted into the tree root it lives in: allowed (root is the parent, not inside A).
        assertFalse(SafUriRules.wouldCopyFolderIntoItself(treeFolderAUri, sourceIsDir, treeDownloadUri))
        // Sibling folder: allowed.
        val siblingUri =
            "content://com.android.externalstorage.documents/tree/primary%3ADownload/document/primary%3ADownload%2FAB"
        assertFalse(SafUriRules.wouldCopyFolderIntoItself(treeFolderAUri, sourceIsDir, siblingUri))
        // The tree root pasted into one of its own children: blocked.
        assertTrue(SafUriRules.wouldCopyFolderIntoItself(treeDownloadUri, sourceIsDir, treeFolderAChildUri))
    }

    @Test
    fun pasteGuardNeverBlocksFilesOrNonSafSources() {
        // A file cannot contain the destination.
        assertFalse(SafUriRules.wouldCopyFolderIntoItself(singleDocUri, false, singleDocUri))
        assertFalse(SafUriRules.wouldCopyFolderIntoItself(treeFolderAUri, false, treeFolderAChildUri))
        // Local file:// and MediaStore sources are not comparable SAF document ids.
        assertFalse(SafUriRules.wouldCopyFolderIntoItself(localFileUri, true, treeFolderAUri))
        assertFalse(SafUriRules.wouldCopyFolderIntoItself(mediaStoreUri, true, treeFolderAUri))
        // A single-document URI that points at the very same folder is the same document id.
        assertTrue(
            SafUriRules.wouldCopyFolderIntoItself(
                "content://com.android.externalstorage.documents/document/primary%3ADownload%2FA",
                true,
                treeFolderAUri
            )
        )
    }
}
