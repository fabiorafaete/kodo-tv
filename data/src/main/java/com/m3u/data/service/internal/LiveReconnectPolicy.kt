package com.m3u.data.service.internal

import androidx.media3.common.PlaybackException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Decides when a live stream that was already playing deserves another try after a network failure. */
internal class LiveReconnectPolicy(
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var attempts = 0
    private var lastAttemptAt = 0L

    /** @return how long to wait before trying again, or null to show the error. */
    fun nextDelay(errorCode: Int): Duration? {
        if (errorCode !in NETWORK_ERRORS) return null
        val time = now()
        if (time - lastAttemptAt > STABLE_AFTER.inWholeMilliseconds) attempts = 0
        val delay = DELAYS.getOrNull(attempts) ?: return null
        attempts += 1
        lastAttemptAt = time
        return delay
    }

    private companion object {
        val STABLE_AFTER = 1.minutes
        val DELAYS = listOf(1.seconds, 2.seconds, 4.seconds, 8.seconds, 15.seconds)
        val NETWORK_ERRORS = setOf(
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        )
    }
}
