package com.m3u.data.repository.playlist

import com.m3u.data.database.model.DataSource
import com.m3u.data.database.model.Playlist
import com.m3u.data.parser.xtream.XtreamParser
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals

class PlaylistLeftoversTest {
    @Test
    fun `only the guides nobody uses go`() {
        val playlists = listOf(account("live", "a"), m3u("http://h/list.m3u", "http://h/shared.xml"), guide("http://h/mine.xml"))
        val stored = listOf(guideOf("a"), guideOf("gone"), "http://h/shared.xml", "http://h/mine.xml", "http://h/old.xml")
        assertEquals(listOf(guideOf("gone"), "http://h/old.xml"), unusedGuides(stored, playlists))
    }

    @Test
    fun `films and series alone do not hold the guide`() {
        assertEquals(listOf(guideOf("a")), unusedGuides(listOf(guideOf("a")), listOf(account("vod", "a"), account("series", "a"))))
        assertEquals(listOf("x"), unusedGuides(listOf("x"), emptyList()))
    }

    @Test
    fun `no guide goes when one playlist cannot be read`() {
        val broken = account("live", "a").copy(url = "http://[broken?xtream_type=live")
        assertEquals(emptyList(), unusedGuides(listOf(guideOf("gone")), listOf(broken)))
    }

    @Test
    fun `only the files of accounts that are gone go`() {
        val stays = XtreamSyncFiles.manifestName(account("live", "a").url)
        val gone = XtreamSyncFiles.manifestName(account("live", "gone").url)
        assertEquals(
            listOf(gone),
            XtreamSyncFiles.unusedManifests(listOf(stays, gone), listOf(account("live", "a"), account("vod", "a"))),
        )
    }

    @Test
    fun `interrupted imports leave nothing behind`() {
        val directory = createTempDirectory().toFile()
        try {
            val other = File(directory, "other.tsv").apply { writeText("c") }
            File(directory, "xtream_rust_delta_1.tsv").writeText("d")
            val delta = XtreamSyncFiles.createDelta(directory)
            assertEquals(setOf(other, delta), directory.listFiles()?.toSet())
            XtreamSyncFiles.deleteDeltas(directory)
            assertEquals(setOf(other), directory.listFiles()?.toSet())
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun account(type: String, user: String) = Playlist(
        title = user,
        url = "http://tv.example.com/player_api.php?username=$user&password=p&xtream_type=$type",
        source = DataSource.Xtream,
    )

    private fun m3u(url: String, guide: String) =
        Playlist(title = "m3u", url = url, source = DataSource.M3U, epgUrls = listOf(guide))

    private fun guide(url: String) = Playlist(title = "guide", url = url, source = DataSource.EPG)

    private fun guideOf(user: String) = XtreamParser.createXmlUrl("http://tv.example.com", user, "p")
}
