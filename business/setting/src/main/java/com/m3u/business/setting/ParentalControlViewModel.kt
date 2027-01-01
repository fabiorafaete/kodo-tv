package com.m3u.business.setting

import androidx.lifecycle.ViewModel
import com.m3u.data.repository.parental.ParentalControl
import com.m3u.data.repository.parental.ParentalState
import com.m3u.data.repository.parental.PinAnswer
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

@HiltViewModel
class ParentalControlViewModel @Inject constructor(
    private val parentalControl: ParentalControl,
) : ViewModel() {
    val state: StateFlow<ParentalState> = parentalControl.state

    suspend fun create(pin: String) = parentalControl.create(pin)
    suspend fun unlock(pin: String): PinAnswer = parentalControl.unlock(pin)
    suspend fun change(current: String, new: String): PinAnswer = parentalControl.change(current, new)
    suspend fun remove(pin: String): PinAnswer = parentalControl.remove(pin)
    fun lock() = parentalControl.lock()
}
