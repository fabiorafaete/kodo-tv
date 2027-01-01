package com.m3u.business.setting

import com.m3u.data.database.model.DataSource
import com.m3u.data.database.model.Playlist
import com.m3u.data.repository.playlist.groupByServer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaylistServerTest {
    private fun xtream(type: String, user: String = "a", host: String = "one.example") = Playlist(
        title = "tv",
        url = "http://$host:80/player_api.php?username=$user&password=p&xtream_type=$type",
        source = DataSource.Xtream,
    )

    @Test
    fun `an account is one server with channels first`() {
        val live = xtream("live")
        val movies = xtream("vod")
        val series = xtream("series")
        val server = groupByServer(listOf(series, movies, live)).single()
        assertEquals(listOf(live, movies, series), server.playlists)
        assertEquals("one.example", server.host)
        assertTrue(server.canUpdate)
    }

    @Test
    fun `other users, hosts and links are other servers`() {
        val playlists = listOf(
            xtream("live"),
            xtream("live", user = "b"),
            xtream("live", host = "two.example"),
            Playlist(title = "tv", url = "https://one.example/a.m3u"),
            Playlist(title = "tv", url = "https://one.example/b.m3u"),
        )
        assertEquals(playlists.map(::listOf), groupByServer(playlists).map { it.playlists })
    }

    @Test
    fun `a local file has no address and nothing to update`() {
        val server = groupByServer(listOf(Playlist(title = "f", url = "content://f.m3u"))).single()
        assertFalse(server.canUpdate)
        assertFalse(server.isAccount)
    }

    @Test
    fun `no playlists, no servers`() = assertEquals(emptyList(), groupByServer(emptyList()))
}
