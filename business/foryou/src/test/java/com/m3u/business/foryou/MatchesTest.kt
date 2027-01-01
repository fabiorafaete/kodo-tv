package com.m3u.business.foryou

import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Programme
import com.m3u.data.repository.programme.ChannelWithProgramme
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MatchesTest {
    private val zone = TimeZone.of("America/Sao_Paulo")
    private val now = at(31, 9, 45)

    @Test
    fun `reads the match and the hour in the name of a channel`() {
        mapOf(
            "Al-Ettifaq X Al-Fayha 10h10" to ("Al-Ettifaq X Al-Fayha" to at(31, 10, 10)),
            "Al-Ittihad FC X Al Taawon 14 horas" to ("Al-Ittihad FC X Al Taawon" to at(31, 14, 0)),
            "Palmeiras x Flamengo às 21:30" to ("Palmeiras x Flamengo" to at(31, 21, 30)),
            "16h - Santos x Grêmio" to ("Santos x Grêmio" to at(31, 16, 0)),
            "Bahia vs Vitória (30/12 19h)" to ("Bahia vs Vitória" to at(30, 19, 0)),
            "Schalke 04 x Bayern 16H00" to ("Schalke 04 x Bayern" to at(31, 16, 0)),
        ).forEach { (name, expected) ->
            val match = channel(name).toMatchOrNull(now, zone)
            assertEquals(expected, match?.let { it.title to it.start }, name)
        }
    }

    @Test
    fun `early January is of next year`() {
        val match = channel("Santos x Grêmio 02/01 16h").toMatchOrNull(now, zone)
        val expected = LocalDateTime(2027, 1, 2, 16, 0).toInstant(zone).toEpochMilliseconds()
        assertEquals(expected, match?.start)
    }

    @Test
    fun `what is not a match or has no hour is left out`() {
        listOf("JOGOS DO DIA", "PREMIERE 2 FHD", "Santos x Grêmio", "Canal 24h", "X 10h").forEach { name ->
            assertNull(channel(name).toMatchOrNull(now, zone), name)
        }
    }

    @Test
    fun `the teams are the same whatever is around them`() {
        val teams = teamsOf("Palmeiras x Flamengo")
        listOf(
            "Brasileirão: Palmeiras x Flamengo",
            "Futebol - Palmeiras x Flamengo (ao vivo)",
            "PALMEIRAS X FLAMENGO - 38ª rodada",
        ).forEach { assertEquals(teams, teamsOf(it), it) }
        assertNull(teamsOf("Programação do Canal"))
    }

    @Test
    fun `a match repeated by the guide counts once, the first time or when it is live`() {
        val showings = listOf(
            showing("NFL: Bengals x Colts", at(29, 22, 0)),
            showing("NFL: Bengals x Colts", at(31, 9, 0)),
            showing("Santos x Grêmio", at(30, 10, 0)),
            showing("Santos x Grêmio - Ao vivo", at(31, 16, 0)),
            showing("VT - Bahia x Vitória", at(31, 18, 0)),
        )
        assertEquals(
            listOf("Santos x Grêmio - Ao vivo"),
            upcomingMatches(emptyList(), showings.toMatches(), now).map(Match::title),
        )
    }

    @Test
    fun `the channel named after the match goes before the guide, and the soonest comes first`() {
        val named = listOfNotNull(channel("Santos x Grêmio 16h").toMatchOrNull(now, zone))
        val guided = listOf(
            showing("Santos x Grêmio", at(31, 15, 30)),
            showing("Bahia x Vitória", at(31, 11, 0)),
        ).toMatches()
        assertEquals(
            listOf("Bahia x Vitória" to at(31, 11, 0), "Santos x Grêmio" to at(31, 16, 0)),
            upcomingMatches(named, guided, now).map { it.title to it.start },
        )
    }

    @Test
    fun `categories lose what decorates them`() {
        mapOf(
            "▶️CANAIS | PREMIERE" to "PREMIERE",
            "▶️FILMES | LANCAMENTOS 2026" to "LANCAMENTOS 2026",
            "SERIES | ANIMAÇÂO" to "ANIMAÇÂO",
            "▶️JOGOS DO DIA" to "JOGOS DO DIA",
            "Filmes" to "Filmes",
            "Disney+" to "Disney+",
            "⚽" to "⚽",
            "▶️CANAIS | +18 ADULTOS" to "+18 ADULTOS",
            "▶️FILMES | [XXX] ADULTOS" to "[XXX] ADULTOS",
            "(4K) Filmes" to "(4K) Filmes",
            "[Kids" to "Kids",
        ).forEach { (category, label) -> assertEquals(label, category.categoryLabel()) }
    }

    @Test
    fun `categories side by side never get the same name`() {
        val categories = listOf("▶️FILMES | TERROR", "SERIES | TERROR", "▶️FILMES | DRAMA")
        assertEquals(
            listOf("FILMES | TERROR", "SERIES | TERROR", "DRAMA"),
            categories.categoryLabels().values.toList(),
        )
    }

    private fun at(day: Int, hour: Int, minute: Int): Long =
        LocalDateTime(2026, 12, day, hour, minute).toInstant(zone).toEpochMilliseconds()

    private fun channel(name: String) =
        Channel(url = name, category = "Jogos do dia", title = name, playlistUrl = "playlist")

    private fun showing(title: String, start: Long) = ChannelWithProgramme(
        channel = channel("SPORTV"),
        programme = Programme(
            channelId = "sportv",
            epgUrl = "",
            start = start,
            end = start + 3 * 3_600_000L,
            title = title,
            description = "",
            categories = emptyList(),
        ),
    )
}
