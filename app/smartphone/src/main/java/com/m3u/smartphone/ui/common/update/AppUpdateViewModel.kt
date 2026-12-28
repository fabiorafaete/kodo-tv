package com.m3u.smartphone.ui.common.update

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.m3u.data.update.AppUpdateManager
import com.m3u.data.update.AppUpdateState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@HiltViewModel
class AppUpdateViewModel @Inject constructor(
    private val manager: AppUpdateManager,
) : ViewModel() {
    val state: StateFlow<AppUpdateState> = manager.state
    val isEnabled: Boolean get() = manager.isEnabled

    private var download: Job? = null

    fun check(onResult: (Boolean?) -> Unit = {}) {
        viewModelScope.launch { onResult(manager.check()) }
    }

    fun download() {
        download?.cancel()
        download = viewModelScope.launch { manager.download() }
    }

    fun install() {
        viewModelScope.launch { manager.install() }
    }

    fun cancel() {
        download?.cancel()
    }

    fun dismiss() = manager.dismiss()
}
