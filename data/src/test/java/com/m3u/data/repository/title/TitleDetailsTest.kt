package com.m3u.data.repository.title

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class TitleDetailsTest {
    @Test
    fun `reads a film`() {
        assertEquals(
            TitleDetails(
                plot = "Um policial volta ao trabalho.",
                year = 2024,
                genre = "Ação, Drama",
                duration = 7_800.seconds,
                rating = 7.8,
                cast = "Fulano, Beltrana",
                director = "Sicrano",
            ),
            read(
                """{"plot":" Um policial volta ao trabalho. ","releasedate":"2024-05-01",
                "genre":"Ação / Drama","duration_secs":7800,"duration":"02:10:00","rating":"7.8",
                "actors":"Fulano, Beltrana","director":"Sicrano","backdrop_path":[]}"""
            ),
        )
    }

    @Test
    fun `reads a series, whose names are others`() {
        val details = read(
            """{"plot":"x","releaseDate":"1999","episode_run_time":"45","rating":"8,1","cast":null}"""
        )
        assertEquals(1999, details.year)
        assertEquals(45.minutes, details.duration)
        assertEquals(8.1, details.rating)
        assertEquals(null, details.cast)
    }

    @Test
    fun `what the server does not know is left out`() {
        listOf("[]", "null", "\"\"", "{}").forEach { assertEquals(TitleDetails(), read(it), it) }
        assertEquals(
            TitleDetails(),
            read(
                """{"plot":"N/A","releasedate":"0000-00-00","genre":"","duration":"00:00:00",
                "duration_secs":0,"rating":0,"episode_run_time":"0","cast":" "}"""
            ),
        )
    }

    @Test
    fun `the duration may come only as a clock`() {
        assertEquals(1.hours + 35.minutes, read("""{"duration":"01:35:20"}""").duration)
    }

    private fun read(json: String) = parseTitleDetails(Json.parseToJsonElement(json))
}
