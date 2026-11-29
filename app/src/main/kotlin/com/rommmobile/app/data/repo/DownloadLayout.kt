package com.rommmobile.app.data.repo

/** Which of a title's ROM files the user wants, once there is more than one. */
sealed interface FileChoice {
    /** Nothing was asked: a plain file, a game with a single ROM file, or a disc set. */
    data object Auto : FileChoice
    /** The user picked this one file. */
    data class One(val file: RomFile) : FileChoice
    /** The user wants every game file, zipped by the server and unpacked here. */
    data object All : FileChoice
}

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

    /**
     * The names a download of [rom] is looked up by on the device, for "already on the device"
     * and for marking a file found there as installed: a picked version by its own name only
     * (the title's other versions are not it), otherwise the game's RomM name plus, for a game
     * stored as a folder, the name of its one ROM file.
     */
    fun presenceNames(rom: Rom, choice: FileChoice): List<String> = when (choice) {
        is FileChoice.One -> listOf(choice.file.fileName)
        FileChoice.All -> listOf(rom.fsName)
        FileChoice.Auto -> listOfNotNull(rom.fsName, rom.singleGameFile?.fileName).distinct()
    }

    /**
     * Name-only match of an indexed file against [names]: the same file name, or the same key
     * (case, one archive extension and the ROM extension ignored). Content is never compared.
     */
    fun matchesName(fileName: String, nameKey: String, names: Set<String>): Boolean =
        fileName in names || names.any { Rom.nameKeyOf(it) == nameKey }
}
