package com.m3u.business.foryou

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import com.m3u.core.foundation.wrapper.Resource
import com.m3u.core.foundation.wrapper.mapResource
import com.m3u.core.foundation.wrapper.resource
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Playlist
import com.m3u.data.database.model.Programme
import com.m3u.data.parser.xtream.XtreamEpisodeInfo
import com.m3u.data.repository.channel.ChannelRepository
import com.m3u.data.repository.playlist.PlaylistRepository
import com.m3u.data.repository.playlist.PlaylistServer
import com.m3u.data.repository.programme.ProgrammeRepository
import com.m3u.data.repository.series.SeriesRepository
import com.m3u.data.service.PlayerManager
import com.m3u.data.service.WatchProgress
import com.m3u.data.worker.SubscriptionWorker
import com.m3u.data.worker.playlistWorkTag
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds

@HiltViewModel
class ForyouViewModel @Inject internal constructor(
    private val playlistRepository: PlaylistRepository,
    channelRepository: ChannelRepository,
    programmeRepository: ProgrammeRepository,
    homeReader: HomeReader,
    private val seriesRepository: SeriesRepository,
    private val serverChooser: ServerChooser,
    private val playerManager: PlayerManager,
    workManager: WorkManager,
) : ViewModel() {
    val playlists: StateFlow<Map<Playlist, Int>> = playlistRepository
        .observeAllCounts()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Lazily,
            initialValue = emptyMap()
        )

    val subscribingPlaylistUrls: StateFlow<List<String>> =
        workManager.getWorkInfosFlow(
            WorkQuery.fromStates(
                WorkInfo.State.RUNNING,
                WorkInfo.State.ENQUEUED,
            )
        )
            .combine(playlistRepository.observeAll()) { infos, playlists ->
                val urlByWorkTag = playlists.associate { playlist ->
                    playlistWorkTag(playlist.url) to playlist.url
                }
                val playlistUrls = playlists.mapTo(mutableSetOf(), Playlist::url)
                infos
                    .filter { info -> SubscriptionWorker.TAG in info.tags }
                    .mapNotNull { info ->
                        info.tags.firstNotNullOfOrNull(urlByWorkTag::get)
                            // Compatibility with work enqueued before hashed tags shipped.
                            ?: info.tags.firstOrNull { tag -> tag in playlistUrls }
                    }
                    .distinct()
            }
            .stateIn(
                scope = viewModelScope,
                initialValue = emptyList(),
                started = SharingStarted.WhileSubscribed(5_000L)
            )

    val specs = combine(
        channelRepository.observeAllUnseenFavorites(UNSEEN_AFTER),
        channelRepository.observeContinueWatchingVodAndSeries(),
        channelRepository.observePlayedRecently(),
    ) { channels, continueItems, playedRecently ->
        val cwSpecs = continueItems
            .mapNotNull { channel -> continueWith(channel) }
            .take(ROW_SIZE)
        val fallbackCw = if (cwSpecs.isEmpty()) {
            listOfNotNull(playedRecently?.let { channel -> continueWith(channel) })
        } else {
            emptyList()
        }
        (cwSpecs + fallbackCw + channels.map { channel -> Recommend.UnseenSpec(channel) })
            .take(ROW_SIZE)
    }
        .flowOn(Dispatchers.IO)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(1_000L),
            initialValue = emptyList()
        )

    private suspend fun continueWith(channel: Channel): Recommend.CwSpec? {
        val progress = playerManager.getContinueProgress(channel) ?: return null
        return Recommend.CwSpec(
            channel = channel,
            progress = progress,
            episode = playerManager.getCurrentEpisode(channel)?.title,
            isNew = seriesRepository.hasNewEpisode(channel),
        )
    }

    val servers: StateFlow<Servers> = serverChooser.observe()
        .flowOn(Dispatchers.IO)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = Servers()
        )

    fun choose(server: PlaylistServer) {
        viewModelScope.launch { serverChooser.choose(server) }
    }

    /** Null while it is being read for the first time. */
    val home: StateFlow<Home?> = combine(
        combine(serverChooser.observe(), seriesRepository.releases, ::Pair),
        // Again when the channels of a playlist arrive.
        playlistRepository.observeAllCounts(),
        channelRepository.observeAllFavorite(),
        channelRepository.observeRecentlyPlayed(PLAYED_LATELY),
        specs,
    ) { (servers, releases), counts, favourites, played, specs ->
        HomeSources(
            server = servers.current,
            releases = releases,
            counts = counts.mapKeys { (playlist, _) -> playlist.url },
            favourites = favourites,
            played = played,
            continuing = specs.filterIsInstance<Recommend.CwSpec>().mapTo(mutableSetOf()) { it.channel.id },
        )
    }
        .distinctUntilChanged()
        .let { sources ->
            var shown: String? = null
            sources.mapLatest { (server, releases, _, favourites, played, continuing) ->
                // Whoever chose another server is waiting for it.
                if (server != null && server.key == shown) delay(SETTLED)
                homeReader.readHome(server?.playlists.orEmpty(), favourites, played, continuing, releases)
                    .also { shown = server?.key }
            }
        }
        .flowOn(Dispatchers.IO)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = null,
        )

    private data class HomeSources(
        val server: PlaylistServer?,
        val releases: Map<String, List<String>>,
        val counts: Map<String, Int>,
        val favourites: List<Channel>,
        val played: List<Channel>,
        val continuing: Set<Int>,
    )

    /** What is on now, by channel id, only for the channels on the first screen. */
    val programmes: StateFlow<Map<Int, Programme>> = home
        .map { home ->
            home?.rows.orEmpty()
                .filter { it.kind == HomeRow.Kind.LIVE || it.kind == HomeRow.Kind.MIXED }
                .flatMap(HomeRow::channels)
        }
        .distinctUntilChangedBy { channels -> channels.map(Channel::id) }
        .flatMapLatest(programmeRepository::observeProgrammesCurrently)
        .flowOn(Dispatchers.IO)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = emptyMap(),
        )

    val series = MutableStateFlow<Channel?>(null)
    val seriesReplay = MutableStateFlow(0)
    val episodes: StateFlow<Resource<List<XtreamEpisodeInfo>>> = series
        .combine(seriesReplay) { series, _ -> series }
        .flatMapLatest { series ->
            if (series == null) flow { }
            else resource { playlistRepository.readEpisodesOrThrow(series) }
                .mapResource { it }
        }
        .stateIn(
            scope = viewModelScope,
            initialValue = Resource.Loading,
            // don't lose
            started = SharingStarted.Lazily
        )

    suspend fun getCurrentEpisode(series: Channel): XtreamEpisodeInfo? =
        playerManager.getCurrentEpisode(series)

    suspend fun getEpisodeProgress(
        series: Channel,
        episodes: List<XtreamEpisodeInfo>,
    ): Map<String, WatchProgress> = playerManager.getEpisodeProgress(series, episodes)

    val query = MutableStateFlow<String>("")

    suspend fun getPlaylist(playlistUrl: String): Playlist? =
        playlistRepository.get(playlistUrl)

    private companion object {
        const val PLAYED_LATELY = 60

        /** A playlist being imported changes many times a second. */
        val SETTLED = 500.milliseconds

        /** Favorites not opened for this long are suggested again. */
        val UNSEEN_AFTER = 3.days
    }
}
