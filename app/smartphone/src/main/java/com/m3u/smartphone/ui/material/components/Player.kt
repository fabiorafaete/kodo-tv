package com.m3u.smartphone.ui.material.components

import android.view.Surface
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.m3u.core.foundation.architecture.preferences.ClipMode
import com.m3u.core.foundation.ui.thenIf

@Immutable
data class PlayerState(
    val player: Player?,
    @ClipMode val clipMode: Int,
    val keepScreenOn: Boolean
) {
    var surface: Surface? by mutableStateOf(null)
}

@Composable
fun rememberPlayerState(
    player: Player?,
    @ClipMode clipMode: Int = ClipMode.ADAPTIVE,
    keepScreenOn: Boolean = true,
): PlayerState {
    return remember(
        player,
        clipMode,
        keepScreenOn
    ) {
        PlayerState(
            player,
            clipMode,
            keepScreenOn
        )
    }
}

@OptIn(UnstableApi::class)
@Composable
fun Player(
    state: PlayerState,
    modifier: Modifier = Modifier,
    /** Whether the last picture stays while one video gives way to another, instead of a black screen. */
    keepsLastPicture: Boolean = false,
) {
    val player = state.player
    val clipMode = state.clipMode

    AndroidView(
        // Not on the PlayerView: composed while the window is still attaching, it would join it
        // with the flag already set, and Android only acts on the flag when it changes.
        modifier = modifier.thenIf(state.keepScreenOn) { Modifier.keepScreenOn() },
        factory = { context ->
            PlayerView(context).apply {
                useController = false
                videoSurfaceView
            }
        },
        update = { view ->
            view.apply {
                setKeepContentOnPlayerReset(keepsLastPicture)
                this.player = player
                resizeMode = when (clipMode) {
                    ClipMode.ADAPTIVE -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                    ClipMode.CLIP -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    ClipMode.STRETCHED -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
            }
        },
        onRelease = {
            it.player = null
        }
    )
}
