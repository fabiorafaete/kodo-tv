package com.m3u.data.service.internal

import com.m3u.data.service.WatchProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchProgressTest {
    private fun minutes(value: Double) = (value * 60_000).toLong()

    @Test
    fun `a film ends with its credits`() {
        assertFalse(isNearEnd(minutes(110.0), minutes(120.0)))
        assertTrue(isNearEnd(minutes(115.5), minutes(120.0)))
    }

    @Test
    fun `a short episode is not over too early`() {
        assertFalse(isNearEnd(minutes(18.0), minutes(20.0)))
        assertTrue(isNearEnd(minutes(19.2), minutes(20.0)))
    }

    @Test
    fun `an unknown duration never ends`() {
        assertFalse(isNearEnd(minutes(10.0), -1L))
    }

    @Test
    fun `progress comes back as it was stored`() {
        listOf(
            WatchProgress(1_689_000L, 2_497_000L),
            WatchProgress(-1L, 2_497_000L, finished = true),
            WatchProgress(-1L),
        ).forEach { assertEquals(it, decodeProgress(encodeProgress(it))) }
    }

    @Test
    fun `a position stored by an older version is kept`() {
        assertEquals(WatchProgress(1_689_000L), decodeProgress("1689000"))
        assertEquals(WatchProgress(-1L), decodeProgress("-1"))
        assertEquals(WatchProgress(-1L), decodeProgress(null))
        assertEquals(WatchProgress(-1L), decodeProgress(""))
    }

    @Test
    fun `the next episode follows a whole one`() {
        assertTrue(isEpisodeOver(minutes(24.5), minutes(24.5)))
        assertFalse(isEpisodeOver(minutes(10.0), minutes(24.5)))
        assertFalse(isEpisodeOver(minutes(0.2), minutes(0.2)))
        assertFalse(isEpisodeOver(minutes(24.5), -1L))
    }
}
