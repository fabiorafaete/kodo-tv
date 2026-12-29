package com.m3u.business.setting

import com.m3u.data.database.model.DataSource
import com.m3u.data.database.model.Playlist
import com.m3u.data.database.model.isSeries
import com.m3u.data.database.model.isVod
import com.m3u.data.parser.xtream.XtreamInput
import java.net.URI

/**
 * What the person added once. An account is stored as up to three playlists (channels, movies and
 * series); anything else is a server of its own.
 */
data class PlaylistServer(
    /** Channels first, then movies and series. */
    val playlists: List<Playlist>,
    /** Tells servers with the same name apart; null when there is no address to show. */
    val host: String?,
) {
    init {
        require(playlists.isNotEmpty())
    }

    /** Stays the same while the playlists do; it holds the credentials, so never show or log it. */
    val key: String get() = playlists.first().url
    val title: String get() = playlists.first().title
    val source: DataSource get() = playlists.first().source
    val isAccount: Boolean get() = source == DataSource.Xtream
    val canUpdate: Boolean get() = playlistUpdateSteps(playlists).isNotEmpty()
}

fun groupByServer(playlists: Collection<Playlist>): List<PlaylistServer> = playlists
    .groupBy { playlist ->
        playlist.xtreamAccount()?.let { it.basicUrl to it.username } ?: playlist.url
    }
    .values
    .map { group ->
        val ordered = group.sortedBy { playlist ->
            when {
                playlist.isSeries -> 2
                playlist.isVod -> 1
                else -> 0
            }
        }
        PlaylistServer(playlists = ordered, host = ordered.first().host())
    }

private fun Playlist.xtreamAccount(): XtreamInput? = url
    .takeIf { source == DataSource.Xtream }
    ?.let(XtreamInput::decodeFromPlaylistUrlOrNull)

private fun Playlist.host(): String? = runCatching { URI(url).host }
    .getOrNull()
    ?.takeIf(String::isNotBlank)

sealed interface ServerRemovalState {
    data object Idle : ServerRemovalState
    data class Removing(val serverKey: String) : ServerRemovalState
    data class Failed(val serverKey: String) : ServerRemovalState
}
