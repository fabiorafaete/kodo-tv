package com.m3u.smartphone.ui.business.channel

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.media3.common.Player
import com.m3u.business.channel.PlayerState
import kotlinx.coroutines.delay

/** Shown only while nothing is playing. [PlaybackAnnouncer] tells screen readers about it. */
@Composable
internal fun PlaybackLoadingBar(state: PlayerState, modifier: Modifier = Modifier) {
    val isLoading = state.playerError == null && state.playState == Player.STATE_BUFFERING
    var isVisible by remember { mutableStateOf(false) }
    LaunchedEffect(isLoading) {
        if (isLoading) delay(LOADING_DELAY_MILLIS)
        isVisible = isLoading
    }
    if (isVisible && isLoading) {
        LinearProgressIndicator(
            modifier = modifier
                .fillMaxWidth(0.5f)
                .clearAndSetSemantics { }
        )
    }
}
