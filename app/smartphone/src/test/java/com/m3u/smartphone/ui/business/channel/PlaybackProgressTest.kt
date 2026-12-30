package com.m3u.smartphone.ui.business.channel

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.abs

class PlaybackProgressTest {
    private val episode = 2_497_000L

    @Test
    fun `an episode is read in percents`() {
        assertEquals(67, PlaybackProgress.wholePercent(1_689_000L, episode))
        assertEquals(67.6f, PlaybackProgress.percent(1_689_000f, episode), 0.1f)
    }

    @Test
    fun `it stays inside the video`() {
        assertEquals(0, PlaybackProgress.wholePercent(-1L, episode))
        assertEquals(99, PlaybackProgress.wholePercent(episode - 1, episode))
        assertEquals(100, PlaybackProgress.wholePercent(episode + 500, episode))
    }

    @Test
    fun `an unknown duration is the beginning`() {
        assertEquals(0, PlaybackProgress.wholePercent(5_000L, -1L))
        assertEquals(0f, PlaybackProgress.percent(5_000f, 0L), 0f)
        assertEquals(0L, PlaybackProgress.position(50f, -1L))
    }

    @Test
    fun `a long film still goes to the chosen second`() {
        val film = 4 * 60 * 60 * 1000L
        for (chosen in 0L..film step 61_000L) {
            val back = PlaybackProgress.position(PlaybackProgress.percent(chosen.toFloat(), film), film)
            assert(abs(back - chosen) < 100L) { "$chosen became $back" }
        }
    }
}
