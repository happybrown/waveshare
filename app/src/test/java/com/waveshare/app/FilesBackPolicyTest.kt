package com.waveshare.app

import com.waveshare.app.util.FilesBackAction
import com.waveshare.app.util.FilesBackLocation
import com.waveshare.app.util.FilesBackPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class FilesBackPolicyTest {

    private fun decide(
        mode: FilesBackLocation,
        category: String = "",
        zipPrefix: String = "",
        stackSize: Int = 1,
        fsStackSize: Int = 0,
        entryMode: FilesBackLocation? = null,
        entryCategory: String = ""
    ) = FilesBackPolicy.decide(
        mode, category, zipPrefix, stackSize, fsStackSize, entryMode, entryCategory
    )

    // ---- Opened directly from the home screen: top-level back goes straight home ----

    @Test
    fun recentOpenedFromHome_finishesToCaller() {
        assertEquals(
            FilesBackAction.FINISH_TO_CALLER,
            decide(
                mode = FilesBackLocation.CATEGORY,
                category = "recent",
                entryMode = FilesBackLocation.CATEGORY,
                entryCategory = "recent"
            )
        )
    }

    @Test
    fun imageOpenedFromHome_finishesToCaller() {
        assertEquals(
            FilesBackAction.FINISH_TO_CALLER,
            decide(
                mode = FilesBackLocation.CATEGORY,
                category = "image",
                entryMode = FilesBackLocation.CATEGORY,
                entryCategory = "image"
            )
        )
    }

    @Test
    fun downloadOpenedFromHome_atRootFolder_finishesToCaller() {
        // With all-files access the download category starts with its root folder pushed.
        assertEquals(
            FilesBackAction.FINISH_TO_CALLER,
            decide(
                mode = FilesBackLocation.CATEGORY,
                category = "download",
                fsStackSize = 1,
                entryMode = FilesBackLocation.CATEGORY,
                entryCategory = "download"
            )
        )
    }

    @Test
    fun downloadOpenedFromHome_subfolder_goesUpThenFinishes() {
        val inSub = decide(
            mode = FilesBackLocation.CATEGORY,
            category = "download",
            fsStackSize = 2,
            entryMode = FilesBackLocation.CATEGORY,
            entryCategory = "download"
        )
        assertEquals(FilesBackAction.GO_UP, inSub)

        val atRoot = decide(
            mode = FilesBackLocation.CATEGORY,
            category = "download",
            fsStackSize = 1,
            entryMode = FilesBackLocation.CATEGORY,
            entryCategory = "download"
        )
        assertEquals(FilesBackAction.FINISH_TO_CALLER, atRoot)
    }

    @Test
    fun internalStorageOpenedFromHome_atRoot_finishesToCaller() {
        // The internal storage browser starts with /storage/emulated/0 pushed (size 1).
        assertEquals(
            FilesBackAction.FINISH_TO_CALLER,
            decide(
                mode = FilesBackLocation.CATEGORY,
                category = "internal",
                fsStackSize = 1,
                entryMode = FilesBackLocation.CATEGORY,
                entryCategory = "internal"
            )
        )
    }

    @Test
    fun internalStorageOpenedFromHome_subfolder_goesUpToRootThenFinishes() {
        assertEquals(
            FilesBackAction.GO_UP,
            decide(
                mode = FilesBackLocation.CATEGORY,
                category = "internal",
                fsStackSize = 2,
                entryMode = FilesBackLocation.CATEGORY,
                entryCategory = "internal"
            )
        )
        assertEquals(
            FilesBackAction.FINISH_TO_CALLER,
            decide(
                mode = FilesBackLocation.CATEGORY,
                category = "internal",
                fsStackSize = 1,
                entryMode = FilesBackLocation.CATEGORY,
                entryCategory = "internal"
            )
        )
    }

    @Test
    fun internalStorageOpenedFromFilesPage_atRoot_goesToFilesHome() {
        assertEquals(
            FilesBackAction.GO_FILES_HOME,
            decide(
                mode = FilesBackLocation.CATEGORY,
                category = "internal",
                fsStackSize = 1
            )
        )
        assertEquals(
            FilesBackAction.GO_UP,
            decide(
                mode = FilesBackLocation.CATEGORY,
                category = "internal",
                fsStackSize = 3
            )
        )
    }

    @Test
    fun categoryOpenedFromHome_subfolder_goesUp() {
        assertEquals(
            FilesBackAction.GO_UP,
            decide(
                mode = FilesBackLocation.CATEGORY,
                category = "document",
                fsStackSize = 1,
                entryMode = FilesBackLocation.CATEGORY,
                entryCategory = "document"
            )
        )
    }

    @Test
    fun favoritesOpenedFromHome_finishesToCaller() {
        assertEquals(
            FilesBackAction.FINISH_TO_CALLER,
            decide(
                mode = FilesBackLocation.FAVORITES,
                entryMode = FilesBackLocation.FAVORITES
            )
        )
    }

    @Test
    fun trashOpenedFromHome_finishesToCaller() {
        assertEquals(
            FilesBackAction.FINISH_TO_CALLER,
            decide(
                mode = FilesBackLocation.TRASH,
                entryMode = FilesBackLocation.TRASH
            )
        )
    }

    // ---- Opened from the in-activity file page: back returns to that page ----

    @Test
    fun recentOpenedFromFilesPage_goesToFilesHomeThenFinishes() {
        assertEquals(
            FilesBackAction.GO_FILES_HOME,
            decide(
                mode = FilesBackLocation.CATEGORY,
                category = "recent"
            )
        )
        // After GO_FILES_HOME the activity sits on Mode.HOME: next back closes it.
        assertEquals(
            FilesBackAction.FINISH_TO_CALLER,
            decide(mode = FilesBackLocation.HOME)
        )
    }

    @Test
    fun favoritesOpenedFromFilesPage_goesToFilesHome() {
        assertEquals(
            FilesBackAction.GO_FILES_HOME,
            decide(mode = FilesBackLocation.FAVORITES)
        )
    }

    @Test
    fun trashOpenedFromFilesPage_goesToFilesHome() {
        assertEquals(
            FilesBackAction.GO_FILES_HOME,
            decide(mode = FilesBackLocation.TRASH)
        )
    }

    @Test
    fun filesHomeWithNoDirectEntry_finishesToCaller() {
        assertEquals(
            FilesBackAction.FINISH_TO_CALLER,
            decide(mode = FilesBackLocation.HOME)
        )
    }

    // ---- Direct entry, then moving to a different screen inside the activity ----

    @Test
    fun recentDirectEntry_thenZip_goesUpInsideZipThenFilesHome() {
        // Entered ZIP from the recent list: inside a ZIP folder -> go up.
        assertEquals(
            FilesBackAction.GO_UP,
            decide(
                mode = FilesBackLocation.ZIP,
                zipPrefix = "folder/",
                entryMode = FilesBackLocation.CATEGORY,
                entryCategory = "recent"
            )
        )
        // At the ZIP root: not the entry screen anymore -> existing behavior, files home.
        assertEquals(
            FilesBackAction.GO_FILES_HOME,
            decide(
                mode = FilesBackLocation.ZIP,
                zipPrefix = "",
                entryMode = FilesBackLocation.CATEGORY,
                entryCategory = "recent"
            )
        )
    }

    @Test
    fun recentDirectEntry_thenDifferentCategoryTab_goesToFilesHome() {
        assertEquals(
            FilesBackAction.GO_FILES_HOME,
            decide(
                mode = FilesBackLocation.CATEGORY,
                category = "image",
                entryMode = FilesBackLocation.CATEGORY,
                entryCategory = "recent"
            )
        )
    }

    @Test
    fun recentDirectEntry_thenBrowseFolder_goesUpThenFilesHome() {
        assertEquals(
            FilesBackAction.GO_UP,
            decide(
                mode = FilesBackLocation.BROWSE,
                stackSize = 2,
                entryMode = FilesBackLocation.CATEGORY,
                entryCategory = "recent"
            )
        )
        assertEquals(
            FilesBackAction.GO_FILES_HOME,
            decide(
                mode = FilesBackLocation.BROWSE,
                stackSize = 1,
                entryMode = FilesBackLocation.CATEGORY,
                entryCategory = "recent"
            )
        )
    }

    @Test
    fun recentDirectEntry_searchMode_goesToFilesHome() {
        assertEquals(
            FilesBackAction.GO_FILES_HOME,
            decide(
                mode = FilesBackLocation.SEARCH,
                entryMode = FilesBackLocation.CATEGORY,
                entryCategory = "recent"
            )
        )
    }

    @Test
    fun favoritesDirectEntry_cannotMatchAnotherEntryScreen() {
        assertEquals(
            FilesBackAction.GO_FILES_HOME,
            decide(
                mode = FilesBackLocation.TRASH,
                entryMode = FilesBackLocation.FAVORITES
            )
        )
    }
}
