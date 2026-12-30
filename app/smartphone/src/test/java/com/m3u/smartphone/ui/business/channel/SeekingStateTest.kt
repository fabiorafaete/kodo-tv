package com.m3u.smartphone.ui.business.channel

import androidx.media3.common.Player
import kotlinx.coroutines.runBlocking
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SeekingStateTest {
    private val sought = mutableListOf<Long>()
    private val player = Proxy.newProxyInstance(
        Player::class.java.classLoader,
        arrayOf(Player::class.java),
    ) { _, method, args ->
        when (method.name) {
            "getDuration" -> 100_000L
            "getCurrentPosition" -> 50_000L
            "seekTo" -> {
                sought += args.last() as Long
                Unit
            }
            else -> error(method.name)
        }
    } as Player
    private val seeking = SeekingState(player)

    @Test
    fun `the player waits for the finger to leave the bar`() = runBlocking {
        seeking.drag(10_000L)
        seeking.settle()
        seeking.drag(90_000L)
        seeking.settle()
        assertEquals(emptyList(), sought)
        assertEquals(90_000L, seeking.target)

        seeking.release()
        seeking.settle()
        assertEquals(listOf(90_000L), sought)
        assertNull(seeking.target)
    }

    @Test
    fun `several skips are one jump inside the video`() = runBlocking {
        repeat(3) { seeking.skip(SKIP_MILLIS) }
        assertEquals(80_000L, seeking.target)
        repeat(3) { seeking.skip(SKIP_MILLIS) }
        seeking.settle()
        assertEquals(listOf(100_000L), sought)

        repeat(9) { seeking.skip(-SKIP_MILLIS) }
        assertEquals(0L, seeking.target)
    }
}
