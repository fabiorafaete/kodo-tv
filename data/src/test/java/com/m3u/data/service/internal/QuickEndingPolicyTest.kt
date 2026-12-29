package com.m3u.data.service.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class QuickEndingPolicyTest {
    private var time = 1_000_000L
    private val policy = QuickEndingPolicy(now = { time })
    private var generation = 0L

    private fun playFor(millis: Long): Boolean {
        generation += 1
        policy.onReady(generation)
        time += millis
        return policy.shouldRepeat(generation)
    }

    @Test
    fun `gives up on a clip that keeps ending at once`() {
        assertEquals(listOf(true, true, false), List(3) { playFor(4_000L) })
    }

    @Test
    fun `what plays for a while may repeat forever`() {
        assertTrue(List(10) { playFor(60_000L) }.all { it })
    }

    @Test
    fun `playing for a while forgives earlier endings`() {
        repeat(2) { playFor(4_000L) }
        assertTrue(playFor(60_000L))
        assertTrue(playFor(4_000L))
    }

    @Test
    fun `buffering again does not restart the count`() {
        policy.onReady(1L)
        time += 20_000L
        policy.onReady(1L)
        repeat(3) { assertTrue(policy.shouldRepeat(1L)) }
    }

    @Test
    fun `asking again gives it new chances`() {
        repeat(3) { playFor(4_000L) }
        policy.reset()
        assertTrue(playFor(4_000L))
    }
}
