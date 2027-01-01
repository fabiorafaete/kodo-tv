package com.m3u.smartphone.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.filter
import androidx.paging.insertHeaderItem
import androidx.paging.map as pagingMap
import androidx.work.WorkManager
import com.m3u.data.repository.programme.ChannelWithProgramme
import com.m3u.data.repository.programme.ProgrammeRepository
import com.m3u.core.foundation.wrapper.Resource
import com.m3u.core.foundation.wrapper.mapResource
import com.m3u.core.foundation.wrapper.resource
import com.m3u.data.api.TvApiDelegate
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Playlist
import com.m3u.data.database.model.isSeries
import com.m3u.data.database.model.isVod
import com.m3u.data.parser.xtream.XtreamEpisodeInfo
import com.m3u.data.reminder.ReminderRepository
import com.m3u.data.repository.channel.ChannelRepository
import com.m3u.data.repository.extension.ExtensionContributionRepository
import com.m3u.data.repository.playlist.PlaylistRepository
import com.m3u.data.repository.tv.ConnectionToTvValue
import com.m3u.data.repository.tv.TvRepository
import com.m3u.data.service.PlayerManager
import com.m3u.data.service.WatchProgress
import com.m3u.data.tv.model.RemoteDirection
import com.m3u.data.tv.model.TvInfo
import com.m3u.data.worker.SubscriptionWorker
import com.m3u.smartphone.ui.common.connect.RemoteControlSheetValue
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@HiltViewModel
@OptIn(FlowPreview::class)
class AppViewModel @Inject constructor(
    private val playlistRepository: PlaylistRepository,
    private val channelRepository: ChannelRepository,
    private val programmeRepository: ProgrammeRepository,
    private val extensionContributionRepository: ExtensionContributionRepository,
    private val workManager: WorkManager,
    private val tvRepository: TvRepository,
    private val tvApi: TvApiDelegate,
    private val playerManager: PlayerManager,
    private val reminderRepository: ReminderRepository,
) : ViewModel() {
    var searchQuery = mutableStateOf("")

    private val searchQueries = snapshotFlow { searchQuery.value }
        .map(String::trim)
        .debounce(SEARCH_DEBOUNCE_MILLIS)
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    private val searchPlaylistUrl = MutableStateFlow<String?>(null)

    /** The list being looked at. While there is one, the search stays inside it. */
    val searchPlaylist: StateFlow<Playlist?> = searchPlaylistUrl
        .flatMapLatest { url ->
            if (url == null) flowOf(null) else playlistRepository.observe(url)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), null)

    fun searchInside(playlistUrl: String?) {
        searchPlaylistUrl.value = playlistUrl
    }

    private val localSearchResults: Flow<PagingData<ChannelWithProgramme>> = combine(
        searchQueries,
        searchPlaylistUrl,
        channelRepository.leftOutOfSearch,
        ::Triple,
    )
        .flatMapLatest { (query, playlistUrl, leftOut) ->
            if (query.isBlank()) {
                flowOf(PagingData.empty())
            } else {
                Pager(
                    config = PagingConfig(
                        pageSize = 20,
                        enablePlaceholders = false,
                        prefetchDistance = 5
                    ),
                    pagingSourceFactory = { channelRepository.search(query, leftOut, playlistUrl) }
                )
                    .flow
                    .map { data ->
                        data.pagingMap { channel ->
                            withProgramme(channel)
                        }
                    }
            }
        }
        // Cache before the combine below, not after.
        //
        // A PagingData straight out of a Pager can only ever be collected once.
        // combine re-emits the latest value of every source whenever any single
        // one of them changes, and extensionSearchResults always emits twice per
        // query — an empty placeholder, then the actual results. That hands the
        // same PagingData downstream a second time, and Paging throws:
        //
        //   IllegalStateException: Attempt to collect twice from pageEventFlow
        //
        // The crash killed the process on the first keystroke, which is why
        // searching looked like it simply returned nothing.
        //
        // cachedIn turns the stream into a multicast one that tolerates being
        // collected again; the filter and insertHeaderItem below are re-applied
        // on each collection, which is exactly what we want.
        .cachedIn(viewModelScope)

    private val extensionSearchResults = searchQueries
        .mapLatestSearchResults { query ->
            val contributions = extensionContributionRepository.search(query, SEARCH_RESULT_LIMIT)
            contributions
                .map { contribution -> contribution.channel }
                .distinctBy { channel -> channel.id }
                .map { channel -> withProgramme(channel) }
        }
        .flowOn(Dispatchers.IO)

    val channels: Flow<PagingData<ChannelWithProgramme>> = combine(
        searchQueries,
        localSearchResults,
        extensionSearchResults,
        searchPlaylistUrl,
        channelRepository.contentRule,
    ) { query, local, extensionResults, playlistUrl, rule ->
        val promotedChannels = extensionResults.itemsFor(query)
            .filter { item -> playlistUrl == null || item.channel.playlistUrl == playlistUrl }
            .filter { item -> rule.allowsInSearch(item.channel.playlistUrl, item.channel.category) }
        val promotedIds = promotedChannels.mapTo(mutableSetOf()) { item -> item.channel.id }
        promotedChannels.asReversed().fold(
            local.filter { item -> item.channel.id !in promotedIds }
        ) { paging, item ->
            paging.insertHeaderItem(item = item)
        }
    }

    private suspend fun withProgramme(channel: Channel) = ChannelWithProgramme(
        channel = channel,
        programme = if (channel.relationId == null) null
        else programmeRepository.getProgrammeCurrently(channel.id),
    )

    /** A series found by the search. It has episodes to choose from, not a video of its own. */
    val series = MutableStateFlow<Channel?>(null)
    val seriesReplay = MutableStateFlow(0)
    val episodes: StateFlow<Resource<List<XtreamEpisodeInfo>>> = series
        .combine(seriesReplay) { series, _ -> series }
        .flatMapLatest { series ->
            if (series == null) flow { }
            else resource { playlistRepository.readEpisodesOrThrow(series) }
                .mapResource { it }
        }
        .stateIn(viewModelScope, SharingStarted.Lazily, Resource.Loading)

    suspend fun getEpisodeProgress(
        series: Channel,
        episodes: List<XtreamEpisodeInfo>,
    ): Map<String, WatchProgress> = playerManager.getEpisodeProgress(series, episodes)

    suspend fun isSeries(channel: Channel): Boolean =
        playlistRepository.get(channel.playlistUrl)?.isSeries == true

    suspend fun isFilm(channel: Channel): Boolean =
        playlistRepository.get(channel.playlistUrl)?.isVod == true

    private fun refreshProgrammes() {
        viewModelScope.launch {
            val playlists = playlistRepository.getAllAutoRefresh()
            playlists.forEach { playlist ->
                SubscriptionWorker.epg(
                    workManager = workManager,
                    playlistUrl = playlist.url,
                    ignoreCache = false
                )
            }
        }
    }

    var code by mutableStateOf("")
    var isConnectSheetVisible by mutableStateOf(false)
    private var connectedTv by mutableStateOf<TvInfo?>(null)
    private var connectionToTvValue by mutableStateOf<ConnectionToTvValue>(ConnectionToTvValue.Idle())
    private var connectToTvJob: Job? = null
    private val timber = Timber.tag("RemoteControlVM")

    init {
        refreshProgrammes()
        viewModelScope.launch { reminderRepository.restore() }
        tvRepository.connected
            .onEach {
                timber.d("connected tv changed: $it")
                connectedTv = it
            }
            .launchIn(viewModelScope)
    }

    val remoteControlSheetValue: RemoteControlSheetValue
        get() = connectedTv
            ?.let { RemoteControlSheetValue.DPad(it) }
            ?: RemoteControlSheetValue.Prepare(
                code = code,
                searchingOrConnecting = connectionToTvValue is ConnectionToTvValue.Searching ||
                        connectionToTvValue is ConnectionToTvValue.Connecting,
                subtitle = (connectionToTvValue as? ConnectionToTvValue.Idle)?.reason,
                timedOut = connectionToTvValue is ConnectionToTvValue.Timeout
            )

    fun checkTvCodeOnSmartphone() {
        val pin = code.toIntOrNull() ?: return
        timber.d("connect clicked, pin=$pin, previousState=${connectionToTvValue::class.simpleName}")
        connectToTvJob?.cancel()
        connectToTvJob = tvRepository
            .connectToTv(pin)
            .onEach { value ->
                timber.d("connect state: ${value::class.simpleName}, value=$value")
                connectionToTvValue = value
            }
            .launchIn(viewModelScope)
    }

    fun forgetTvCodeOnSmartphone() {
        timber.d("forget tv code")
        code = ""
        connectionToTvValue = ConnectionToTvValue.Idle()
        connectToTvJob?.cancel()
        connectToTvJob = null
        viewModelScope.launch { tvRepository.disconnectToTv() }
    }

    fun onRemoteDirection(direction: RemoteDirection) {
        timber.d("remote direction: $direction")
        viewModelScope.launch { tvApi.remoteDirection(direction.value) }
    }

    private companion object {
        const val SEARCH_DEBOUNCE_MILLIS = 300L
        const val SEARCH_RESULT_LIMIT = 50
    }
}

internal fun <T> Flow<String>.mapLatestSearchResults(
    search: suspend (query: String) -> List<T>,
): Flow<QuerySearchResults<T>> = flatMapLatest { query ->
    flow {
        emit(QuerySearchResults(query, emptyList()))
        if (query.isNotBlank()) {
            emit(QuerySearchResults(query, search(query)))
        }
    }
}

internal data class QuerySearchResults<T>(
    val query: String,
    val items: List<T>,
)

internal fun <T> QuerySearchResults<T>.itemsFor(query: String): List<T> =
    items.takeIf { this.query == query }.orEmpty()
