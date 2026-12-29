package com.m3u.data.service.internal

import kotlin.time.Duration.Companion.seconds

/**
 * Decides when to stop repeating what ends by itself. Channels off the air are often answered with a
 * few seconds of black, which would otherwise repeat forever without a word.
 */
internal class QuickEndingPolicy(
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var generation: Long? = null
    private var readyAt = 0L
    private var quickEndings = 0

    /** Called whenever there is something to show; only the first time of each playback counts. */
    fun onReady(generation: Long) {
        if (this.generation == generation) return
        this.generation = generation
        readyAt = now()
    }

    fun shouldRepeat(generation: Long): Boolean {
        val isQuick = this.generation != generation ||
            now() - readyAt < QUICK.inWholeMilliseconds
        quickEndings = if (isQuick) quickEndings + 1 else 0
        return quickEndings < MAX_QUICK_ENDINGS
    }

    /** The person chose something, or asked for another try. */
    fun reset() {
        quickEndings = 0
    }

    private companion object {
        val QUICK = 15.seconds
        const val MAX_QUICK_ENDINGS = 3
    }
}
