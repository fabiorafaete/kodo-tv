package com.m3u.data.service.internal

import androidx.media3.common.PlaybackException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class LivePlaybackPolicyTest {
    private val network = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED

    @Test
    fun `waits longer each time and then gives up`() {
        val policy = LiveReconnectPolicy(now = { 1_000_000L })
        assertEquals(
            listOf(1.seconds, 2.seconds, 4.seconds, 8.seconds, 15.seconds, null),
            List(6) { policy.nextDelay(network) },
        )
    }

    @Test
    fun `starts over after playing steadily`() {
        var time = 1_000_000L
        val policy = LiveReconnectPolicy(now = { time })
        repeat(6) { policy.nextDelay(network) }
        time += 61_000L
        assertNotNull(policy.nextDelay(network))
    }

    @Test
    fun `other failures are shown right away`() {
        val policy = LiveReconnectPolicy()
        assertNull(policy.nextDelay(PlaybackException.ERROR_CODE_DECODING_FAILED))
    }

    @Test
    fun `only a quick refusal is worth asking again`() {
        assertFalse(isFinalRefusal(waited = 1.seconds))
        assertTrue(isFinalRefusal(waited = 20.seconds))
    }

    @Test
    fun `a channel that paused stores more, up to a limit`() {
        assertEquals(
            listOf(2.seconds, 6.seconds, 10.seconds, 10.seconds),
            List(4) { liveCushion(pauses = it) },
        )
    }

    @Test
    fun `buffer follows the heap within limits`() {
        val mebibyte = 1024L * 1024L
        assertEquals(32 * mebibyte, targetBufferBytes(64 * mebibyte).toLong())
        assertEquals(64 * mebibyte, targetBufferBytes(256 * mebibyte).toLong())
        assertEquals(128 * mebibyte, targetBufferBytes(4096 * mebibyte).toLong())
    }
}
