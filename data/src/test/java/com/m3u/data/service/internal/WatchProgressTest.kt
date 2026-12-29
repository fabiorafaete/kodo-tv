package com.m3u.data.service.internal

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
}
