package com.m3u.data.repository.playlist

import kotlin.test.Test
import kotlin.test.assertEquals

class XtreamStreamIdTest {
    @Test
    fun `a channel is the same in any format`() {
        listOf(
            "http://tv.example.com:8080/live/user/pa.ss/293.ts",
            "http://tv.example.com:8080/live/user/pa.ss/293.m3u8",
            "http://tv.example.com:8080/user/pa.ss/293",
        ).forEach { assertEquals("293", it.xtreamStreamId(), it) }
    }
}
