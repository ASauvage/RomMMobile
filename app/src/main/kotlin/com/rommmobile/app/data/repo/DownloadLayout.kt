package com.rommmobile.app.data.repo

/**
 * Where a game's files land under its platform folder. Pure rules, no I/O, so they are covered
 * by unit tests.
 *
 * - A plain file goes straight into the platform folder under its original name.
 * - A game RomM stores as a folder (a folder holding one ROM plus DLC / updates, or several
 *   files) only gets a folder of its own on the device when "Folder per game" is switched on
 *   for that platform. Otherwise its ROM file(s) sit directly in the platform folder, like
 *   every other game.
 */
object DownloadLayout {

    /** True when RomM keeps the game as a folder rather than as a single loose file. */
    fun isFolderGame(rom: Rom): Boolean = rom.hasMultipleFiles || rom.files.size > 1 || rom.singleGameFile != null

    /** Name of the game's own folder: the folder RomM stores it in, or the file name without extension. */
    fun gameFolderName(rom: Rom): String = sanitizeFolder(if (isFolderGame(rom)) rom.fsName else rom.fsNameNoExt)

    /** Destination of the game's ROM file(s), relative to the storage root. */
    fun gameRelDir(platformRelDir: String, rom: Rom, folderPerGame: Boolean): String =
        if (folderPerGame && isFolderGame(rom)) "$platformRelDir/${gameFolderName(rom)}" else platformRelDir

    /**
     * Destination of an extra file (DLC, update, patch...): inside the game's folder, in a
     * sub-folder named after its category, the layout RomM itself scans. Extras are fetched on
     * purpose one by one, and the app's local scan ignores a folder holding only extras, so this
     * never makes a game look installed.
     */
    fun extraRelDir(platformRelDir: String, rom: Rom, category: String?): String =
        listOfNotNull(platformRelDir, gameFolderName(rom), category?.let { sanitizeFolder(it) }).joinToString("/")

    fun sanitizeFolder(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().trimEnd('.').ifEmpty { "game" }
}
