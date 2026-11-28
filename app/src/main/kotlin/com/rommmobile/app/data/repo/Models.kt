package com.rommmobile.app.data.repo

import androidx.compose.runtime.Immutable
import com.rommmobile.app.core.network.UrlNormalizer
import com.rommmobile.app.data.api.PlatformDto
import com.rommmobile.app.data.api.RomDto
import com.rommmobile.app.data.db.CollectionEntity
import com.rommmobile.app.data.db.CollectionKind
import com.rommmobile.app.data.db.PlatformEntity
import com.rommmobile.app.data.db.RomEntity
import com.rommmobile.app.data.prefs.SortField
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Immutable
data class Platform(
    val id: Int,
    val slug: String,
    val fsSlug: String,
    val name: String,
    val romCount: Int,
    val firmwareCount: Int,
    val sizeBytes: Long,
) {
    fun iconUrl(base: String?): String? = base?.let { UrlNormalizer.join(it, "assets/platforms/$slug.ico") }

    /**
     * Same lookup order as the RomM web app (v2 `platformIcons.ts`): the slug first, then the
     * folder slug, then RomM's own generic icon. Fed to [com.rommmobile.app.core.design.PlatformIcon],
     * which walks the list on 404 instead of falling straight back to a Material glyph.
     */
    fun iconUrls(base: String?): List<String> = if (base == null) emptyList() else listOf(slug, fsSlug, "default")
        .map { it.lowercase() }.distinct().map { UrlNormalizer.join(base, "assets/platforms/$it.ico") }
}

@Immutable
@Serializable
data class RomFile(
    val id: Int,
    val fileName: String,
    val filePath: String? = null,
    val sizeBytes: Long = 0,
    val md5: String? = null,
    val sha1: String? = null,
    val crc: String? = null,
    val category: String? = null,
    val isTopLevel: Boolean = true,
) {
    /** The game itself (category game, or none), as opposed to a DLC, update, patch, manual... */
    val isGame: Boolean get() = category.isNullOrBlank() || category.equals(Rom.GAME, ignoreCase = true)

    val extension: String get() = fileName.substringAfterLast('.', "").lowercase()
}

@Immutable
@Serializable
data class Sibling(
    val id: Int,
    val name: String?,
    val fsNameNoTags: String?,
    val isMain: Boolean = false,
)

