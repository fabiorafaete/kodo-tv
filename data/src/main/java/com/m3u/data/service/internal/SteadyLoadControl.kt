package com.m3u.data.service.internal

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.upstream.DefaultAllocator
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private const val MEBIBYTE = 1024L * 1024L
private const val MIN_BUFFER_MS = 30_000
private const val MAX_BUFFER_MS = 60_000
private const val START_MS = 1_000
private const val START_AFTER_PAUSE_MS = 4_000
private const val BACK_BUFFER_MS = 15_000

/**
 * Starts with 1 s stored and goes on after a pause with 4 s, so that one hiccup is not followed by
 * another. Keeps up to 60 s ahead and 15 s behind for instant rewind. Channels follow [liveCushion].
 *
 * Memory is bounded: past [targetBufferBytes] only the 30 s minimum keeps loading, so high bitrate
 * streams cannot push the app out of memory.
 */
@OptIn(UnstableApi::class)
internal class SteadyLoadControl : DefaultLoadControl(
    DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
    MIN_BUFFER_MS,
    MIN_BUFFER_MS,
    MAX_BUFFER_MS,
    MAX_BUFFER_MS,
    START_MS,
    START_MS,
    START_AFTER_PAUSE_MS,
    START_AFTER_PAUSE_MS,
    targetBufferBytes(Runtime.getRuntime().maxMemory()),
    true,
    true,
    BACK_BUFFER_MS,
    true,
) {
    private val window = Timeline.Window()
    private val period = Timeline.Period()
    private var pauses = 0
    private var lastPauseAt = C.TIME_UNSET

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        val pausedAt = parameters.lastRebufferRealtimeMs
        if (parameters.rebuffering && pausedAt != C.TIME_UNSET && pausedAt != lastPauseAt) {
            lastPauseAt = pausedAt
            pauses += 1
        }
        if (!isLive(parameters)) return super.shouldStartPlayback(parameters)
        val cushion = liveCushion(pauses).inWholeMicroseconds
        // A playlist only offers what is before its live edge.
        val offered = parameters.targetLiveOffsetUs.takeIf { it != C.TIME_UNSET }?.div(2)
        return parameters.bufferedDurationUs >= minOf(cushion, offered ?: cushion)
    }

    private fun isLive(parameters: LoadControl.Parameters): Boolean {
        val timeline = parameters.timeline
        val index = timeline.getIndexOfPeriod(parameters.mediaPeriodId.periodUid)
        if (index == C.INDEX_UNSET) return false
        return timeline.getWindow(timeline.getPeriod(index, period).windowIndex, window).isLive
    }
}

/**
 * A channel arrives as fast as it plays, so what is stored at the beginning is all there will ever be
 * against a slow moment of the network. Each pause shows that it was not enough: some providers send
 * several seconds at once and then nothing for up to 10 s.
 */
internal fun liveCushion(pauses: Int): Duration = when (pauses) {
    0 -> 2.seconds
    1 -> 6.seconds
    else -> 10.seconds
}

/** A quarter of the heap, within limits that suit both small and large devices. */
internal fun targetBufferBytes(maxHeapBytes: Long): Int =
    (maxHeapBytes / 4).coerceIn(32 * MEBIBYTE, 128 * MEBIBYTE).toInt()
