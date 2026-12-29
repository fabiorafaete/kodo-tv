package com.m3u.business.setting

import com.m3u.data.database.model.DataSource
import com.m3u.data.database.model.Playlist
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class PlaylistsUpdateStateTest {
    private val withGuide = Playlist(
        title = "guide",
        url = "https://example.com/a.m3u",
        source = DataSource.M3U,
        epgUrls = listOf("https://example.com/a.xml"),
    )
    private val plain = Playlist(title = "plain", url = "https://example.com/b.m3u")
    private val file = Playlist(title = "file", url = "content://b.m3u")

    @Test
    fun `updates channels before guides and skips local files`() {
        assertEquals(
            listOf(
                PlaylistUpdateStep(withGuide, isGuide = false),
                PlaylistUpdateStep(plain, isGuide = false),
                PlaylistUpdateStep(withGuide, isGuide = true),
            ),
            playlistUpdateSteps(listOf(withGuide, plain, file)),
        )
    }

    @Test
    fun `goes on after a failure and reports it`() = runBlocking {
        val steps = playlistUpdateSteps(listOf(withGuide, plain))
        val states = mutableListOf<PlaylistsUpdateState>()
        runPlaylistUpdates("server", steps, onState = states::add) { it.playlist != plain }
        assertEquals(
            steps.mapIndexed { index, step -> PlaylistsUpdateState.Running("server", index + 1, 3, step) } +
                PlaylistsUpdateState.Finished("server", failures = 1, total = 3),
            states,
        )
    }
}
