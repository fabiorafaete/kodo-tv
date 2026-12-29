package com.m3u.smartphone.ui.common.tv

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.m3u.data.database.model.Programme
import com.m3u.data.repository.programme.ProgrammeRepository
import com.m3u.data.service.PlayerManager
import com.m3u.data.tv.cast.TvCast
import com.m3u.data.tv.cast.TvConnectResult
import com.m3u.data.tv.cast.TvDevice
import com.m3u.data.tv.cast.TvSession
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** A connection being made, or one that failed. */
@Immutable
data class TvAttempt(
    val device: TvDevice,
    val problem: TvConnectResult? = null,
)

@HiltViewModel
class TvViewModel @Inject constructor(
    private val tvCast: TvCast,
    private val playerManager: PlayerManager,
    private val programmeRepository: ProgrammeRepository,
) : ViewModel() {
    val session: StateFlow<TvSession?> = tvCast.session

    /** What is on the TV, for whoever left the player. */
    val title: StateFlow<String?> = playerManager.channel
        .map { it?.title }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), null)
    val programme: StateFlow<Programme?> = playerManager.channel
        .map { channel -> channel?.takeIf { it.relationId != null }?.id }
        .distinctUntilChanged()
        .flatMapLatest { id ->
            if (id == null) flowOf(null) else programmeRepository.observeProgrammeCurrently(id)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), null)
    val isPlaying: StateFlow<Boolean> = playerManager.isPlaying

    /** Searches the network only while the list is on screen. */
    val devices: StateFlow<List<TvDevice>> = tvCast.discover()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), emptyList())

    private val _attempt = MutableStateFlow<TvAttempt?>(null)
    val attempt: StateFlow<TvAttempt?> = _attempt.asStateFlow()

    fun connect(device: TvDevice) {
        if (_attempt.value?.problem == null && _attempt.value != null) return
        _attempt.value = TvAttempt(device)
        viewModelScope.launch {
            val result = tvCast.connect(device)
            _attempt.value = TvAttempt(device, result).takeIf { result != TvConnectResult.CONNECTED }
        }
    }

    fun forgetProblem() {
        if (_attempt.value?.problem != null) _attempt.value = null
    }

    fun disconnect() = tvCast.disconnect()

    fun playOrPause() = playerManager.pauseOrContinue(!isPlaying.value)
}
