package com.m3u.data.parser.epg

import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EpgDataTest {
    @Test
    fun `reads the usual date as before`() {
        assertEquals(at("2026-12-29T01:00:00Z"), read("20261229010000 +0000"))
        assertEquals(at("2026-12-29T04:00:00Z"), read("20261229010000 -0300"))
        assertEquals(at("2026-12-28T19:30:00Z"), read("20261229010000 +0530"))
    }

    @Test
    fun `reads the ways providers vary it`() {
        listOf("20261229040000", "20261229010000-0300", "20261229010000 -03:00", "202612290100 -0300", "20261229040000 UTC")
            .forEach { assertEquals(at("2026-12-29T04:00:00Z"), read(it), it) }
    }

    @Test
    fun `leaves out only the programme nobody can date`() {
        listOf("", "tomorrow", "20261329010000 +0000", "20261229010000 +9900").forEach { assertNull(read(it), it) }
        val good = EpgProgramme(channel = "a", start = "20261229010000 +0000", categories = emptyList())
        assertEquals("a", good.toProgrammeOrNull("guide")?.channelId)
        assertNull(good.copy(start = "?").toProgrammeOrNull("guide"))
        assertNull(good.copy(start = null).toProgrammeOrNull("guide"))
    }

    @Test
    fun `opens a guide compressed or not`() {
        val guide = "<tv></tv>"
        val zipped = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { it.write(guide.toByteArray()) }
        }.toByteArray()
        listOf(guide.toByteArray(), zipped).forEach {
            assertEquals(guide, it.inputStream().unzippedIfNeeded().reader().readText())
        }
        assertEquals("", ByteArray(0).inputStream().unzippedIfNeeded().reader().readText())
    }

    private fun read(time: String) = EpgProgramme.readEpochMilliseconds(time)
    private fun at(time: String) = Instant.parse(time).toEpochMilli()
}
