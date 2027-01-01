package com.m3u.data.repository.playlist

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaylistsLeftEmptyTest {
    @Test
    fun `a playlist with channels that receives nothing is reported`() {
        assertEquals(
            setOf("live"),
            playlistsLeftEmpty(mapOf("live" to 900, "vod" to 30), received = setOf("vod")),
        )
    }

    @Test
    fun `a new playlist may be empty`() {
        assertEquals(emptySet<String>(), playlistsLeftEmpty(mapOf("live" to 0), received = emptySet()))
    }

    @Test
    fun `a playlist that receives something goes on`() {
        assertEquals(emptySet<String>(), playlistsLeftEmpty(mapOf("live" to 900), received = setOf("live")))
    }
}
