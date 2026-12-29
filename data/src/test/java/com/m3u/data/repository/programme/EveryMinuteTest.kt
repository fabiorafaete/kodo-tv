package com.m3u.data.repository.programme

import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class EveryMinuteTest {
    private var now = 90_000L
    private val waits = mutableListOf<Long>()
    private val wait: suspend (Long) -> Unit = { millis ->
        waits += millis
        now += millis
    }

    @Test
    fun `reads at once and then as the clock turns the minute`() = runBlocking {
        val seen = everyMinute(now = { now }, wait = wait) { now }.take(3).toList()

        assertEquals(listOf(90_000L, 120_000L, 180_000L), seen)
        assertEquals(listOf(30_000L, 60_000L), waits)
    }

    @Test
    fun `says nothing while the same programme is on`() = runBlocking {
        val seen = everyMinute(now = { now }, wait = wait) {
            if (now < 300_000L) "news" else "film"
        }.take(2).toList()

        assertEquals(listOf("news", "film"), seen)
        assertEquals(300_000L, now)
    }
}
