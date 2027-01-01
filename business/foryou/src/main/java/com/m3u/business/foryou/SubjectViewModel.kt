package com.m3u.business.foryou

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.m3u.core.foundation.wrapper.Resource
import com.m3u.core.foundation.wrapper.mapResource
import com.m3u.core.foundation.wrapper.resource
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Playlist
import com.m3u.data.database.model.Programme
import com.m3u.data.parser.xtream.XtreamEpisodeInfo
import com.m3u.data.reminder.ReminderRepository
import com.m3u.data.reminder.find
import com.m3u.data.repository.match.MatchRepository
import com.m3u.data.repository.playlist.PlaylistRepository
import com.m3u.data.repository.programme.ProgrammeRepository
import com.m3u.data.service.PlayerManager
import com.m3u.data.service.WatchProgress
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import javax.inject.Inject
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

/** The categories about sports, or for kids, of the chosen server. */
@HiltViewModel
class SubjectViewModel @Inject internal constructor(
    savedStateHandle: SavedStateHandle,
    private val playlistRepository: PlaylistRepository,
    private val programmeRepository: ProgrammeRepository,
    private val matchRepository: MatchRepository,
    private val reminderRepository: ReminderRepository,
    private val playerManager: PlayerManager,
    homeReader: HomeReader,
    serverChooser: ServerChooser,
) : ViewModel() {
    val subject: Subject = Subject.valueOf(checkNotNull(savedStateHandle[SubjectNavigation.TYPE_SUBJECT]))

    private val playlists: Flow<List<Playlist>> = serverChooser.observe()
        .map { servers -> servers.current?.playlists.orEmpty() }
        .distinctUntilChanged()

    /** Null while it is being read. */
    val rows: StateFlow<List<HomeRow>?> = playlists
        .mapLatest { playlists -> homeReader.readSubject(subject, playlists) }
        .flowOn(Dispatchers.IO)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = null,
        )

    fun observeProgrammes(row: HomeRow): Flow<Map<Int, Programme>> =
        programmeRepository.observeProgrammesCurrently(row.channels)

    private val matchCategories = playlists
        .mapLatest { playlists ->
            if (subject != Subject.SPORTS) emptyMap()
            else homeReader.matchCategories(playlists)
        }
        .flowOn(Dispatchers.IO)
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), replay = 1)

    /** Asked once, since these channels change only from one day to the next. */
    private val namedMatches: Flow<List<Match>> = matchCategories.transformLatest { all ->
        emit(emptyList())
        val channels = all.flatMap { (url, categories) ->
            matchRepository.refreshChannels(url, categories.named)
        }
        val now = now()
        emit(channels.mapNotNull { it.toMatchOrNull(now, TimeZone.currentSystemDefault()) })
    }

    private val guidedMatches: Flow<List<Match>> = combine(
        matchCategories,
        // Again when a guide that was being downloaded is in place.
        programmeRepository.refreshingEpgUrls.map { it.isEmpty() }.distinctUntilChanged(),
    ) { all, _ -> all }
        .mapLatest { all ->
            all.flatMap { (url, categories) ->
                matchRepository.getVersusProgrammes(url, categories.guided)
            }.toMatches()
        }

    /** What is on or still to come. Empty when the server says nothing about matches. */
    val matches: StateFlow<List<Match>> = combine(
        namedMatches,
        guidedMatches,
        minutes(),
    ) { named, guided, now -> upcomingMatches(named, guided, now) }
        .flowOn(Dispatchers.IO)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = emptyList(),
        )

    /** The keys of the matches that have a reminder. */
    val reminded: StateFlow<Set<String>> = combine(matches, reminderRepository.reminders) { matches, reminders ->
        matches
            .filter { reminders.find(it.channel.url, it.start) != null }
            .mapTo(mutableSetOf(), Match::key)
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = emptySet(),
        )

    init {
        viewModelScope.launch {
            matchCategories.first().keys.forEach { url -> matchRepository.keepGuideFresh(url) }
        }
    }

    fun remind(match: Match) {
        viewModelScope.launch {
            reminderRepository.remind(match.channel, match.title, match.start, match.end)
        }
    }

    fun forget(match: Match) {
        viewModelScope.launch { reminderRepository.forget(match.channel, match.start) }
    }

    private fun now(): Long = Clock.System.now().toEpochMilliseconds()

    private fun minutes(): Flow<Long> = flow {
        while (true) {
            emit(now())
            delay(1.minutes)
        }
    }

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
            started = SharingStarted.Lazily,
            initialValue = Resource.Loading,
        )

    suspend fun getEpisodeProgress(
        series: Channel,
        episodes: List<XtreamEpisodeInfo>,
    ): Map<String, WatchProgress> = playerManager.getEpisodeProgress(series, episodes)
}

object SubjectNavigation {
    const val TYPE_SUBJECT = "subject"
    const val SUBJECT_ROUTE = "subject_route/{$TYPE_SUBJECT}"

    fun createSubjectRoute(subject: Subject): String = "subject_route/${subject.name}"
}
