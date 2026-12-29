package com.m3u.data.tv.cast

import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * One video on the TV, seen as any other player: the phone's controls and the watch history work on it
 * without knowing where the picture is. Letting it go never stops the TV.
 */
@OptIn(UnstableApi::class)
internal class TvPlayer(
    private val cast: TvCast,
    private val video: TvVideo,
    scope: CoroutineScope,
) : SimpleBasePlayer(Looper.getMainLooper()) {
    private var hasEnded = false
    private var openedAt = 0L
    private val following = scope.launch { cast.report.collect { invalidateState() } }

    fun end() {
        hasEnded = true
        invalidateState()
    }

    override fun getState(): State {
        // Until the TV gets to this video, the report is about another one.
        val report = cast.report.value.takeIf { it.videoId == video.id }
            ?: TvReport(playing = true, loading = true, positionMs = video.resumeMs, live = video.live)
        val hasLength = !report.live && report.durationMs > 0L
        val item = MediaItemData.Builder(video.id)
            .setMediaItem(MediaItem.Builder().setMediaId(video.id).build())
            .setDurationUs(if (hasLength) Util.msToUs(report.durationMs) else C.TIME_UNSET)
            .setIsSeekable(hasLength)
            .setIsDynamic(report.live)
            .setLiveConfiguration(MediaItem.LiveConfiguration.UNSET.takeIf { report.live })
            .build()
        val position = if (hasLength) report.positionMs.coerceIn(0L, report.durationMs) else report.positionMs
        val state = when {
            hasEnded -> Player.STATE_ENDED
            report.loading || isWaitingForLength(report) -> Player.STATE_BUFFERING
            else -> Player.STATE_READY
        }
        val runs = report.playing && state == Player.STATE_READY
        return State.Builder()
            .setAvailableCommands(COMMANDS)
            .setPlaylist(listOf(item))
            .setCurrentMediaItemIndex(0)
            .setPlaybackState(state)
            .setPlayWhenReady(report.playing, Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
            .setContentPositionMs(
                if (runs) PositionSupplier.getExtrapolating(position, 1f)
                else PositionSupplier.getConstant(position)
            )
            .build()
    }

    /** Some lengths are only told by the TV, a moment after it starts; the controls depend on them. */
    private fun isWaitingForLength(report: TvReport): Boolean {
        if (report.loading || report.live || report.durationMs > 0L || !report.playing) return false
        val now = SystemClock.elapsedRealtime()
        if (openedAt == 0L) openedAt = now
        return now - openedAt < LENGTH_WAIT_MILLIS
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playWhenReady) hasEnded = false
        cast.setPlaying(playWhenReady)
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: @Player.Command Int,
    ): ListenableFuture<*> {
        cast.seek(if (positionMs == C.TIME_UNSET) 0L else positionMs)
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handleStop(): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handleRelease(): ListenableFuture<*> {
        following.cancel()
        return Futures.immediateVoidFuture()
    }

    private companion object {
        const val LENGTH_WAIT_MILLIS = 6_000L
        val COMMANDS: Player.Commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_PREPARE,
                Player.COMMAND_STOP,
                Player.COMMAND_RELEASE,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
                Player.COMMAND_SEEK_BACK,
                Player.COMMAND_SEEK_FORWARD,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
            )
            .build()
    }
}
