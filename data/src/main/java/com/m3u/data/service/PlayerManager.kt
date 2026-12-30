package com.m3u.data.service

import android.graphics.Rect
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Playlist
import com.m3u.data.parser.xtream.XtreamEpisodeInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest

interface PlayerManager {
    val player: StateFlow<Player?>
    val size: StateFlow<Rect>

    val channel: StateFlow<Channel?>
    val playlist: StateFlow<Playlist?>

    val playbackState: StateFlow<@Player.State Int>
    val playbackException: StateFlow<PlaybackException?>
    val isPlaying: StateFlow<Boolean>

    val tracksGroups: StateFlow<List<Tracks.Group>>
    /** True while a dropped stream is being brought back. */
    val isReconnecting: StateFlow<Boolean>
    val cacheSpace: Flow<Long>

    fun chooseTrack(group: TrackGroup, index: Int)
    fun clearTrack(type: @C.TrackType Int)
    suspend fun play(
        command: MediaCommand,
        applyContinueWatching: Boolean = true
    )
    suspend fun replay()

    /** Ends what plays on the phone. What is on the TV goes on: only disconnecting ends that. */
    fun release()

    /** Pauses and goes on with the player's screen. The TV does not depend on it. */
    fun onScreenVisible(isVisible: Boolean)

    /** What comes before and after: the episodes of a series, or what shares the category. */
    val neighbours: StateFlow<Neighbours>
    fun clearCache()
    fun pauseOrContinue(value: Boolean)
    fun updateSpeed(race: Float)

    suspend fun recordVideo(uri: Uri)

    val cwPosition: SharedFlow<Long>
    suspend fun onResetPlayback(channelUrl: String)
    suspend fun getCwPosition(channelUrl: String): Long

    /** Where to go on with a film, or with the current episode of a series; null when finished. */
    suspend fun getContinueProgress(channel: Channel): WatchProgress?

    /** The episodes that were started, by their id. */
    suspend fun getEpisodeProgress(
        series: Channel,
        episodes: List<XtreamEpisodeInfo>,
    ): Map<String, WatchProgress>
    suspend fun getCurrentEpisode(series: Channel): XtreamEpisodeInfo?
    suspend fun setCurrentEpisode(series: Channel, episode: XtreamEpisodeInfo?)
    suspend fun reloadThumbnail(channelUrl: String): Uri?
    suspend fun syncThumbnail(channelUrl: String): Uri?
}

@Immutable
data class Neighbours(
    val previous: MediaCommand? = null,
    val next: MediaCommand? = null,
)

@Immutable
data class PlayerTrack(
    val type: @C.TrackType Int,
    val group: TrackGroup,
    val index: Int,
    val format: Format
)

@Immutable
sealed class MediaCommand(open val channelId: Int) {
    data class Common(override val channelId: Int) : MediaCommand(channelId)
    data class XtreamEpisode(
        override val channelId: Int,
        val episode: XtreamEpisodeInfo
    ) : MediaCommand(channelId)
}

val PlayerManager.tracks: Flow<Map<@C.TrackType Int, List<PlayerTrack>>>
    get() = tracksGroups.mapLatest { all ->
        // Group all tracks by their type
        all.groupBy { it.type }
            .mapValues { (_, innerGroups) ->
                // For each group, flatten the list of tracks and filter out unsupported tracks
                innerGroups.flatMap { trackGroup ->
                    List(trackGroup.length) { index ->
                        trackGroup.takeIf { it.isTrackSupported(index) }?.let {
                            PlayerTrack(
                                type = it.type,
                                group = it.mediaTrackGroup,
                                index = index,
                                format = it.getTrackFormat(index)
                            )
                        }
                    }.filterNotNull()
                }
            }
    }.flowOn(Dispatchers.IO)

val PlayerManager.currentTracks: Flow<Map<@C.TrackType Int, PlayerTrack?>>
    get() = tracksGroups.mapLatest { currentTracksGroups ->
        currentTracksGroups
            .groupBy { it.type }
            .mapValues { (_, tracksGroups) ->
                tracksGroups
                    .asSequence()
                    .mapNotNull { trackGroup ->
                        (0 until trackGroup.length)
                            .firstOrNull {
                                trackGroup.isTrackSupported(it) &&
                                        trackGroup.isTrackSelected(it)
                            }
                            ?.let {
                                PlayerTrack(
                                    type = trackGroup.type,
                                    group = trackGroup.mediaTrackGroup,
                                    index = it,
                                    format = trackGroup.getTrackFormat(it)
                                )
                            }
                    }
                    .firstOrNull()
            }
    }.flowOn(Dispatchers.IO)

/** The stream ends moments after it starts, every time: providers do this with channels off the air. */
const val ERROR_CODE_KEEPS_ENDING = PlaybackException.CUSTOM_ERROR_CODE_BASE + 1

/** On the TV, which stays connected after any of these. */
const val ERROR_CODE_TV_UNAVAILABLE = PlaybackException.CUSTOM_ERROR_CODE_BASE + 2
const val ERROR_CODE_TV_NOT_PLAYED = PlaybackException.CUSTOM_ERROR_CODE_BASE + 3
const val ERROR_CODE_TV_NOT_FETCHED = PlaybackException.CUSTOM_ERROR_CODE_BASE + 4

/** Its provider opens the video for this phone alone. */
const val ERROR_CODE_PHONE_ONLY = PlaybackException.CUSTOM_ERROR_CODE_BASE + 5
