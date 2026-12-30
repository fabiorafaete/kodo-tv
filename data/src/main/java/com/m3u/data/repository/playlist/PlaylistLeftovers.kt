package com.m3u.data.repository.playlist

import com.m3u.data.database.model.DataSource
import com.m3u.data.database.model.Playlist
import com.m3u.data.database.model.epgUrlsOrXtreamXmlUrl
import com.m3u.data.database.model.type
import com.m3u.data.worker.playlistWorkTag
import java.io.File

/**
 * The guides that no playlist uses any more. The ones the person added stay, and so does everything when the
 * guide of some playlist cannot be told: a guide kept for nothing is better than one that goes missing.
 */
internal fun unusedGuides(stored: List<String>, playlists: List<Playlist>): List<String> {
    val used = playlists.flatMapTo(HashSet()) { playlist ->
        val ofPlaylist = runCatching { playlist.epgUrlsOrXtreamXmlUrl() }.getOrElse { return emptyList() }
        ofPlaylist + playlist.epgUrls + playlist.url
    }
    return stored.filterNot(used::contains)
}

/** What the synchronisation remembers of each account, addresses with the password included. */
internal object XtreamSyncFiles {
    private const val MANIFEST_SUFFIX = ".manifest"
    private const val DELTA_PREFIX = "xtream_rust_"

    fun manifest(directory: File, livePlaylistUrl: String): File =
        File(directory, manifestName(livePlaylistUrl))

    fun manifestName(livePlaylistUrl: String): String = playlistWorkTag(livePlaylistUrl) + MANIFEST_SUFFIX

    fun createDelta(cacheDirectory: File): File {
        deleteDeltas(cacheDirectory)
        return File.createTempFile(DELTA_PREFIX, ".tsv", cacheDirectory)
    }

    /** An import that was interrupted leaves its file behind. Never call it while one is running. */
    fun deleteDeltas(cacheDirectory: File) {
        cacheDirectory.listFiles()
            ?.filter { it.isFile && it.name.startsWith(DELTA_PREFIX) }
            ?.forEach(File::delete)
    }

    /** Losing the manifest of a list that stays would only make its next import a complete one. */
    fun deleteUnusedManifests(directory: File, playlists: List<Playlist>) {
        unusedManifests(directory.list().orEmpty().toList(), playlists)
            .forEach { name -> File(directory, name).delete() }
    }

    fun unusedManifests(names: List<String>, playlists: List<Playlist>): List<String> = names - playlists
        .filter { it.source == DataSource.Xtream && it.type == DataSource.Xtream.TYPE_LIVE }
        .mapTo(HashSet()) { manifestName(it.url) }
}
