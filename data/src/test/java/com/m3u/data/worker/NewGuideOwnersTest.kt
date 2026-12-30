package com.m3u.data.worker

import com.m3u.data.database.model.DataSource
import com.m3u.data.database.model.Playlist
import kotlin.test.Test
import kotlin.test.assertEquals

class NewGuideOwnersTest {
    private val lists = listOf("live", "vod", "series").map { type ->
        Playlist(
            title = "account",
            url = "http://tv.example.com/player_api.php?username=u&password=p&xtream_type=$type",
            source = DataSource.Xtream,
        )
    }
    private val other = Playlist(title = "m3u", url = "http://h/list.m3u", source = DataSource.M3U)

    @Test
    fun `an account just added asks for its guide once`() {
        assertEquals(listOf(lists.first().url), newGuideOwners(before = listOf(other), after = lists + other))
    }

    @Test
    fun `refreshing or having no guide asks for nothing`() {
        assertEquals(emptyList(), newGuideOwners(before = lists, after = lists))
        assertEquals(emptyList(), newGuideOwners(before = emptyList(), after = listOf(other)))
    }

    @Test
    fun `an account once saved as a plain list gets its guide too`() {
        val wrong = lists.first().copy(source = DataSource.M3U)
        assertEquals(listOf(wrong.url), newGuideOwners(before = listOf(wrong), after = lists))
    }
}
