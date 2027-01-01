package com.m3u.data.repository.programme

import com.m3u.data.database.model.Programme
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

class ProgrammeNoticeTest {
    @Test
    fun `an entry for the whole day is a notice`() {
        assertTrue(lasting(23.hours + 59.minutes).isNotice())
    }

    @Test
    fun `a long broadcast is still a programme`() {
        assertFalse(lasting(45.minutes).isNotice())
        assertFalse(lasting(6.hours).isNotice())
    }

    private fun lasting(length: Duration) = Programme(
        channelId = "c",
        epgUrl = "",
        start = 1_000L,
        end = 1_000L + length.inWholeMilliseconds,
        title = "Esportes PPV",
        description = "",
        categories = emptyList(),
    )
}
