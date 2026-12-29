package com.m3u.data.repository.playlist

import kotlin.test.Test
import kotlin.test.assertEquals

class SeasonsInOrderTest {
    @Test
    fun `the second season comes before the tenth and what has no number comes last`() {
        val episodes = linkedMapOf(
            "10" to listOf("s10e1"),
            "specials" to listOf("extra"),
            "2" to listOf("s2e1", "s2e2"),
            "1" to listOf("s1e1"),
        )

        assertEquals(listOf("s1e1", "s2e1", "s2e2", "s10e1", "extra"), seasonsInOrder(episodes))
    }

    @Test
    fun `a series without episodes stays empty`() {
        assertEquals(emptyList(), seasonsInOrder(emptyMap<String, List<String>>()))
    }
}