@Immutable
data class Rom(
    val id: Int,
    val platformId: Int,
    val platformSlug: String,
    val platformName: String,
    val name: String,
    val fsName: String,
    val fsNameNoExt: String,
    val fsExtension: String,
    val sizeBytes: Long,
    val coverSmall: String?,
    val coverLarge: String?,
    val regions: List<String>,
    val languages: List<String>,
    val revision: String?,
    val siblingCount: Int,
    val hasMultipleFiles: Boolean,
    val md5: String?,
    val sha1: String?,
    val crc: String?,
    val summary: String?,
    val firstReleaseDate: Long?,
    val rating: Double?,
    val genres: List<String>,
    val companies: List<String>,
    val files: List<RomFile>,
    val siblings: List<Sibling>,
    val missingFromFs: Boolean,
    /** External cover (IGDB, ScreenScraper...) RomM recorded; last resort when its own copy fails. */
    val urlCover: String? = null,
    /** Absolute screenshot URLs. Only the detail endpoint is asked for them, so lists leave it empty. */
    val screenshots: List<String> = emptyList(),
    /** Absolute video URLs: the scraped clip, then any trailer sitting in the game folder. */
    val videos: List<String> = emptyList(),
    /** Scraped logo (transparent PNG), detail only. */
    val logo: String? = null,
    /** "1-8 players" style count from the metadata, detail only. */
    val players: String? = null,
) {
    /**
     * Every cover worth trying, best first, the way the web app falls back
     * (`path_cover_large` -> `url_cover` -> generated art). [preferLarge] puts the 1080p copy
     * ahead of the thumbnail for anything bigger than a list row.
     */
    fun coverCandidates(preferLarge: Boolean = true): List<String> =
        (if (preferLarge) listOf(coverLarge, coverSmall, urlCover) else listOf(coverSmall, coverLarge, urlCover))
            .filterNotNull().filter { it.isNotBlank() }.distinct()

    /** Region badge like the web app: first region, upper-cased, max 3 chars. */
    val regionBadge: String? get() = regions.firstOrNull()?.uppercase()?.take(3)?.takeIf { it.isNotBlank() }

    /**
     * The ROM proper: the files RomM filed as the game (category game, or none), top-level ones
     * first. DLC, updates, patches and manuals are NOT in here. Only known once the detail (with
     * its file list) is loaded.
     */
    val gameFiles: List<RomFile> get() {
        val game = files.filter { it.isGame }
        return game.filter { it.isTopLevel }.ifEmpty { game }
    }

    /** DLC, updates, mods, patches, translations... everything RomM filed beside the game. */
    val extraFiles: List<RomFile> get() = files.filterNot { it.isGame }

    /**
     * Disc images that only work as a set (a `.cue` and its `.bin` tracks, a `.gdi`, an `.m3u`
     * playlist). Splitting them up would leave an unplayable game, so they are always fetched
     * together and never offered one by one.
     */
    val isDiscSet: Boolean get() = files.any { it.isGame && it.extension in DISC_SET_EXTENSIONS }

    /**
     * Several self-contained ROM files for one title (`Zelda (USA).sfc` and `Zelda (Europe).sfc`):
     * alternatives rather than parts, so the user is asked which one they want.
     */
    val needsFileChoice: Boolean get() = !isDiscSet && gameFiles.size > 1

    /**
     * The one ROM file of a game RomM stores as a folder: `Bloodborne/` holding the `.pkg` plus
     * `dlc/` and `update/`, or a folder with a single file. Null for a plain file (nothing to pick
     * out: the ROM is its own file), for a disc set and for a title with several ROM files.
     * Asking the server for such a folder's content without file ids streams a zip of everything
     * in it (a 31 GB archive for Bloodborne), so this file is requested by id instead.
     */
    val singleGameFile: RomFile? get() {
        if (isDiscSet) return null
        val only = gameFiles.singleOrNull() ?: return null
        return only.takeIf { files.size > 1 || it.fileName != fsName }
    }

    /**
     * Ids to request when the server zips the game's files: the game files only, so the extras
     * (DLC, updates...) stay out of the archive. Null when there is nothing to leave out.
     */
    val gameFileIds: List<Int>? get() {
        val ids = files.filter { it.isGame }.map { it.id }
        return ids.takeIf { it.isNotEmpty() && it.size < files.size }
    }

    /** Name RomM would give the download: the game's own file, or the archive name for a multi-file game. */
    val downloadFileName: String get() {
        singleGameFile?.let { return it.fileName }
        return if (hasMultipleFiles || files.size > 1) "$fsNameNoExt.zip" else fsName
    }

    /** Key used to match local files regardless of compression: lower-case, no extension. */
    val nameKey: String get() = nameKeyOf(fsName)

    companion object {
        fun nameKeyOf(fileName: String): String {
            var s = fileName.lowercase().trim()
            // Strip one archive extension and one inner extension: "game.bin.zip" -> "game".
            for (ext in ARCHIVE_EXTS) if (s.endsWith(ext)) { s = s.removeSuffix(ext); break }
            val dot = s.lastIndexOf('.')
            if (dot > 0 && s.length - dot <= 6) s = s.substring(0, dot)
            return s
        }
        private val ARCHIVE_EXTS = listOf(".zip", ".7z", ".rar")
        /** Playlist / cue-sheet formats: a game with one of these is a set of files, not a choice. */
        private val DISC_SET_EXTENSIONS = setOf("m3u", "cue", "gdi", "ccd", "mds", "toc")
        const val GAME = "game"
    }
}

sealed interface LibrarySource {
    @Immutable data class ByPlatform(val platformId: Int, val platformSlug: String) : LibrarySource
    @Immutable data class ByCollection(val id: Int) : LibrarySource
    @Immutable data class ByVirtualCollection(val id: String) : LibrarySource
    @Immutable data class BySmartCollection(val id: Int) : LibrarySource
    @Immutable data object Search : LibrarySource
}

@Immutable
data class LibraryQuery(
    val source: LibrarySource,
    val searchTerm: String? = null,
    val sort: SortField = SortField.NAME,
    val descending: Boolean = false,
    val regions: List<String> = emptyList(),
)

@Immutable
data class LibraryMeta(
    val total: Int? = null,
    /** Letter (`#`, `A`..`Z`, other) to absolute offset, from the server. */
    val charIndex: Map<String, Int> = emptyMap(),
)

@Immutable
data class Collection(
    val kind: CollectionKind,
    val remoteId: String,
    val name: String,
    val description: String?,
    val romCount: Int,
    val coverPaths: List<String>,
    val virtualType: String?,
    val isFavorite: Boolean,
) {
    val key: String get() = "${kind.name.lowercase()}:$remoteId"
    fun coverUrls(base: String?): List<String> = if (base == null) emptyList() else coverPaths.map { UrlNormalizer.resource(base, it) }
    fun toSource(): LibrarySource = when (kind) {
        CollectionKind.USER -> LibrarySource.ByCollection(remoteId.toInt())
        CollectionKind.VIRTUAL -> LibrarySource.ByVirtualCollection(remoteId)
        CollectionKind.SMART -> LibrarySource.BySmartCollection(remoteId.toInt())
    }
}

/* ---------------- mappers ---------------- */

