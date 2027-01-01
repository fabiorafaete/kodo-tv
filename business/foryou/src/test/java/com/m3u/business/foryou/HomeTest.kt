package com.m3u.business.foryou

import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Programme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HomeTest {
    @Test
    fun `finds sports by the names servers use`() {
        listOf("ESPORTES", "Canais | Esportes HD", "SPORTV", "⚽ PREMIERE FC", "ESPN", "Fórmula 1")
            .forEach { assertTrue(CategoryNames.isSports(it), it) }
        listOf("Transporte", "Notícias", "Abertos", "Esportes +18")
            .forEach { assertFalse(CategoryNames.isSports(it), it) }
    }

    @Test
    fun `finds what is for kids and never what is for adults`() {
        listOf("INFANTIL", "Filmes | Infantis", "Kids", "Desenhos", "Animação", "Crianças")
            .forEach { assertTrue(CategoryNames.isKids(it), it) }
        listOf("Desenhos Adultos", "Kids XXX", "Ação", "Animes")
            .forEach { assertFalse(CategoryNames.isKids(it), it) }
    }

    @Test
    fun `knows adult categories without taking others for them`() {
        listOf("ADULTOS", "XXX", "Canais +18", "18+", "[Adulto] 24h", "Filmes 18 +")
            .forEach { assertTrue(CategoryNames.isAdult(it), it) }
        listOf("Adult Swim", "Filmes 2018", "Canal 180", "Essex", "Jovens")
            .forEach { assertFalse(CategoryNames.isAdult(it), it) }
    }

    @Test
    fun `finds releases`() {
        listOf("Lançamentos", "FILMES | LANÇAMENTOS 2026", "Novidades", "Novos Episódios")
            .forEach { assertTrue(CategoryNames.isReleases(it), it) }
        listOf("Ação", "Clássicos").forEach { assertFalse(CategoryNames.isReleases(it), it) }
    }

    @Test
    fun `the versions of a channel are one choice`() {
        val titles = listOf("Globo SP FHD", "Globo SP HD", "Globo SP [H265]", "Globo RJ HD", "4K")
        val shown = titles.mapIndexed { id, title -> channel(id, title) }.distinctVersions()
        assertEquals(listOf("Globo SP FHD", "Globo RJ HD", "4K"), shown.map(Channel::title))
    }

    @Test
    fun `tells an event from a repeated one`() {
        listOf("Flamengo x Palmeiras", "Futebol: Brasil X Chile", "Lakers vs. Bulls", "Carnaval ao vivo")
            .forEach { assertTrue(programme(it).isEvent(), it) }
        listOf("Flamengo x Palmeiras (Reprise)", "Jornal da Noite", "Xuxa", "Max")
            .forEach { assertFalse(programme(it).isEvent(), it) }
    }

    @Test
    fun `someone who never watched anything sees the first channels`() {
        val first = List(20) { channel(it, "Canal ${'a' + it}") }
        assertEquals(first.take(8), pickLiveChannels(emptyList(), emptyList(), first, emptyMap()))
    }

    @Test
    fun `known channels come first and leave room for events`() {
        val familiar = List(6) { channel(it, "Conhecido ${'a' + it}") }
        val events = listOf(channel(50, "Evento"))
        val first = List(20) { channel(100 + it, "Canal ${'a' + it}") }
        val ids = pickLiveChannels(familiar, events, first, emptyMap()).map(Channel::id)
        assertEquals(listOf(0, 1, 2, 3, 50, 100, 101, 102), ids)
    }

    @Test
    fun `the same programme takes one place while there are others`() {
        val first = List(9) { channel(it, "Canal ${'a' + it}") }
        val programmes = mapOf("0" to programme("Jornal"), "1" to programme("Jornal"))
        val ids = pickLiveChannels(emptyList(), emptyList(), first, programmes).map(Channel::id)
        assertEquals(listOf(0, 2, 3, 4, 5, 6, 7, 8), ids)
        assertEquals(
            listOf(0, 2, 1),
            pickLiveChannels(emptyList(), emptyList(), first.take(3), programmes).map(Channel::id),
        )
    }

    private fun channel(id: Int, title: String) = Channel(
        url = "http://host/live/u/p/$id.ts",
        category = "Abertos",
        title = title,
        playlistUrl = "playlist",
        relationId = "$id",
        id = id,
    )

    private fun programme(title: String) = Programme(
        channelId = "",
        epgUrl = "",
        start = 0,
        end = 1,
        title = title,
        description = "",
        categories = emptyList(),
    )
}
