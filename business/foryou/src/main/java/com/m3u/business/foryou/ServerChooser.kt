package com.m3u.business.foryou

import androidx.compose.runtime.Immutable
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.m3u.core.foundation.architecture.preferences.Settings
import com.m3u.data.database.model.DataSource
import com.m3u.data.database.model.Playlist
import com.m3u.data.repository.playlist.PlaylistRepository
import com.m3u.data.repository.playlist.PlaylistServer
import com.m3u.data.repository.playlist.groupByServer
import com.m3u.data.worker.playlistWorkTag
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject

@Immutable
data class Servers(
    /** By name. */
    val all: List<PlaylistServer> = emptyList(),
    /** The one whose content is on the first screen, or null when there is none. */
    val current: PlaylistServer? = null,
)

/** Remembers which server the first screen shows. */
internal class ServerChooser @Inject constructor(
    private val playlistRepository: PlaylistRepository,
    private val settings: Settings,
) {
    fun observe(): Flow<Servers> = combine(
        playlistRepository.observeAll().distinctUntilChanged(),
        settings.data.map { it[CHOSEN] }.distinctUntilChanged(),
    ) { playlists, chosen ->
        val servers = serversOf(playlists, chosen)
        // Kept from the start, so a server added later does not take its place.
        servers.current?.takeUnless { it.isChosen(chosen) }?.let { choose(it) }
        servers
    }.distinctUntilChanged()

    suspend fun choose(server: PlaylistServer) {
        settings.edit { it[CHOSEN] = playlistWorkTag(server.key) }
    }

    private companion object {
        /** A digest, because the address has the password of the person. */
        val CHOSEN = stringPreferencesKey("chosen_server")
    }
}

/** The first one is shown until another is chosen, and again if the chosen one is removed. */
internal fun serversOf(playlists: List<Playlist>, chosen: String?): Servers {
    val all = groupByServer(playlists.filter { it.source != DataSource.EPG })
        .sortedWith(compareBy({ it.title.simplified() }, PlaylistServer::key))
    // Any of its playlists will do: one of them may have been removed since.
    val current = all.find { it.isChosen(chosen) } ?: all.firstOrNull()
    return Servers(all = all, current = current)
}

internal fun PlaylistServer.isChosen(chosen: String?): Boolean =
    playlists.any { playlist -> playlistWorkTag(playlist.url) == chosen }