fun PlatformDto.toEntity(now: Long) = PlatformEntity(
    id = id,
    slug = slug,
    fsSlug = fsSlug ?: slug,
    name = customName?.takeIf { it.isNotBlank() } ?: displayName?.takeIf { it.isNotBlank() } ?: name ?: slug,
    romCount = romCount,
    firmwareCount = firmwareCount,
    sizeBytes = fsSizeBytes,
    updatedAt = now,
)

fun PlatformEntity.toModel() = Platform(id, slug, fsSlug, name, romCount, firmwareCount, sizeBytes)

private const val SEP = "\u001F" // ASCII unit separator: never appears in names
private fun List<String>.pack() = joinToString(SEP)
private fun String.unpack(): List<String> = if (isEmpty()) emptyList() else split(SEP)

fun RomDto.toEntity(json: Json, now: Long): RomEntity {
    val safeFsName = fsName ?: (fsNameNoExt?.let { n -> fsExtension?.let { "$n.$it" } ?: n }) ?: "rom_$id"
    val noExt = fsNameNoExt ?: safeFsName.substringBeforeLast('.', safeFsName)
    val files = files.map { RomFile(it.id, it.fileName, it.filePath, it.fileSizeBytes, it.md5Hash, it.sha1Hash, it.crcHash, it.category, it.isTopLevel) }
    val siblings = siblingRoms.map { Sibling(it.id, it.name, it.fsNameNoTags, it.isMainSibling) }
    return RomEntity(
        id = id,
        platformId = platformId,
        platformSlug = platformSlug ?: platformFsSlug ?: "",
        platformName = platformCustomName?.takeIf { it.isNotBlank() } ?: platformDisplayName ?: platformSlug ?: "",
        name = name?.takeIf { it.isNotBlank() } ?: fsNameNoTags ?: noExt,
        fsName = safeFsName,
        fsNameNoExt = noExt,
        fsExtension = fsExtension ?: safeFsName.substringAfterLast('.', ""),
        sizeBytes = fsSizeBytes,
        coverSmallPath = pathCoverSmall?.takeIf { it.isNotBlank() },
        coverLargePath = pathCoverLarge?.takeIf { it.isNotBlank() },
        urlCover = urlCover?.takeIf { it.isNotBlank() },
        regions = regions.pack(),
        languages = languages.pack(),
        revision = revision,
        siblingCount = siblingRoms.size,
        hasMultipleFiles = hasMultipleFiles,
        md5 = md5Hash,
        sha1 = sha1Hash,
        crc = crcHash,
        summary = summary,
        firstReleaseDate = metadatum?.firstReleaseDate,
        rating = metadatum?.averageRating,
        genres = (metadatum?.genres ?: emptyList()).pack(),
        companies = (metadatum?.companies ?: emptyList()).pack(),
        filesJson = if (files.isEmpty()) null else json.encodeToString(files),
        siblingsJson = if (siblings.isEmpty()) null else json.encodeToString(siblings),
        missingFromFs = missingFromFs,
        cachedAt = now,
    )
}

fun RomEntity.toModel(base: String?, json: Json): Rom = Rom(
    id = id,
    platformId = platformId,
    platformSlug = platformSlug,
    platformName = platformName,
    name = name,
    fsName = fsName,
    fsNameNoExt = fsNameNoExt,
    fsExtension = fsExtension,
    sizeBytes = sizeBytes,
    // Server cache first (includes user-uploaded covers), external CDN only as fallback.
    coverSmall = coverSmallPath?.let { p -> base?.let { UrlNormalizer.resource(it, p) } } ?: urlCover,
    coverLarge = coverLargePath?.let { p -> base?.let { UrlNormalizer.resource(it, p) } } ?: urlCover,
    regions = regions.unpack(),
    languages = languages.unpack(),
    revision = revision,
    siblingCount = siblingCount,
    hasMultipleFiles = hasMultipleFiles,
    md5 = md5,
    sha1 = sha1,
    crc = crc,
    summary = summary,
    firstReleaseDate = firstReleaseDate,
    rating = rating,
    genres = genres.unpack(),
    companies = companies.unpack(),
    files = filesJson?.let { runCatching { json.decodeFromString<List<RomFile>>(it) }.getOrNull() } ?: emptyList(),
    siblings = siblingsJson?.let { runCatching { json.decodeFromString<List<Sibling>>(it) }.getOrNull() } ?: emptyList(),
    missingFromFs = missingFromFs,
    urlCover = urlCover,
)

fun CollectionEntity.toModel() = Collection(kind, remoteId, name, description, romCount, coverPaths.unpack(), virtualType, isFavorite)

fun Collection.toEntity(sortOrder: Int) = CollectionEntity(
    key = key, kind = kind, remoteId = remoteId, name = name, description = description, romCount = romCount,
    coverPaths = coverPaths.pack(), virtualType = virtualType, isFavorite = isFavorite, sortOrder = sortOrder,
)
