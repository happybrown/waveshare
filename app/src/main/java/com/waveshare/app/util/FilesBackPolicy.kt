package com.waveshare.app.util

/** The screen FilesActivity is showing, mirrored from its Mode enum for pure-JVM testing. */
enum class FilesBackLocation { HOME, BROWSE, CATEGORY, FAVORITES, RECENT, TRASH, SEARCH, ZIP }

/** What the back button should do in the current FilesActivity state. */
enum class FilesBackAction {
    /** Go one level up inside the file manager (leave ZIP folder, folder, or category folder). */
    GO_UP,

    /** Jump to the in-activity file home (the "파일" page) and keep FilesActivity open. */
    GO_FILES_HOME,

    /** Close FilesActivity so the caller (the home screen) shows again. */
    FINISH_TO_CALLER
}

/**
 * Decides where the back button leads from the file manager.
 *
 * The file manager can be opened straight into a category (recent/image/video/audio/
 * document/download) or mode (favorites/trash) from the home screen. In that case the
 * top of that entry screen is the bottom of the stack: back must return to the home
 * screen instead of landing on the in-activity "파일" page the user never visited.
 */
object FilesBackPolicy {

    fun decide(
        mode: FilesBackLocation,
        category: String = "",
        zipPrefix: String = "",
        stackSize: Int = 1,
        fsStackSize: Int = 0,
        entryMode: FilesBackLocation? = null,
        entryCategory: String = ""
    ): FilesBackAction {
        // Levels inside a screen always go up first, regardless of how the screen was opened.
        if (mode == FilesBackLocation.ZIP && zipPrefix.isNotEmpty()) return FilesBackAction.GO_UP
        if (mode == FilesBackLocation.BROWSE && stackSize > 1) return FilesBackAction.GO_UP
        // Root-seeded categories (다운로드 · 내부 저장소) keep their root in the stack, so
        // size 1 is already the top of that screen (back leaves it) and only deeper
        // folders go up. Other categories push a folder only after one is tapped.
        if (mode == FilesBackLocation.CATEGORY && fsStackSize > 0 &&
            !(InternalStorage.isRootSeededCategory(category) && fsStackSize == 1)
        ) {
            return FilesBackAction.GO_UP
        }

        // At the top of the current screen: if this is the screen the caller opened directly,
        // close the file manager and land back on the home screen.
        val atEntryScreen = entryMode != null &&
            mode == entryMode &&
            (entryMode != FilesBackLocation.CATEGORY || category == entryCategory)
        if (atEntryScreen) return FilesBackAction.FINISH_TO_CALLER

        if (mode != FilesBackLocation.HOME) return FilesBackAction.GO_FILES_HOME
        return FilesBackAction.FINISH_TO_CALLER
    }
}
