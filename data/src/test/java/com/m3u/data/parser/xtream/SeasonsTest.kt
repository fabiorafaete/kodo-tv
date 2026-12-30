package com.m3u.data.parser.xtream

import kotlin.test.Test
import kotlin.test.assertEquals

class SeasonsTest {
    private fun episodes(vararg seasons: Int?) =
        seasons.map { XtreamEpisodeInfo(null, null, null, null, season = it) }

    @Test
    fun `only several seasons are worth a menu`() {
        assertEquals(listOf(1, 2, 10), episodes(1, 1, 2, 10, 10).seasons())
        assertEquals(emptyList(), episodes(1, 1).seasons())
        assertEquals(emptyList(), episodes().seasons())
    }

    @Test
    fun `one episode without a season is enough to show them all together`() {
        assertEquals(emptyList(), episodes(1, 2, null).seasons())
    }

    @Test
    fun `the extras are not the first season`() {
        assertEquals(1, listOf(0, 1, 2).firstSeason())
        assertEquals(3, listOf(3, 4).firstSeason())
        assertEquals(null, emptyList<Int>().firstSeason())
    }
}
