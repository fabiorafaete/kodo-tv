package com.m3u.business.foryou

import com.m3u.data.database.model.DataSource
import com.m3u.data.database.model.Playlist
import com.m3u.data.worker.playlistWorkTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ServersTest {
    private val home = listOf("live", "vod", "series").map { account("Casa", "casa", it) }
    private val spare = listOf("live", "vod").map { account("Reserva", "reserva", it) }
    private val link = Playlist(title = "Link", url = "http://host/list.m3u")
    private val guide = Playlist(title = "Guia", url = "http://host/guide.xml", source = DataSource.EPG)

    @Test
    fun `an account is one server, and a guide is none`() {
        val servers = serversOf(spare + guide + home + link, chosen = null)
        assertEquals(listOf("Casa", "Link", "Reserva"), servers.all.map { it.title })
        assertEquals(home, servers.all.first().playlists)
        assertEquals("Casa", servers.current?.title)
    }

    @Test
    fun `the chosen one stays while something of it does`() {
        val chosen = playlistWorkTag(spare.first().url)
        assertEquals("Reserva", serversOf(home + spare, chosen).current?.title)
        assertEquals("Casa", serversOf(home, chosen).current?.title)
        assertNull(serversOf(emptyList(), chosen).current)
    }

    @Test
    fun `a server added later does not take the place of the one in use`() {
        val chosen = playlistWorkTag(serversOf(spare, chosen = null).current!!.key)
        assertEquals("Reserva", serversOf(home + spare, chosen).current?.title)
    }

    @Test
    fun `two accounts of the same host are two servers`() {
        val other = account("Casa", "outra", "live")
        assertEquals(2, serversOf(home + other, chosen = null).all.size)
    }

    private fun account(title: String, user: String, type: String) = Playlist(
        title = title,
        url = "http://host/player_api.php?username=$user&password=p&xtream_type=$type",
        source = DataSource.Xtream,
    )
}
