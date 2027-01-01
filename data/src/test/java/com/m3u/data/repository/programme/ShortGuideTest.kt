package com.m3u.data.repository.programme

import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ShortGuideTest {
    @Test
    fun `reads the programme on now`() {
        val body = guide(
            listing(title = "Jornal da Noite".base64(), start = "\"100\"", stop = "\"200\""),
            listing(title = "Filme".base64(), start = "\"200\"", stop = "\"300\""),
        )
        val programme = parseShortGuide(body, relationId = "globo.br", now = 200_000)
        assertEquals("Filme", programme?.title)
        assertEquals("globo.br", programme?.channelId)
        assertEquals(200_000L to 300_000L, programme?.let { it.start to it.end })
    }

    @Test
    fun `accepts numbers and plain titles`() {
        val body = guide(listing(title = "Ação e Você", start = "100", stop = "200"))
        assertEquals("Ação e Você", parseShortGuide(body, "", now = 150_000)?.title)
    }

    @Test
    fun `keeps accents`() {
        val body = guide(listing(title = "Sessão da Tarde".base64(), start = "100", stop = "200"))
        assertEquals("Sessão da Tarde", parseShortGuide(body, "", now = 150_000)?.title)
    }

    @Test
    fun `says nothing rather than something wrong`() {
        val over = guide(listing(title = "Fim".base64(), start = "100", stop = "200"))
        listOf(over, guide(), "", "[]", "<html>", """{"epg_listings":null}""", """{"epg_listings":[{"title":"x"}]}""")
            .forEach { assertNull(parseShortGuide(it, "", now = 250_000), it) }
    }

    private fun String.base64() = Base64.encode(encodeToByteArray())

    private fun listing(title: String, start: String, stop: String) =
        """{"title":"$title","description":"","start_timestamp":$start,"stop_timestamp":$stop}"""

    private fun guide(vararg listings: String) = """{"epg_listings":[${listings.joinToString()}]}"""
}
