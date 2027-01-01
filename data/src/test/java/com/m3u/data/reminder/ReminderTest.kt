package com.m3u.data.reminder

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes

class ReminderTest {
    private val start = 100.minutes.inWholeMilliseconds
    private val url = "http://host/live/user/secret/10.ts"
    private val reminder = Reminder(
        title = "Palmeiras x Flamengo",
        start = start,
        end = start + 1,
        channelId = 1,
        channelTitle = "Canal",
        channelTag = channelTag(url),
        playlistTag = "",
    )

    @Test
    fun `reminds ten minutes before, or at the start when it is closer than that`() {
        assertEquals(90.minutes.inWholeMilliseconds, reminder.remindAt(0))
        assertEquals(start, reminder.remindAt(95.minutes.inWholeMilliseconds))
    }

    @Test
    fun `one missed while the phone was off comes at once`() {
        assertEquals(start + 5, reminder.remindAt(start + 5))
    }

    @Test
    fun `is found by the channel and the start, and keeps no password`() {
        assertEquals(reminder, listOf(reminder).find(url, start))
        assertNull(listOf(reminder).find(url, start + 1))
        assertNull(listOf(reminder).find("http://host/live/user/secret/11.ts", start))
        assertFalse("secret" in reminder.toString())
    }
}
