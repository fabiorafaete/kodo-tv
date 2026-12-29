package com.m3u.data.service.internal

import com.m3u.data.database.model.Channel
import com.m3u.data.parser.xtream.XtreamEpisodeInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class EpisodeListsTest {
    private val series = Channel(url = "http://provider/series/u/p/1", category = "", title = "", playlistUrl = "")
    private fun episode(id: String) = XtreamEpisodeInfo(null, null, id, null)

    @Test
    fun `tells what comes before and after, asking once`() = runBlocking {
        var asked = 0
        val lists = EpisodeLists { asked++; listOf("a", "b", "c").map(::episode) }

        assertEquals(null to episode("b"), lists.around(series, episode("a")))
        assertEquals(episode("a") to episode("c"), lists.around(series, episode("b")))
        assertEquals(1, asked)
        assertEquals(null to null, lists.around(series, episode("gone")))
    }

    @Test
    fun `finds an episode that came out meanwhile, and does without the provider`() = runBlocking {
        var answer: () -> List<XtreamEpisodeInfo> = { listOf(episode("a"), episode("b")) }
        val lists = EpisodeLists { answer() }
        lists.around(series, episode("a"))

        answer = { throw IOException() }
        assertEquals(episode("a") to null, lists.around(series, episode("b")))
        answer = { listOf("a", "b", "c").map(::episode) }
        assertEquals(episode("a") to episode("c"), lists.around(series, episode("b")))
    }

    @Test
    fun `a list that never came is an error`() {
        val lists = EpisodeLists { throw IOException() }
        assertThrows(IOException::class.java) {
            runBlocking { lists.around(series, episode("a")) }
        }
    }
}
