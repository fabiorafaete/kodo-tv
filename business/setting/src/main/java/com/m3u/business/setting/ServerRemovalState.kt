package com.m3u.business.setting

import com.m3u.data.repository.playlist.PlaylistServer

val PlaylistServer.canUpdate: Boolean get() = playlistUpdateSteps(playlists).isNotEmpty()

sealed interface ServerRemovalState {
    data object Idle : ServerRemovalState
    data class Removing(val serverKey: String) : ServerRemovalState
    data class Failed(val serverKey: String) : ServerRemovalState
}
