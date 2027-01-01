package com.m3u.data.repository.playlist

import com.m3u.data.database.dao.KeptChannel
import dev.oxyroid.parser.m3u.M3UPlaylistParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ImportSafetyTest {
    @get:Rule
    val folder = TemporaryFolder()

    private var now = 1_000_000L
    private val guard by lazy { ShrinkGuard(File(folder.root, "shrink")) { now } }

    private fun isRefused(answer: String): Boolean =
        M3UPlaylistParser.parse(answer.byteInputStream()).first().isNotFromAPlaylist()

    @Test
    fun `sentences, pages and answers of an API are not playlists`() {
        listOf(
            "Server under maintenance",
            "Forbidden",
            "Error: the account is over",
            "<!DOCTYPE html>\n<html>",
            "{\"user_info\":{\"auth\":0}}",
            "[]",
        ).forEach { assertTrue(it, isRefused(it)) }
    }

    @Test
    fun `playlists of every kind are accepted`() {
        listOf(
            "#EXTM3U\n#EXTINF:-1 tvg-id=\"a\",A\nhttp://host/1.ts",
            "#EXTINF:-1,A\nhttp://host/1.ts",
            "http://host:8080/live/u/p/1",
            "rtmp://host/live stream",
            "videos/film.mp4",
            "#EXTM3U\n#EXTINF:-1,My film\nMy film of 2020",
        ).forEach { assertFalse(it, isRefused(it)) }
    }

    @Test
    fun `only the marked quality of a channel is kept`() {
        val kept = KeptM3uChannels(listOf(KeptChannel("http://h/hd", "globo", "Globo HD")), emptySet())
        assertTrue(kept.isKept("http://h/hd", "globo", "Globo HD"))
        assertFalse(kept.isKept("http://h/fhd", "globo", "Globo FHD"))
        // Another source of the very same channel.
        assertFalse(kept.isKept("http://other/hd", "globo", "Globo HD"))
    }

    @Test
    fun `a marked channel whose address changed stands for one channel`() {
        val kept = KeptM3uChannels(
            listOf(KeptChannel("http://h/1?token=a", "globo", "Globo HD")),
            missingUrls = setOf("http://h/1?token=a"),
        )
        assertFalse(kept.isKept("http://h/2?token=b", "globo", "Globo FHD"))
        assertTrue(kept.isKept("http://h/1?token=b", "globo", "Globo HD"))
        assertFalse(kept.isKept("http://h/3?token=b", "globo", "Globo HD"))
    }

    @Test
    fun `ordinary changes are applied at once`() {
        assertTrue(guard.mayRemove("a", existing = 0, received = 10))
        assertTrue(guard.mayRemove("a", existing = 1000, received = 2000))
        assertTrue(guard.mayRemove("a", existing = 1000, received = 800))
        assertTrue(guard.mayRemove("a", existing = 40, received = 1))
    }

    @Test
    fun `a large loss waits for a later update that finds the same`() {
        assertFalse(guard.mayRemove("a", existing = 1000, received = 500))
        now += ShrinkGuard.CONFIRMATION_MILLIS - 1
        assertFalse(guard.mayRemove("a", existing = 1000, received = 500))
        now += 1
        assertTrue(guard.mayRemove("a", existing = 1000, received = 510))
        // The case is closed: the next one starts again.
        assertFalse(guard.mayRemove("a", existing = 510, received = 100))
    }

    @Test
    fun `answers cut at different places never confirm each other`() {
        assertFalse(guard.mayRemove("a", existing = 1000, received = 500))
        now += 2 * ShrinkGuard.CONFIRMATION_MILLIS
        assertFalse(guard.mayRemove("a", existing = 1000, received = 300))
    }

    @Test
    fun `a playlist that recovers forgets the loss`() {
        assertFalse(guard.mayRemove("a", existing = 1000, received = 500))
        assertTrue(guard.mayRemove("a", existing = 1000, received = 1000))
        now += 2 * ShrinkGuard.CONFIRMATION_MILLIS
        assertFalse(guard.mayRemove("a", existing = 1000, received = 500))
    }

    @Test
    fun `a damaged record counts as none`() {
        assertFalse(guard.mayRemove("a", existing = 1000, received = 500))
        File(folder.root, "shrink").listFiles()!!.single().writeText("?")
        now += 2 * ShrinkGuard.CONFIRMATION_MILLIS
        assertFalse(guard.mayRemove("a", existing = 1000, received = 500))
    }

    @Test
    fun `records of removed playlists go away`() {
        guard.mayRemove("a", existing = 1000, received = 500)
        guard.mayRemove("b", existing = 1000, received = 500)
        guard.deleteUnused(listOf("b"))
        assertEquals(1, File(folder.root, "shrink").listFiles()!!.size)
    }
}
