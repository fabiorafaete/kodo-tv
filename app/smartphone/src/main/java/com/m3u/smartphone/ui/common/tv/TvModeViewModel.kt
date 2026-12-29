package com.m3u.smartphone.ui.common.tv

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.m3u.data.tv.mode.TvConnectResult
import com.m3u.data.tv.mode.TvDevice
import com.m3u.data.tv.mode.TvModeManager
import com.m3u.data.tv.mode.TvSession
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@Immutable
sealed interface TvModeStep {
    data object Choose : TvModeStep
    data object Preparing : TvModeStep
    data class Connecting(val device: TvDevice) : TvModeStep
    data class EnterCode(val device: TvDevice) : TvModeStep
    /** Only the address, for any browser of the network. [problem] is null once it is ready. */
    data class Browser(val problem: TvConnectResult?) : TvModeStep
    data class Finished(val device: TvDevice, val result: TvConnectResult) : TvModeStep
}

@HiltViewModel
class TvModeViewModel @Inject constructor(
    private val tvMode: TvModeManager,
) : ViewModel() {
    val session: StateFlow<TvSession?> = tvMode.session

    /** Searches the network only while the sheet is on screen. */
    val devices: StateFlow<List<TvDevice>> = tvMode.discover()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), emptyList())

    private val _step = MutableStateFlow<TvModeStep>(TvModeStep.Choose)
    val step: StateFlow<TvModeStep> = _step.asStateFlow()

    private var connection: Job? = null
    private var pendingCode: CompletableDeferred<String?>? = null

    fun connect(device: TvDevice) {
        connection?.cancel()
        _step.value = TvModeStep.Connecting(device)
        connection = viewModelScope.launch {
            val result = tvMode.connect(device) {
                val answer = CompletableDeferred<String?>()
                pendingCode = answer
                _step.value = TvModeStep.EnterCode(device)
                answer.await().also { _step.value = TvModeStep.Connecting(device) }
            }
            _step.value = TvModeStep.Finished(device, result)
        }
    }

    fun openInBrowser() {
        connection?.cancel()
        _step.value = TvModeStep.Preparing
        connection = viewModelScope.launch { _step.value = TvModeStep.Browser(tvMode.start()) }
    }

    fun submitCode(code: String) {
        pendingCode?.complete(code)
    }

    /** Back to the list; a running TV session is left alone. */
    fun reset() {
        connection?.cancel()
        connection = null
        pendingCode = null
        _step.value = TvModeStep.Choose
    }

    fun stop() {
        reset()
        tvMode.stop()
    }
}
