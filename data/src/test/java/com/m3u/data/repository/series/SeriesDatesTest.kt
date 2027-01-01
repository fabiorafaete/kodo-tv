package com.m3u.data.repository.series

import com.m3u.data.parser.xtream.XtreamEpisodeInfo
import com.m3u.data.service.internal.episodeAfter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SeriesDatesTest {
    @Test
    fun `the latest premiere first, without what is only announced`() {
        val answer = """
            [{"series_id":1,"name":"A","releaseDate":"2024-05-01"},
             {"series_id":"2","releaseDate":null,"release_date":"2026-12-30","episode_run_time":[]},
             {"series_id":3,"releaseDate":"2027-01-01"},
             {"series_id":4,"releaseDate":""},
             {"series_id":5,"releaseDate":"0000-00-00"},
             {"series_id":6,"releaseDate":"2025-01-01 00:00:00"},
             {"releaseDate":"2026-01-01"},
             {"series_id":7,"releaseDate":{"date":"2026-01-01"}}]
        """
        assertEquals(listOf("2", "6", "1"), readReleases(answer.byteInputStream(), today = "2026-12-31"))
        assertEquals(emptyList(), readReleases("[]".byteInputStream(), today = "2026-12-31"))
    }

    @Test
    fun `a long list with everything servers send`() {
        val plot = """Uma \"história\" com acentuação, \u00e7 \/ 🎬 \n""".repeat(20)
        val answer = (1..12_000).joinToString(",", "[", "]") { id ->
            """{"num":$id,"name":"Série $id [L]","series_id":$id,"cover":"http:\/\/a\/$id.jpg","plot":"$plot","cast":null,""" +
                """"releaseDate":"20${10 + id % 17}-0${1 + id % 9}-1${id % 10}","rating":"7","rating_5based":3.5,""" +
                """"backdrop_path":["http:\/\/b\/$id.jpg",null],"tmdb":{"a":[1,{"b":"]}"}]},"category_ids":[1,2]}"""
        }
        assertEquals(300, readReleases(answer.byteInputStream(), today = "2026-12-31").size)
    }

    @Test
    fun `what comes after the last one watched`() {
        val episodes = listOf(episode("10", 1, "1"), episode("11", 1, "2"), episode("12", 2, "1"))
        assertEquals("12", episodes.episodeAfter(episode("11", 1, "2"))?.id)
        assertNull(episodes.episodeAfter(episode("12", 2, "1")))
        assertEquals("12", episodes.episodeAfter(episode("other", 1, "2"))?.id)
        assertNull(episodes.episodeAfter(episode("other", 9, "9")))
    }

    private fun episode(id: String, season: Int, number: String) = XtreamEpisodeInfo(
        containerExtension = "mp4", episodeNum = number, id = id, title = "Episode $number", season = season,
    )
}
