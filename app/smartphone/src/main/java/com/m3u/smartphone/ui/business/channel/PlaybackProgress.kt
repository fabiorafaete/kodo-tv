package com.m3u.smartphone.ui.business.channel

import kotlin.math.roundToLong

/** How far into a video, from 0 to 100. */
internal object PlaybackProgress {
    val RANGE = 0f..100f

    fun percent(position: Float, duration: Long): Float =
        if (duration <= 0L) 0f
        else (position / duration * 100f).coerceIn(RANGE)

    /** Rounded down, so that it only reaches 100 at the end. */
    fun wholePercent(position: Long, duration: Long): Int =
        if (duration <= 0L) 0
        else (position.coerceIn(0L, duration) * 100L / duration).toInt()

    fun position(percent: Float, duration: Long): Long =
        (percent.toDouble() / 100.0 * duration.coerceAtLeast(0L)).roundToLong()
}
