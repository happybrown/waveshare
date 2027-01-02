package com.waveshare.app

import com.waveshare.app.util.DirListingProblem
import com.waveshare.app.util.InternalStorage
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InternalStorageTest {

    private val root = File("/storage/emulated/0")

    // ---- Breadcrumb / parent navigation boundaries ----

    @Test
    fun rootIsItsOwnEmptyTrail() {
        assertEquals(emptyList<String>(), InternalStorage.relativeSegments(root, root))
    }

    @Test
    fun childFoldersBecomeBreadcrumbSegmentsBelowRoot() {
        assertEquals(
            listOf("Download"),
            InternalStorage.relativeSegments(root, File("/storage/emulated/0/Download"))
        )
        assertEquals(
            listOf("Download", "계약서", "2027"),
            InternalStorage.relativeSegments(root, File("/storage/emulated/0/Download/계약서/2027"))
        )
    }

    @Test
    fun pathsOutsideRootOrEscapingWithDotDotAreNotChildren() {
        assertNull(InternalStorage.relativeSegments(root, File("/storage/emulated/1/Download")))
        assertNull(InternalStorage.relativeSegments(root, File("/sdcard/Download")))
        assertNull(InternalStorage.relativeSegments(root, File("/storage/emulated/0/../1/Download")))
        // A sibling whose name merely starts with the root's name is not inside the root.
        assertNull(InternalStorage.relativeSegments(root, File("/storage/emulated/00/Download")))
        // Normalized traversal inside the root is still a child.
        assertEquals(
            listOf("DCIM"),
            InternalStorage.relativeSegments(root, File("/storage/emulated/0/Download/../DCIM"))
        )
    }

    @Test
    fun rootSeededCategories() {
        assertTrue(InternalStorage.isRootSeededCategory(InternalStorage.CATEGORY))
        assertTrue(InternalStorage.isRootSeededCategory("download"))
        assertFalse(InternalStorage.isRootSeededCategory("document"))
        assertFalse(InternalStorage.isRootSeededCategory("recent"))
    }

    // ---- Android 11+ restricted folders ----

    @Test
    fun androidDataAndObbAreRestrictedOnApi30AndAbove() {
        assertTrue(InternalStorage.isRestrictedDirectory(File("/storage/emulated/0/Android/data"), root, 30))
        assertTrue(InternalStorage.isRestrictedDirectory(File("/storage/emulated/0/Android/data/com.app/files"), root, 34))
        assertTrue(InternalStorage.isRestrictedDirectory(File("/storage/emulated/0/Android/obb"), root, 33))
        assertTrue(InternalStorage.isRestrictedDirectory(File("/storage/emulated/0/android/OBB"), root, 30))
    }

    @Test
    fun androidTreeIsNotRestrictedOnApi29OrOlder() {
        assertFalse(InternalStorage.isRestrictedDirectory(File("/storage/emulated/0/Android/data"), root, 29))
        assertFalse(InternalStorage.isRestrictedDirectory(File("/storage/emulated/0/Android/obb"), root, 22))
    }

    @Test
    fun otherFoldersStayReadable() {
        assertFalse(InternalStorage.isRestrictedDirectory(root, root, 35))
        assertFalse(InternalStorage.isRestrictedDirectory(File("/storage/emulated/0/Android"), root, 35))
        assertFalse(InternalStorage.isRestrictedDirectory(File("/storage/emulated/0/Android/media"), root, 35))
        assertFalse(InternalStorage.isRestrictedDirectory(File("/storage/emulated/0/Download/data"), root, 35))
        assertFalse(InternalStorage.isRestrictedDirectory(File("/storage/emulated/0/DCIM/obb"), root, 35))
    }

    // ---- Friendly failure classification ----

    @Test
    fun restrictedFolderReportsRestrictedEvenWithAllFilesAccess() {
        assertEquals(
            DirListingProblem.RESTRICTED,
            InternalStorage.diagnoseListingFailure(
                dir = File("/storage/emulated/0/Android/data"),
                root = root,
                sdkInt = 34,
                hasPermission = true,
                storageMounted = true,
                dirExists = true
            )
        )
    }

    @Test
    fun missingPermissionComesFirstOnApi23To29() {
        assertEquals(
            DirListingProblem.PERMISSION_DENIED,
            InternalStorage.diagnoseListingFailure(
                dir = root,
                root = root,
                sdkInt = 27,
                hasPermission = false,
                storageMounted = true,
                dirExists = false
            )
        )
    }

    @Test
    fun unmountedMissingAndUnreadableFoldersAreDistinguished() {
        assertEquals(
            DirListingProblem.UNAVAILABLE,
            InternalStorage.diagnoseListingFailure(root, root, 34, true, false, false)
        )
        assertEquals(
            DirListingProblem.MISSING,
            InternalStorage.diagnoseListingFailure(File("/storage/emulated/0/Gone"), root, 34, true, true, false)
        )
        assertEquals(
            DirListingProblem.UNREADABLE,
            InternalStorage.diagnoseListingFailure(File("/storage/emulated/0/Secret"), root, 34, true, true, true)
        )
    }
}
