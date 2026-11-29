package com.rommmobile.app

import com.google.common.truth.Truth.assertThat
import com.rommmobile.app.data.repo.DownloadLayout
import com.rommmobile.app.data.repo.FileChoice
import com.rommmobile.app.data.repo.Rom
import com.rommmobile.app.data.repo.RomFile
import org.junit.Test

class DownloadFileNameTest {

    private fun rom(
        name: String = "Wario Land 4",
        fsName: String = "Wario Land 4 (USA, Europe).gba",
        fsNameNoExt: String = "Wario Land 4 (USA, Europe)",
        hasMultipleFiles: Boolean = false,
        files: List<RomFile> = emptyList(),
    ) = Rom(
        id = 1, platformId = 1, platformSlug = "gba", platformName = "Game Boy Advance",
        name = name, fsName = fsName, fsNameNoExt = fsNameNoExt, fsExtension = fsName.substringAfterLast('.', ""),
        sizeBytes = 0, coverSmall = null, coverLarge = null,
        regions = emptyList(), languages = emptyList(), revision = null, siblingCount = 0,
        hasMultipleFiles = hasMultipleFiles, md5 = null, sha1 = null, crc = null, summary = null,
        firstReleaseDate = null, rating = null, genres = emptyList(), companies = emptyList(),
        files = files, siblings = emptyList(), missingFromFs = false,
    )

    private fun file(id: Int, name: String, category: String? = null, topLevel: Boolean = true, size: Long = 100) =
        RomFile(id = id, fileName = name, sizeBytes = size, category = category, isTopLevel = topLevel)

    // ---- Use case 1: one ROM file ----

    @Test
    fun `single file keeps the original file name and extension, not the title`() {
        val r = rom(files = listOf(file(1, "Wario Land 4 (USA, Europe).gba")))
        assertThat(r.needsFileChoice).isFalse()
        assertThat(r.singleGameFile).isNull() // the ROM is its own file: plain download
        assertThat(r.downloadFileName).isEqualTo("Wario Land 4 (USA, Europe).gba")
        assertThat(DownloadLayout.gameRelDir("gba", r, folderPerGame = true)).isEqualTo("gba")
    }

    @Test
    fun `single ROM with a patch beside it is fetched alone, under its own name`() {
        val r = rom(
            fsName = "Wario Land 4 (USA, Europe)", fsNameNoExt = "Wario Land 4 (USA, Europe)",
            files = listOf(
                file(1, "Wario Land 4 (USA, Europe).gba"),
                file(2, "Wario Land 4 [T-Fr].ips", category = "translation", topLevel = false),
            ),
        )
        assertThat(r.needsFileChoice).isFalse()
        assertThat(r.singleGameFile?.id).isEqualTo(1)
        assertThat(r.downloadFileName).isEqualTo("Wario Land 4 (USA, Europe).gba")
    }

    // ---- Use case 2: several ROM files ----

    @Test
    fun `several ROM files ask which one`() {
        val usa = file(1, "Legend of Zelda, The (USA).sfc")
        val eur = file(2, "Legend of Zelda, The (Europe).sfc")
        val r = rom(fsName = "Legend of Zelda, The", fsNameNoExt = "Legend of Zelda, The", hasMultipleFiles = true, files = listOf(usa, eur))
        assertThat(r.needsFileChoice).isTrue()
        assertThat(r.gameFiles.map { it.fileName }).containsExactly(usa.fileName, eur.fileName)
        assertThat(r.singleGameFile).isNull()
    }

    @Test
    fun `extras never count as a choice`() {
        val r = rom(
            fsName = "Zelda", fsNameNoExt = "Zelda",
            files = listOf(file(1, "Zelda (USA).sfc"), file(2, "Zelda (USA) [Update].ips", category = "update", topLevel = false)),
        )
        assertThat(r.needsFileChoice).isFalse()
        assertThat(r.extraFiles.map { it.id }).containsExactly(2)
    }

