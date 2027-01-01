package com.m3u.business.foryou

import com.m3u.data.database.model.Channel
import kotlin.test.Test
import kotlin.test.assertEquals

class AudioTest {
    @Test
    fun `the marks servers put in a title are recognised`() {
        listOf("Duna [D]", "Duna (DUB)", "Duna - Dublado", "Duna_DUB_1080p", "Duna Dual Áudio", "Duna [D/L]")
            .forEach { assertEquals(Audio.DUBBED, title(it).audio, it) }
        listOf("Duna [L]", "Duna (leg)", "Duna LEG 4K", "Duna (Legendado)", "Séries Legendadas", "Duna [SUB]")
            .forEach { assertEquals(Audio.SUBTITLED, title(it).audio, it) }
    }

    @Test
    fun `other words are not marks`() {
        listOf("Dublin", "A Legenda", "Legends", "Dublê de Risco", "Plano D", "L", "Sub Zero", "Duna (2024)", "")
            .forEach { assertEquals(Audio.UNKNOWN, title(it).audio, it) }
    }

    @Test
    fun `the category tells when the title does not`() {
        assertEquals(Audio.SUBTITLED, title("Duna", "FILMES | LEGENDADOS").audio)
        assertEquals(Audio.DUBBED, title("Duna", "Lançamentos Dublados").audio)
        assertEquals(Audio.DUBBED, title("Duna [DUB]", "Legendados").audio)
        assertEquals(Audio.UNKNOWN, title("Duna", "Dublados e Legendados").audio)
    }

    @Test
    fun `without marks the order of the server stays`() {
        val titles = listOf("C", "A", "B").map { title(it) }
        assertEquals(titles, titles.dubbedFirst())
    }

    @Test
    fun `the dubbed version of a title is the one kept`() {
        val versions = listOf("Duna (2024) [L]", "Duna (2024)", "Silo Legendada", "Silo Dublada")
        assertEquals(
            listOf("Silo Dublada", "Duna (2024)"),
            versions.map { title(it) }.dubbedFirst().distinctVersions().map { it.title },
        )
    }

    private fun title(name: String, category: String = "Drama") =
        Channel(url = "http://host/$name", category = category, title = name, playlistUrl = "http://host")
}
