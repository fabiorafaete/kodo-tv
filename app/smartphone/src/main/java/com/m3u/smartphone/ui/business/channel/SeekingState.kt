package com.m3u.smartphone.ui.business.channel

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.Player
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

/**
 * Where the person is going in the video. The player only goes there once they decide: each place on the
 * way would close the connection with the provider and open another.
 */
@Stable
internal class SeekingState(private val player: Player?) {
    /** Shown instead of the player's own position. */
    var target: Long? by mutableStateOf(null)
        private set
    var isDragging: Boolean by mutableStateOf(false)
        private set

    fun drag(position: Long) {
        isDragging = true
        target = position
    }

    fun release() {
        isDragging = false
    }

    /** Several in a row add up to a single jump. */
    fun skip(millis: Long) {
        val player = player ?: return
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: Long.MAX_VALUE
        target = ((target ?: player.currentPosition) + millis).coerceIn(0L, duration)
    }

    /** Goes to [target] once nothing else was chosen for a moment. Runs again whenever that changes. */
    suspend fun settle() {
        val chosen = target ?: return
        if (isDragging) return
        delay(GATHER)
        player?.seekTo(chosen)
        delay(SHOWN_AFTERWARDS)
        target = null
    }
}

@Composable
internal fun rememberSeekingState(player: Player?): SeekingState {
    val state = remember(player) { SeekingState(player) }
    LaunchedEffect(state, state.target, state.isDragging) { state.settle() }
    return state
}

internal const val SKIP_MILLIS = 10_000L

private val GATHER = 200.milliseconds

/** The position on the screen is read twice a second. */
private val SHOWN_AFTERWARDS = 600.milliseconds
