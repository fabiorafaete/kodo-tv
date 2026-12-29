package com.m3u.data.tv.cast

import org.junit.Assert.assertEquals
import org.junit.Test

class TvVolumeTest {
    @Test
    fun `each press moves the volume a little`() {
        assertEquals(23, steppedVolume(20, 1))
        assertEquals(17, steppedVolume(20, -1))
    }

    @Test
    fun `the volume stays within what a TV accepts`() {
        assertEquals(100, steppedVolume(99, 1))
        assertEquals(0, steppedVolume(1, -1))
    }

    @Test
    fun `asking to show the volume does not change it`() {
        assertEquals(20, steppedVolume(20, 0))
    }
}
