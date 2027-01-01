package com.m3u.smartphone.ui.common.title

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.m3u.data.database.model.Channel
import com.m3u.data.repository.channel.ChannelRepository
import com.m3u.data.repository.title.TitleDetails
import com.m3u.data.repository.title.TitleDetailsRepository
import com.m3u.data.service.PlayerManager
import com.m3u.data.service.WatchProgress
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** The film whose summary is open, and what is known about films and series. */
@HiltViewModel
class TitleViewModel @Inject constructor(
    private val titleDetailsRepository: TitleDetailsRepository,
    private val channelRepository: ChannelRepository,
    private val playerManager: PlayerManager,
) : ViewModel() {
    private val opened = MutableStateFlow<Channel?>(null)

    /** Follows what the person does to it, such as making it a favourite. */
    val film: StateFlow<Channel?> = opened
        .flatMapLatest { film -> if (film == null) flowOf(null) else channelRepository.observe(film.id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), null)

    /** True once the server failed to answer about the open film. */
    val isUnavailable: StateFlow<Boolean> get() = _isUnavailable
    private val _isUnavailable = MutableStateFlow(false)

    fun open(film: Channel) {
        opened.value = film
        _isUnavailable.value = false
        viewModelScope.launch {
            val answered = titleDetailsRepository.load(film)
            if (opened.value?.id == film.id) _isUnavailable.value = !answered
        }
    }

    fun close() {
        opened.value = null
    }

    fun observeDetails(title: Channel): Flow<TitleDetails?> = titleDetailsRepository.observe(title)

    fun observeTitle(id: Int): Flow<Channel?> = channelRepository.observe(id)

    suspend fun getProgress(film: Channel): WatchProgress? = playerManager.getContinueProgress(film)

    fun favourite(film: Channel) {
        viewModelScope.launch { channelRepository.favouriteOrUnfavourite(film.id) }
    }
}