    @Test
    fun `a disc set is one game, not a choice`() {
        val r = rom(
            fsName = "Final Fantasy VII", fsNameNoExt = "Final Fantasy VII", hasMultipleFiles = true,
            files = listOf(file(1, "FF7 (Disc 1).cue"), file(2, "FF7 (Disc 1).bin"), file(3, "FF7.m3u")),
        )
        assertThat(r.isDiscSet).isTrue()
        assertThat(r.needsFileChoice).isFalse()
        assertThat(r.downloadFileName).isEqualTo("Final Fantasy VII.zip")
    }

    @Test
    fun `archive leaves the extras out`() {
        val r = rom(
            fsName = "FF7", fsNameNoExt = "FF7", hasMultipleFiles = true,
            files = listOf(file(1, "a.cue"), file(2, "a.bin"), file(3, "fix.ppf", category = "patch", topLevel = false)),
        )
        assertThat(r.gameFileIds).containsExactly(1, 2)
    }

    // ---- Use case 3: folder only with "Folder per game" ----

    @Test
    fun `game stored as a folder lands in the platform folder when folder per game is off`() {
        val r = rom(
            fsName = "Bloodborne", fsNameNoExt = "Bloodborne",
            files = listOf(file(1, "Bloodborne.pkg", category = "game"), file(2, "dlc.pkg", category = "dlc", topLevel = false)),
        )
        assertThat(r.downloadFileName).isEqualTo("Bloodborne.pkg")
        assertThat(DownloadLayout.gameRelDir("ps4", r, folderPerGame = false)).isEqualTo("ps4")
    }

    @Test
    fun `game stored as a folder gets its own folder when folder per game is on`() {
        val r = rom(
            fsName = "Bloodborne", fsNameNoExt = "Bloodborne",
            files = listOf(file(1, "Bloodborne.pkg", category = "game"), file(2, "dlc.pkg", category = "dlc", topLevel = false)),
        )
        assertThat(DownloadLayout.gameRelDir("ps4", r, folderPerGame = true)).isEqualTo("ps4/Bloodborne")
        assertThat(DownloadLayout.extraRelDir("ps4", r, "dlc")).isEqualTo("ps4/Bloodborne/dlc")
    }

    // ---- "Already on the device" -> mark as installed ----

    private fun matches(onDisk: String, rom: Rom, choice: FileChoice = FileChoice.Auto) =
        DownloadLayout.matchesName(onDisk, Rom.nameKeyOf(onDisk), DownloadLayout.presenceNames(rom, choice).toSet())

    @Test
    fun `a file copied by hand with the same name is the one marked`() {
        val r = rom(files = listOf(file(1, "Wario Land 4 (USA, Europe).gba")))
        assertThat(matches("Wario Land 4 (USA, Europe).gba", r)).isTrue()
        // Same name, other case or zipped: still the same name for the app.
        assertThat(matches("wario land 4 (usa, europe).zip", r)).isTrue()
        assertThat(matches("Wario Land 4 (Japan).gba", r)).isFalse()
        assertThat(rom(name = "Wario Land 4").nameKey).isEqualTo("wario land 4 (usa, europe)")
    }

    @Test
    fun `marking a picked version leaves the other versions alone`() {
        val usa = file(1, "Legend of Zelda, The (USA).sfc")
        val eur = file(2, "Legend of Zelda, The (Europe).sfc")
        val r = rom(fsName = "Legend of Zelda, The", fsNameNoExt = "Legend of Zelda, The", hasMultipleFiles = true, files = listOf(usa, eur))
        assertThat(matches(eur.fileName, r, FileChoice.One(eur))).isTrue()
        assertThat(matches(usa.fileName, r, FileChoice.One(eur))).isFalse()
    }

    @Test
    fun `a game stored as a folder is found by its ROM file or its folder`() {
        val r = rom(
            fsName = "Bloodborne", fsNameNoExt = "Bloodborne",
            files = listOf(file(1, "Bloodborne (EUR).pkg", category = "game"), file(2, "dlc.pkg", category = "dlc", topLevel = false)),
        )
        assertThat(matches("Bloodborne (EUR).pkg", r)).isTrue()
        assertThat(matches("Bloodborne", r)).isTrue() // folder-per-game copy
        assertThat(matches("dlc.pkg", r)).isFalse()
    }
}
