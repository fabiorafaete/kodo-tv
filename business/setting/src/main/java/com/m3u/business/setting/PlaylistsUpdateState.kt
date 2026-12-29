package com.m3u.business.setting

import com.m3u.data.database.model.Playlist
import com.m3u.data.database.model.epgUrlsOrXtreamXmlUrl
import com.m3u.data.database.model.refreshable

/** How the update of everything a server has is going. */
sealed interface PlaylistsUpdateState {
    data object Idle : PlaylistsUpdateState

    /** [position] starts at 1. */
    data class Running(
        val serverKey: String,
        val position: Int,
        val total: Int,
        val step: PlaylistUpdateStep,
    ) : PlaylistsUpdateState

    data class Finished(
        val serverKey: String,
        val failures: Int,
        val total: Int,
    ) : PlaylistsUpdateState
}

data class PlaylistUpdateStep(
    val playlist: Playlist,
    /** The programme guide of the playlist, instead of its channels. */
    val isGuide: Boolean,
)

/** Channels first: the guide is matched against them. */
internal fun playlistUpdateSteps(playlists: Collection<Playlist>): List<PlaylistUpdateStep> =
    playlists.filter { it.refreshable }.map { PlaylistUpdateStep(it, isGuide = false) } +
        playlists.filter { it.epgUrlsOrXtreamXmlUrl().isNotEmpty() }
            .map { PlaylistUpdateStep(it, isGuide = true) }

/**
 * One at a time: updates of the same account replace each other when queued together, and many
 * providers allow a single connection. A failure does not stop the others.
 */
internal suspend fun runPlaylistUpdates(
    serverKey: String,
    steps: List<PlaylistUpdateStep>,
    onState: (PlaylistsUpdateState) -> Unit,
    update: suspend (PlaylistUpdateStep) -> Boolean,
) {
    var failures = 0
    steps.forEachIndexed { index, step ->
        onState(PlaylistsUpdateState.Running(serverKey, index + 1, steps.size, step))
        if (!update(step)) failures += 1
    }
    onState(PlaylistsUpdateState.Finished(serverKey, failures, steps.size))
}
