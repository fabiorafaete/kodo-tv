package com.m3u.data.tv.cast

import android.content.Context
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Tells Android that the sound is on the TV. From then on the phone's volume buttons and headset work
 * on the TV wherever the person is: another screen, another app, or with the phone locked.
 */
internal class TvMediaSession(
    context: Context,
    private val cast: TvCast,
    scope: CoroutineScope,
) {
    private val volume = object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, MAX_VOLUME, cast.report.value.volume) {
        override fun onSetVolumeTo(volume: Int) = change(volume.coerceIn(0, MAX_VOLUME))

        // Zero only asks for the volume to be shown.
        override fun onAdjustVolume(direction: Int) = change(steppedVolume(cast.report.value.volume, direction))

        private fun change(target: Int) {
            if (target != cast.report.value.volume) cast.setVolume(target / MAX_VOLUME.toFloat())
            currentVolume = target
        }
    }

    private val session = MediaSession(context, "KodoTV:tv").apply {
        setPlaybackToRemote(volume)
        setCallback(
            object : MediaSession.Callback() {
                override fun onPlay() = cast.setPlaying(true)
                override fun onPause() = cast.setPlaying(false)
            }
        )
        isActive = true
    }

    val token: MediaSession.Token get() = session.sessionToken

    init {
        scope.launch {
            cast.report.map { it.volume }.distinctUntilChanged().collect { volume.currentVolume = it }
        }
        scope.launch {
            cast.report.map { it.playing }.distinctUntilChanged().collect { isPlaying ->
                session.setPlaybackState(
                    PlaybackState.Builder()
                        .setActions(
                            PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE
                        )
                        .setState(
                            if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                            PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                            1f,
                        )
                        .build()
                )
            }
        }
    }

    fun release() = session.release()
}

internal const val MAX_VOLUME = 100
private const val VOLUME_STEP = 3

/** @param direction positive to raise, negative to lower. */
internal fun steppedVolume(current: Int, direction: Int): Int =
    (current + direction.coerceIn(-1, 1) * VOLUME_STEP).coerceIn(0, MAX_VOLUME)
