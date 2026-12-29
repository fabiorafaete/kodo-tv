package com.m3u.business.channel

import android.annotation.SuppressLint
import android.media.AudioManager
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import com.m3u.core.foundation.wrapper.Sort
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.DataSource
import com.m3u.data.database.model.Playlist
import com.m3u.data.database.model.Programme
import com.m3u.data.database.model.ProgrammeRange
import com.m3u.data.database.model.isSeries
import com.m3u.data.database.model.isVod
import com.m3u.data.repository.channel.ChannelRepository
import com.m3u.data.repository.playlist.PlaylistRepository
import com.m3u.data.repository.programme.ChannelWithProgramme
import com.m3u.data.repository.programme.ProgrammeRepository
import com.m3u.data.repository.programme.withProgrammes
import com.m3u.data.service.MediaCommand
import com.m3u.data.service.Neighbours
import com.m3u.data.service.PlayerManager
import com.m3u.data.service.PlayerTrack
import com.m3u.data.service.currentTracks
import com.m3u.data.service.tracks
import com.m3u.data.tv.cast.TvCast
import com.m3u.data.tv.cast.TvSession
import com.m3u.data.worker.ProgrammeReminder
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

@HiltViewModel
class ChannelViewModel @Inject constructor(
    private val playlistRepository: PlaylistRepository,
    private val channelRepository: ChannelRepository,
    private val playerManager: PlayerManager,
    private val audioManager: AudioManager,
    private val programmeRepository: ProgrammeRepository,
    private val workManager: WorkManager,
    private val tvCast: TvCast,
) : ViewModel() {

    /**
     * it is not real-time position but last played position.
     */
    var cwPosition: Long by mutableLongStateOf(-1L)
        private set

    private val cwPositionConsumer = CwPositionConsumer(
        flow = playerManager.cwPosition,
        coroutineScope = viewModelScope
    ) {
        this@ChannelViewModel.cwPosition = it
    }

    fun onResetPlayback() {
        val channelUrl = channel.value?.url ?: return
        viewModelScope.launch {
            playerManager.onResetPlayback(channelUrl)
        }
    }

    fun onMaskStateChanged(visible: Boolean) {
        if (!visible) {
            cwPositionConsumer.notifyConsumed()
        }
    }


    private val _volume: MutableStateFlow<Float> by lazy {
        MutableStateFlow(
            with(audioManager) {
                getStreamVolume(AudioManager.STREAM_MUSIC) * 1f / getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            }
        )
    }

    /** The TV the picture is on, if any. */
    val tv: StateFlow<TvSession?> = tvCast.session

    /** Of whatever is playing: the TV or the phone. */
    val volume: StateFlow<Float> = combine(
        _volume,
        tvCast.session,
        tvCast.report,
    ) { phone, tv, report -> if (tv == null) phone else report.volume / 100f }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = _volume.value
        )

    val channel: StateFlow<Channel?> = playerManager.channel
    val playlist: StateFlow<Playlist?> = playerManager.playlist

    val neighbours: StateFlow<Neighbours> = playerManager.neighbours

    val isSeriesPlaylist: Flow<Boolean> = playlist.map { it?.isSeries ?: false }

    val isProgrammeSupported: Flow<Boolean> = playlist.map {
        it ?: return@map false
        if (it.isSeries || it.isVod) return@map false
        when (it.source) {
            DataSource.Xtream -> true
            DataSource.M3U -> it.epgUrls.isNotEmpty()
            else -> false
        }
    }

    val tracks: Flow<Map<@C.TrackType Int, List<PlayerTrack>>> = playerManager.tracks

    val currentTracks: Flow<Map<@C.TrackType Int, PlayerTrack?>> = playerManager.currentTracks

    fun chooseTrack(track: PlayerTrack) {
        playerManager.chooseTrack(
            group = track.group,
            index = track.index
        )
    }

    fun clearTrack(type: @C.TrackType Int) {
        playerManager.clearTrack(type)
    }

    // channel playing state
    val playerState: StateFlow<PlayerState> = combine(
        playerManager.player,
        playerManager.playbackState,
        playerManager.size,
        playerManager.playbackException,
        playerManager.isPlaying
    ) { player, playState, videoSize, playbackException, isPlaying ->
        PlayerState(
            playState = playState,
            videoSize = videoSize,
            playerError = playbackException,
            player = player,
            isPlaying = isPlaying
        )
    }
        .combine(playerManager.isReconnecting) { state, isReconnecting ->
            state.copy(isReconnecting = isReconnecting)
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = PlayerState()
        )

    fun onFavorite() {
        viewModelScope.launch {
            val id = channel.value?.id ?: return@launch
            channelRepository.favouriteOrUnfavourite(id)
        }
    }

    fun onVolume(target: Float) {
        if (tvCast.session.value != null) {
            tvCast.setVolume(target)
            return
        }
        _volume.update { target }
        val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audioManager.setStreamVolume(
            AudioManager.STREAM_MUSIC,
            (target * maxVolume).roundToInt(),
            AudioManager.FLAG_VIBRATE
        )
    }

    fun getPreviousChannel() = play(neighbours.value.previous)

    fun getNextChannel() = play(neighbours.value.next)

    private fun play(command: MediaCommand?) {
        command ?: return
        viewModelScope.launch { playerManager.play(command) }
    }

    fun disconnectTv() = tvCast.disconnect()

    fun destroy() {
        runCatching { playerManager.release() }
    }

    fun onScreenVisible(isVisible: Boolean) = playerManager.onScreenVisible(isVisible)

    val programmeReminderIds: StateFlow<List<Int>> = workManager.getWorkInfosFlow(
        WorkQuery.fromStates(
            WorkInfo.State.ENQUEUED
        )
    )
        .map { infos: List<WorkInfo> ->
            infos
                .filter { ProgrammeReminder.TAG in it.tags }
                .mapNotNull { info -> ProgrammeReminder.readProgrammeId(info.tags) }
        }
        .stateIn(
            scope = viewModelScope,
            initialValue = emptyList(),
            started = SharingStarted.Lazily
        )

    fun onRemindProgramme(programme: Programme) {
        ProgrammeReminder(
            workManager = workManager,
            programmeId = programme.id,
            programmeStart = programme.start
        )
    }

    @SuppressLint("RestrictedApi")
    fun onCancelRemindProgramme(programme: Programme) {
        viewModelScope.launch(Dispatchers.IO) {
            val infos = workManager
                .getWorkInfos(WorkQuery.fromStates(WorkInfo.State.ENQUEUED))
                .get()
                .filter { ProgrammeReminder.TAG in it.tags }
                .filter { info -> ProgrammeReminder.readProgrammeId(info.tags) == programme.id }
            infos.forEach {
                workManager.cancelWorkById(it.id)
            }
        }
    }

    // the channels which is in the same category with the current channel
    // or the episodes which is in the same series.
    val pagingChannels: Flow<PagingData<ChannelWithProgramme>> = playlist.flatMapLatest { playlist ->
        playlist ?: return@flatMapLatest flowOf(PagingData.empty())
        Pager(PagingConfig(10)) {
            channelRepository.pagingAllByPlaylistUrl(
                playlist.url,
                channel.value?.category.orEmpty(),
                "",
                Sort.UNSPECIFIED
            )
        }
            .flow
    }
        .cachedIn(viewModelScope)
        .withProgrammes(
            playlist
                .map { it?.url }
                .distinctUntilChanged()
                .flatMapLatest { url ->
                    if (url == null) flowOf(emptyMap())
                    else programmeRepository.observeProgrammesCurrently(url)
                }
        )

    /** What is on the open channel now, if its guide says so. */
    val programmeNow: StateFlow<Programme?> = channel
        .map { channel -> channel?.takeIf { it.relationId != null }?.id }
        .distinctUntilChanged()
        .flatMapLatest { id ->
            if (id == null) flowOf(null) else programmeRepository.observeProgrammeCurrently(id)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), null)

    val programmes: Flow<PagingData<Programme>> = channel.flatMapLatest { channel ->
        channel ?: return@flatMapLatest flowOf(PagingData.empty())
        val relationId = channel.relationId ?: return@flatMapLatest flowOf(PagingData.empty())
        val playlist = channel.playlistUrl.let { playlistRepository.get(it) }
        playlist ?: return@flatMapLatest flowOf(PagingData.empty())
        programmeRepository.pagingProgrammes(
            playlistUrl = playlist.url,
            relationId = relationId
        )
            .cachedIn(viewModelScope)
    }

    private val defaultProgrammeRange: ProgrammeRange
        get() = with(Clock.System.now()) {
            ProgrammeRange(
                this.minus(2.hours).toEpochMilliseconds(),
                this.plus(6.hours).toEpochMilliseconds()
            )
        }

    val programmeRange: StateFlow<ProgrammeRange> = channel.flatMapLatest { channel ->
        channel ?: return@flatMapLatest flowOf(defaultProgrammeRange)
        val relationId = channel.relationId ?: return@flatMapLatest flowOf(defaultProgrammeRange)
        programmeRepository
            .observeProgrammeRange(channel.playlistUrl, relationId)
            .map {
                it
                    .spread(ProgrammeRange.Spread.Increase(5.minutes, 1.hours + 5.minutes))
                    .spread(ProgrammeRange.Spread.Absolute(8.hours))
            }
    }
        .stateIn(
            scope = viewModelScope,
            initialValue = defaultProgrammeRange,
            started = SharingStarted.WhileSubscribed(5_000L)
        )

    fun onSpeedUpdated(race: Float) {
        playerManager.updateSpeed(race)
    }

    fun recordVideo(uri: Uri) {
        viewModelScope.launch {
            playerManager.recordVideo(uri)
        }
    }
}
