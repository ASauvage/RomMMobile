package com.rommmobile.app.data.repo

import com.rommmobile.app.core.storage.FileGateway
import com.rommmobile.app.core.util.FileLogger
import com.rommmobile.app.data.db.LocalFileDao
import com.rommmobile.app.data.db.LocalFileEntity
import com.rommmobile.app.data.db.LocalSummaryRow
import com.rommmobile.app.data.mapping.MappingRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Index of what is physically on the device. Rebuilt incrementally: one platform at a time,
 * at start-up, after each download and on demand from settings. Presence badges on cards
 * read from this table, never from the filesystem on the UI path.
 */
@Singleton
class LocalLibraryRepository @Inject constructor(
    private val dao: LocalFileDao,
    private val mapping: MappingRepository,
    private val log: FileLogger,
) {
    private val scanLock = Mutex()

    companion object {
        /** RomM's per-game category folders (`RomFileCategory`), where extras are laid out. */
        val EXTRA_DIRS = setOf("dlc", "update", "updates", "mod", "mods", "patch", "patches", "hack", "hacks", "translation", "translations", "demo", "demos", "prototype", "cheat", "cheats", "manual", "manuals", "soundtrack", "screenshot", "screenshots")
        // Deliberately conservative: an extension goes here only if NO console uses it for a
        // ROM. "md" (Mega Drive), "dat" and "bin" belong to games and must never be listed.
        private val SIDECAR_EXTENSIONS = setOf(
            "txt", "xml", "json", "ini", "cfg", "nfo", "html",
            "png", "jpg", "jpeg", "webp", "bmp", "mp4", "webm",
            "sav", "srm", "state", "st0", "st1", "ss0", "rtc", "eep", "mcr", "mcd", "vmp",
            "ips", "bps", "ups", "xdelta", "log", "bak", "tmp", "part", "rommpart",
        )
    }

    /**
     * Set of normalized name keys present for the platform; cheap to diff in the UI. Room
     * invalidates per TABLE, so every platform's rescan re-runs every observer: the
     * distinctUntilChanged is what keeps a scan of twenty consoles from rebuilding the one list
     * on screen twenty times.
     */
    fun presenceKeys(platformSlug: String): Flow<Set<String>> =
        dao.observeKeys(platformSlug).map<List<String>, Set<String>> { it.toHashSet() }.distinctUntilChanged()

    /** slug -> name keys, for mixed-platform lists (collections, search). */
    fun presenceMap(): Flow<Map<String, Set<String>>> = dao.observeAll().map<List<LocalFileEntity>, Map<String, Set<String>>> { rows ->
        val out = HashMap<String, HashSet<String>>()
        for (r in rows) out.getOrPut(r.platformSlug) { HashSet() }.add(r.nameKey)
        out
    }.distinctUntilChanged()

    fun files(platformSlug: String): Flow<List<LocalFileEntity>> = dao.observeBySlug(platformSlug)
    fun allFiles(): Flow<List<LocalFileEntity>> = dao.observeAll()
    fun summary(): Flow<List<LocalSummaryRow>> = dao.observeSummary()

    suspend fun isPresent(platformSlug: String, fileName: String): Boolean =
        dao.countByKey(platformSlug, Rom.nameKeyOf(fileName)) > 0

    /**
     * That very file is on the device. A game's presence is keyed on the game ([isPresent]), so a
     * title with several ROM files counts as present as soon as one of them is: this tells the
     * versions apart, so the other one can still be downloaded.
     */
    suspend fun hasFile(platformSlug: String, fileName: String): Boolean =
        dao.countByFileName(platformSlug, fileName) > 0 || isPresent(platformSlug, fileName)

    /**
     * Rebuilds the whole index. [extraDirs] carries slug -> folders for platforms that have no
     * saved mapping; without it a platform whose folder was never mapped stays invisible even
     * though its games are sitting on the card.
     */
    suspend fun rescanAll(extraDirs: Map<String, List<String>> = emptyMap()) {
        val gw = mapping.gateway() ?: return
        val mappings = mapping.observeAll().first()
        val mapped = mappings.map { it.platformSlug }.toSet()
        for (m in mappings) rescan(m.platformSlug, listOf(m.relDir), gw)
        for ((slug, dirs) in extraDirs) if (slug !in mapped) rescan(slug, dirs, gw)
        // Folders can vanish (root or launcher changed): the index would otherwise keep claiming
        // those games are still on the device.
        val known = mapped + extraDirs.keys
        dao.observeAll().first().map { it.platformSlug }.distinct()
            .filterNot { it in known }
            .forEach { dao.deleteBySlug(it) }
    }

    /** Discovers unmapped folders too, then rebuilds. This is what the manual sync runs. */
    suspend fun sync(platforms: List<Platform>) {
        val extra = runCatching { mapping.candidateDirs(platforms) }.getOrDefault(emptyMap())
        rescanAll(extra)
    }

    suspend fun rescan(platformSlug: String) {
        val gw = mapping.gateway() ?: return
        val m = mapping.get(platformSlug) ?: return
        rescan(platformSlug, listOf(m.relDir), gw)
    }

    private suspend fun rescan(platformSlug: String, relDirs: List<String>, gw: FileGateway) = withContext(Dispatchers.IO) {
        scanLock.withLock {
            val now = System.currentTimeMillis()
            val previous = dao.observeBySlug(platformSlug).first().associateBy { it.fileName }
            val rows = ArrayList<LocalFileEntity>()
            val seen = HashSet<String>()
            for (relDir in relDirs) {
                val entries = runCatching { gw.list(relDir) }.getOrElse { e ->
                    log.w("LocalLib", "scan failed for $platformSlug in $relDir", e); continue
                }
                for (f in entries) {
                    if (isSidecar(f.name) || !seen.add(f.name)) continue
                    // A game folder holding only extras (dlc/, update/, mod/... as laid out for a
                    // DLC or an update downloaded alone) is not the game: without its own file
                    // the app claimed "on device" and offered to uninstall a game never fetched.
                    if (f.isDirectory && onlyExtras(gw, if (relDir.isEmpty()) f.name else "$relDir/${f.name}")) continue
                    rows += LocalFileEntity(
                        platformSlug = platformSlug,
                        fileName = f.name,
                        // A file the app put there keeps the key it was registered under (an
                        // archive's contents are keyed on the archive's name, not their own).
                        nameKey = previous[f.name]?.takeIf { it.downloadedByApp }?.nameKey ?: Rom.nameKeyOf(f.name),
                        sizeBytes = f.sizeBytes,
                        relPath = if (relDir.isEmpty()) f.name else "$relDir/${f.name}",
                        isDirectory = f.isDirectory,
                        downloadedByApp = previous[f.name]?.downloadedByApp ?: false,
                        verifiedAt = now,
                    )
                }
            }
            dao.replaceForSlug(platformSlug, rows)
            log.i("LocalLib", "$platformSlug: ${rows.size} entries in ${relDirs.joinToString()}")
        }
    }

    /** True when [dir] contains nothing but RomM category folders (dlc, update, mod...). */
    private fun onlyExtras(gw: com.rommmobile.app.core.storage.FileGateway, dir: String): Boolean {
        val inside = runCatching { gw.list(dir) }.getOrNull() ?: return false
        val real = inside.filterNot { isSidecar(it.name) }
        return real.isNotEmpty() && real.all { it.isDirectory && it.name.lowercase() in EXTRA_DIRS }
    }

    /**
     * Files that live next to ROMs but are not games. Indexing them would make the app claim a
     * game is present because a patch or a screenshot happens to share its name.
     */
    private fun isSidecar(name: String): Boolean {
        if (name.startsWith(".")) return true
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in SIDECAR_EXTENSIONS
    }

    /** Called by the download engine right after a successful move: instant badge, no rescan. */
    /**
     * [nameKey] is the key the game is looked up by. For files pulled out of an archive it is the
     * archive's (the name RomM knows the game by): "Double Dragon 3.zip" unpacks to a file with
     * its own, longer name, and keyed on that the game never showed as on the device.
     */
    suspend fun registerDownloaded(platformSlug: String, relPath: String, fileName: String, sizeBytes: Long, isDirectory: Boolean, nameKey: String = Rom.nameKeyOf(fileName)) {
        dao.upsertAll(
            listOf(
                LocalFileEntity(
                    platformSlug = platformSlug,
                    fileName = fileName,
                    nameKey = nameKey,
                    sizeBytes = sizeBytes,
                    relPath = relPath,
                    isDirectory = isDirectory,
                    downloadedByApp = true,
                    verifiedAt = System.currentTimeMillis(),
                )
            )
        )
    }

    /**
     * Removes one indexed file from the device. Irreversible and it does not ask, so every caller
     * has to confirm first. It deliberately no longer refuses files the app did not download
     * itself: freeing space is the whole point, and the user knows what is on their own card.
     */
    suspend fun deleteEntry(entry: LocalFileEntity): Boolean = withContext(Dispatchers.IO) {
        val gw = mapping.gateway() ?: return@withContext false
        val dir = entry.relPath.substringBeforeLast('/', "")
        val ok = gw.delete(dir, entry.fileName)
        if (ok) dao.delete(entry.platformSlug, entry.fileName)
        ok
    }

    /**
     * Attaches files that are already in the platform folder (copied by hand, or fetched by
     * another app) to a game, as if this app had downloaded them: they are re-keyed on the game's
     * key, so the game shows as on the device and Uninstall finds them, and flagged as managed by
     * the app, so a rescan keeps that key and Settings > Local library lets them be deleted.
     * Nothing on disk is read or changed.
     *
     * A row is taken when its file name is one of [fileNames], or when its key is the key of one
     * of them: the same name-only test that made the download answer "already on the device".
     * When the index has not seen the file yet, the platform is rescanned once and tried again.
     *
     * @return how many indexed entries now belong to the game.
     */
    suspend fun markInstalled(platformSlug: String, gameKey: String, fileNames: Set<String>): Int {
        val claimed = claim(platformSlug, gameKey, fileNames)
        if (claimed > 0) return claimed
        rescan(platformSlug)
        return claim(platformSlug, gameKey, fileNames)
    }

    private suspend fun claim(platformSlug: String, gameKey: String, fileNames: Set<String>): Int = withContext(Dispatchers.IO) {
        // Under the scan lock: a rescan running at the same time rebuilds the table from what it
        // read before, and would otherwise put the old key back.
        scanLock.withLock {
            val names = fileNames
            val now = System.currentTimeMillis()
            val rows = dao.observeBySlug(platformSlug).first()
                .filter { DownloadLayout.matchesName(it.fileName, it.nameKey, names) }
                .map { it.copy(nameKey = gameKey, downloadedByApp = true, verifiedAt = now) }
            if (rows.isNotEmpty()) dao.upsertAll(rows)
            log.i("LocalLib", "$platformSlug: marked ${rows.size} entries as installed for '$gameKey'")
            rows.size
        }
    }

    /** Every file on the device that belongs to this game. */
    suspend fun entriesFor(platformSlug: String, nameKey: String): List<LocalFileEntity> =
        withContext(Dispatchers.IO) { dao.byKey(platformSlug, nameKey) }

    /** Deletes a game from the device, server untouched. @return how many files went. */
    suspend fun deleteGame(platformSlug: String, nameKey: String): Int =
        entriesFor(platformSlug, nameKey).count { deleteEntry(it) }
}
