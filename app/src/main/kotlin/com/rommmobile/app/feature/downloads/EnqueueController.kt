package com.rommmobile.app.feature.downloads

import android.content.Context
import androidx.compose.runtime.Immutable
import com.rommmobile.app.R
import com.rommmobile.app.core.design.Toaster
import com.rommmobile.app.data.mapping.MappingRepository
import com.rommmobile.app.data.mapping.Resolution
import com.rommmobile.app.data.repo.DownloadRepository
import com.rommmobile.app.data.repo.EnqueueResult
import com.rommmobile.app.data.repo.FileChoice
import com.rommmobile.app.data.repo.Platform
import com.rommmobile.app.data.repo.Rom
import com.rommmobile.app.data.repo.RomFile
import com.rommmobile.app.data.repo.RomRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject

/** A download waiting for a one-time folder decision. */
@Immutable
data class PendingFolder(
    val rom: Rom,
    val platform: Platform,
    val resolution: Resolution,
    /** Set when the download waiting on the folder is one extra file, not the game. */
    val file: RomFile? = null,
    val fileLabel: String = "",
    /** What the user picked when the game has several ROM files, kept until the folder is settled. */
    val choice: FileChoice = FileChoice.Auto,
)

/** A title with several ROM files waiting for the user to say which one. */
@Immutable
data class PendingChoice(val rom: Rom, val files: List<RomFile>, val force: Boolean)

/** A download that would overwrite what is already on the device, waiting for a yes. */
@Immutable
data class RedownloadRequest(val rom: Rom, val choice: FileChoice, val name: String)

/**
 * Shared "press download" behaviour for grids, lists and the detail screen: enqueue, toast
 * where the file went, or surface the single folder question when a platform is new.
 */
class EnqueueController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val downloads: DownloadRepository,
    private val mapping: MappingRepository,
    private val toaster: Toaster,
    private val roms: RomRepository,
) {
    private val _pending = MutableStateFlow<PendingFolder?>(null)
    val pending: StateFlow<PendingFolder?> = _pending.asStateFlow()

    private val _confirmRedownload = MutableStateFlow<RedownloadRequest?>(null)
    /** Set when the game is already on the device; the UI asks before downloading again. */
    val confirmRedownload: StateFlow<RedownloadRequest?> = _confirmRedownload.asStateFlow()

    private val _choosing = MutableStateFlow<PendingChoice?>(null)
    /** Set when the title has several ROM files; the UI asks which one to download. */
    val choosing: StateFlow<PendingChoice?> = _choosing.asStateFlow()

    suspend fun enqueue(rom: Rom, force: Boolean = false, choice: FileChoice = FileChoice.Auto) {
        // Grid items carry no file list, and without it a plain file, a folder holding one ROM
        // plus DLC / updates and a title with several ROM files cannot be told apart: ask for
        // the detail. Offline, the cached item is all there is.
        val full = if (rom.files.isEmpty()) roms.detail(rom.id).getOrNull() ?: rom else rom
        when (val r = downloads.enqueueRom(full, force, choice)) {
            is EnqueueResult.Enqueued -> toaster.show(context.getString(R.string.toast_enqueued, r.relDir))
            EnqueueResult.AlreadyQueued -> toaster.show(context.getString(R.string.toast_already_queued))
            EnqueueResult.AlreadyPresent -> _confirmRedownload.value = RedownloadRequest(
                rom = full,
                choice = choice,
                name = (choice as? FileChoice.One)?.file?.fileName ?: full.downloadFileName,
            )
            is EnqueueResult.NeedsFolder -> _pending.value = PendingFolder(full, r.platform, r.resolution, choice = choice)
            is EnqueueResult.NeedsFileChoice -> _choosing.value = PendingChoice(full, r.files, force)
            EnqueueResult.NoRoot -> toaster.show(context.getString(R.string.toast_no_root), isError = true)
            EnqueueResult.NotConfigured -> toaster.show(context.getString(R.string.error_not_configured), isError = true)
        }
    }

    /** One extra file (DLC, update, mod...) of [rom]. */
    suspend fun enqueueFile(rom: Rom, file: RomFile, label: String) {
        when (val r = downloads.enqueueFile(rom, file, label)) {
            is EnqueueResult.Enqueued -> toaster.show(context.getString(R.string.toast_enqueued, r.relDir))
            EnqueueResult.AlreadyQueued -> toaster.show(context.getString(R.string.toast_already_queued))
            EnqueueResult.AlreadyPresent -> toaster.show(context.getString(R.string.toast_file_present, file.fileName))
            is EnqueueResult.NeedsFolder -> _pending.value = PendingFolder(rom, r.platform, r.resolution, file, label)
            is EnqueueResult.NeedsFileChoice -> Unit // a single file never asks
            EnqueueResult.NoRoot -> toaster.show(context.getString(R.string.toast_no_root), isError = true)
            EnqueueResult.NotConfigured -> toaster.show(context.getString(R.string.error_not_configured), isError = true)
        }
    }

    private suspend fun resume(p: PendingFolder) {
        if (p.file != null) enqueueFile(p.rom, p.file, p.fileLabel) else enqueue(p.rom, choice = p.choice)
    }

    /** The user's answer to "which file?": one of the title's ROM files, or null for all of them. */
    suspend fun chooseFile(file: RomFile?) {
        val c = _choosing.value ?: return
        _choosing.value = null
        enqueue(c.rom, c.force, if (file != null) FileChoice.One(file) else FileChoice.All)
    }

    fun dismissChoice() { _choosing.value = null }

    suspend fun confirmRedownload() {
        val r = _confirmRedownload.value ?: return
        _confirmRedownload.value = null
        enqueue(r.rom, force = true, choice = r.choice)
    }

    fun dismissRedownload() { _confirmRedownload.value = null }

    /** Third answer to "already on the device": keep the file that is there and link it to the game. */
    suspend fun markInstalled() {
        val r = _confirmRedownload.value ?: return
        _confirmRedownload.value = null
        val n = downloads.markInstalled(r.rom, r.choice)
        if (n > 0) toaster.show(context.getString(R.string.toast_marked_installed, r.rom.name))
        else toaster.show(context.getString(R.string.toast_mark_installed_failed, r.name), isError = true)
    }

    suspend fun confirmCreate(name: String) {
        val p = _pending.value ?: return
        val created = mapping.createFolder(p.platform.slug, name.trim().ifEmpty { p.platform.slug })
        _pending.value = null
        if (created == null) { toaster.show(context.getString(R.string.toast_folder_create_failed), isError = true); return }
        resume(p)
    }

    suspend fun chooseCandidate(relDir: String) {
        val p = _pending.value ?: return
        mapping.chooseCandidate(p.platform.slug, relDir)
        _pending.value = null
        resume(p)
    }

    fun dismiss() { _pending.value = null }
}
