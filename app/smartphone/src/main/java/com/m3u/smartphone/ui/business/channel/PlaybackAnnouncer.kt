package com.m3u.smartphone.ui.business.channel

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.media3.common.Player
import com.m3u.business.channel.PlayerState
import com.m3u.i18n.R.string
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

/** Speaks playback changes to screen readers without adding anything to the focus order. */
@Composable
internal fun PlaybackAnnouncer(state: PlayerState) {
    val view = LocalView.current
    val error = ChannelMaskUtils.playbackExceptionDisplayText(state.playerError)
    val message = when {
        error.isNotEmpty() -> error
        state.isReconnecting -> stringResource(string.feat_channel_playback_state_reconnecting)
        state.playState == Player.STATE_BUFFERING ->
            stringResource(string.feat_channel_playback_state_buffering)

        state.playState == Player.STATE_ENDED ->
            stringResource(string.feat_channel_playback_state_ended)

        state.playState != Player.STATE_READY -> ""
        !state.isPlaying -> stringResource(string.feat_channel_playback_state_paused)
        state.player?.isCurrentMediaItemLive == true ->
            stringResource(string.feat_channel_playback_state_live)

        else -> stringResource(string.feat_channel_playback_state_playing)
    }
    var announced by remember { mutableStateOf("") }
    LaunchedEffect(message) {
        // Short hiccups are not worth interrupting the person.
        delay(600.milliseconds)
        if (message.isNotEmpty() && message != announced) {
            @Suppress("DEPRECATION")
            view.announceForAccessibility(message)
        }
        announced = message
    }
}
