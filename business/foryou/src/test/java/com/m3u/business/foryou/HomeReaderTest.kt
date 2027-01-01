package com.m3u.business.foryou

import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.DataSource
import com.m3u.data.database.model.Playlist
import com.m3u.data.database.model.Programme
import com.m3u.data.repository.channel.ChannelRepository
import com.m3u.data.repository.playlist.PlaylistRepository
import com.m3u.data.repository.programme.ProgrammeRepository
import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HomeReaderTest {
    private val live = xtream("live")
    private val movies = xtream("vod")
    private val series = xtream("series")
    private val m3u = Playlist(title = "Minha lista", url = "http://host/list.m3u")

    private val content = mapOf(
        live to listOf("Adultos", "Abertos", "Esportes", "Infantil"),
        movies to listOf("Ação", "Lançamentos", "Kids"),
        series to listOf("Drama"),
        m3u to listOf("Canais"),
    )

    @Test
    fun `each kind has a row of eight and a button`() {
        val home = read(live, movies, series)
        assertEquals(
            listOf(HomeRow.Kind.LIVE, HomeRow.Kind.MOVIES, HomeRow.Kind.SERIES),
            home.rows.map(HomeRow::kind),
        )
        assertTrue(home.rows.all { it.channels.size == 8 })
        assertEquals(5, home.topics.size)
        assertEquals("Lançamentos", home.rows[1].category)
        assertEquals(listOf(false, true, false), home.rows.map(HomeRow::isReleases))
        assertNull(home.rows[2].category)
        assertTrue(home.rows[0].channels.none { it.category == "Adultos" })
    }

    @Test
    fun `a pinned category goes before the releases`() {
        val pinned = movies.copy(pinnedCategories = listOf("Ação"))
        assertEquals("Ação", read(pinned).rows.single().category)
    }

    @Test
    fun `what is being watched is not offered again`() {
        val first = read(movies).rows.single().channels.first()
        assertTrue(first !in read(movies, continuing = setOf(first.id)).rows.single().channels)
    }

    @Test
    fun `a playlist that does not say what it holds keeps its name`() {
        val home = read(m3u)
        assertEquals(HomeRow.Kind.MIXED, home.rows.single().kind)
        assertEquals(listOf<Topic>(Topic.Section(HomeRow.Kind.MIXED, m3u)), home.topics)
        assertTrue(read().isEmpty)
    }

    @Test
    fun `sports has channels and kids has everything`() = runBlocking {
        val playlists = listOf(series, movies, live)
        val reader = reader(playlists)
        assertEquals(
            listOf("Esportes"),
            reader.readSubject(Subject.SPORTS, playlists).map { it.category },
        )
        assertEquals(
            listOf("Infantil", "Kids"),
            reader.readSubject(Subject.KIDS, playlists).map { it.category },
        )
    }

    @Test
    fun `soap operas come by kind, and their channels at the end`() = runBlocking {
        val playlists = listOf(
            live.copy(url = live.url + "&soap"),
            series.copy(url = series.url + "&soap"),
        )
        val soaps = mapOf(
            playlists[0] to listOf("Doramas 24h", "Notícias"),
            playlists[1] to listOf("DORAMA", "Drama", "TURCAS", "NOVELAS", "Novelas Mexicanas"),
        )
        val reader = reader(playlists, soaps)
        assertEquals(
            listOf("NOVELAS", "Novelas Mexicanas", "TURCAS", "DORAMA", "Doramas 24h"),
            reader.readSubject(Subject.SOAP_OPERAS, playlists).map { it.category },
        )
        val home = reader.readHome(playlists, emptyList(), emptyList(), emptySet())
        assertTrue(Topic.About(Subject.SOAP_OPERAS) in home.topics)
        assertTrue(Topic.About(Subject.SOAP_OPERAS) !in read(live, movies, series).topics)
    }

    @Test
    fun `a row of soap operas takes turns between their kinds`() = runBlocking {
        val soaps = mapOf(series to listOf("DORAMA", "Drama", "TURCAS", "NOVELAS", "Novelas Mexicanas"))
        val home = reader(listOf(series), soaps).readHome(listOf(series), emptyList(), emptyList(), emptySet())
        val row = home.rows.last()
        assertEquals(Subject.SOAP_OPERAS, row.subject)
        val turn = listOf("NOVELAS", "Novelas Mexicanas", "TURCAS", "DORAMA")
        assertEquals(turn + turn, row.channels.map { it.category })
        val others = home.rows.first()
        assertTrue(row.channels.none { it in others.channels })
        assertTrue(read(live, movies, series).rows.all { it.subject == null })
    }

    @Test
    fun `without dates the series are a mix, and with them the latest`() = runBlocking {
        val content = mapOf(series to listOf("Animação", "Drama", "[XXX] Adultos"))
        val reader = reader(listOf(series), content)
        suspend fun read(releases: Map<String, List<String>>) = reader
            .readHome(listOf(series), emptyList(), emptyList(), emptySet(), releases).rows.first()

        val mix = read(emptyMap())
        assertEquals(listOf("Animação", "Drama"), mix.channels.take(2).map { it.category })
        assertTrue(!mix.isReleases)

        val ids = listOf("[XXX] Adultos 1") + (9 downTo 1).map { "Drama $it" }
        val latest = read(mapOf(series.url to ids))
        assertEquals(ids.drop(1).take(8), latest.channels.map { it.relationId })
        assertTrue(latest.isReleases)
        // Too few to fill the row.
        assertTrue(!read(mapOf(series.url to ids.take(3))).isReleases)
    }

    @Test
    fun `films go by their dates first, and by the category of releases without them`() = runBlocking {
        suspend fun read(ids: List<String>) = reader(listOf(movies))
            .readHome(listOf(movies), emptyList(), emptyList(), emptySet(), mapOf(movies.url to ids)).rows.single()

        val ids = (9 downTo 1).map { "Ação $it" }
        val latest = read(ids)
        assertEquals(ids.take(8), latest.channels.map { it.relationId })
        assertNull(latest.category)
        assertTrue(latest.isReleases)
        listOf(emptyList(), ids.take(3)).forEach { assertEquals("Lançamentos", read(it).category) }
    }

    @Test
    fun `dubbed releases go first, and the subtitled ones only fill the row`() = runBlocking {
        val content = mapOf(
            movies to listOf("Lançamentos Legendados", "Lançamentos Dublados"),
            series to listOf("Drama"),
        )
        val reader = reader(listOf(movies, series), content) { title ->
            // As servers that only mark what is subtitled do.
            val number = title.substringAfterLast(' ').toInt()
            if (title.startsWith("Drama") && number !in 40..42) "$title [L]" else title
        }
        val home = reader.readHome(listOf(movies, series), emptyList(), emptyList(), emptySet())
        assertEquals("Lançamentos Dublados", home.rows[0].category)
        assertEquals(
            listOf("Drama 40", "Drama 41", "Drama 42", "Drama 0", "Drama 1"),
            home.rows[1].channels.take(5).map { it.relationId },
        )
        assertEquals(8, home.rows[1].channels.size)

        val latest = reader.readHome(
            listOf(series), emptyList(), emptyList(), emptySet(),
            releases = mapOf(series.url to (45 downTo 30).map { "Drama $it" }),
        ).rows.first()
        assertEquals(
            listOf("Drama 42", "Drama 41", "Drama 40", "Drama 45", "Drama 44"),
            latest.channels.take(5).map { it.relationId },
        )
        assertTrue(latest.isReleases)
    }

    private fun read(vararg playlists: Playlist, continuing: Set<Int> = emptySet()) = runBlocking {
        reader(playlists.asList()).readHome(playlists.asList(), emptyList(), emptyList(), continuing)
    }

    private fun reader(
        playlists: List<Playlist>,
        content: Map<Playlist, List<String>> = this.content,
        rename: (String) -> String = { it },
    ): HomeReader {
        fun categoriesOf(url: Any?) = content.entries.first { it.key.url == url }.value
        return HomeReader(
            playlistRepository = fake<PlaylistRepository> { method, arguments ->
                check(method == "getCategoriesByPlaylistUrlIgnoreHidden")
                val pinned = playlists.first { it.url == arguments[0] }.pinnedCategories
                categoriesOf(arguments[0]).sortedByDescending { it in pinned }
            },
            channelRepository = fake<ChannelRepository> { method, arguments ->
                when (method) {
                    "getVisibleByCategory" -> channels(arguments[0] as String, arguments[1] as String, rename)
                        .take(arguments[2] as Int)

                    "getVisibleByRelationIds" -> categoriesOf(arguments[0])
                        .flatMap { channels(arguments[0] as String, it, rename) }
                        .filter { it.relationId in arguments[1] as List<*> }

                    else -> error(method)
                }
            },
            programmeRepository = fake<ProgrammeRepository> { method, _ ->
                check(method == "getProgrammesCurrently")
                emptyMap<String, Programme>()
            },
        )
    }

    private fun channels(
        playlistUrl: String,
        category: String,
        rename: (String) -> String,
    ) = List(50) { index ->
        Channel(
            url = "$playlistUrl/$category/$index",
            category = category,
            title = rename("$category número $index"),
            playlistUrl = playlistUrl,
            relationId = "$category $index",
            id = (playlistUrl + category).hashCode() + index,
        )
    }

    private fun xtream(type: String) = Playlist(
        title = "Servidor",
        url = "http://host/player_api.php?username=u&password=p&xtream_type=$type",
        source = DataSource.Xtream,
    )

    /** Answers only what the reader asks. */
    private inline fun <reified T> fake(crossinline answer: (String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, arguments ->
            answer(method.name, arguments ?: emptyArray<Any?>())
        } as T
}
