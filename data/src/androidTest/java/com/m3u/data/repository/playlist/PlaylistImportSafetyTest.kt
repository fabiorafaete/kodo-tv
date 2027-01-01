package com.m3u.data.repository.playlist

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.WorkManager
import com.m3u.core.foundation.architecture.preferences.settings
import com.m3u.data.database.M3UDatabase
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.DataSource
import com.m3u.data.database.model.Playlist
import com.m3u.data.parser.m3u.M3UParserImpl
import com.m3u.data.parser.xtream.XtreamInput
import com.m3u.data.parser.xtream.XtreamParserImpl
import com.m3u.data.repository.channel.ChannelRepositoryImpl
import com.m3u.data.repository.extension.ExtensionContributionRunCoordinator
import com.m3u.data.repository.extension.ExtensionContributionScheduler
import com.m3u.data.repository.parental.ContentFilter
import com.m3u.data.repository.parental.ParentalControlImpl
import com.m3u.data.repository.provider.ProviderLifecycleCoordinator
import com.m3u.data.repository.provider.SubscriptionProviderRepository
import com.m3u.data.repository.series.SeriesRepositoryImpl
import com.m3u.data.repository.title.TitleDetailsStore
import com.m3u.data.service.internal.CurrentEpisodeStore
import com.m3u.data.service.internal.FinishedSeries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.lang.reflect.Proxy
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** Updates of playlists from a server that behaves badly, with the real parsers and a real database. */
@RunWith(AndroidJUnit4::class)
class PlaylistImportSafetyTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val database = Room.inMemoryDatabaseBuilder(context, M3UDatabase::class.java).build()
    private val dao = database.channelDao()
    private val server = MockWebServer()
    private val userAgents = CopyOnWriteArrayList<String?>()
    private val contentFilter = ContentFilter(dao, database.playlistDao(), ParentalControlImpl(context))

    @Volatile
    private var answer: (RecordedRequest) -> MockResponse = { MockResponse(code = 404) }

    private val repository = OkHttpClient().let { client ->
        PlaylistRepositoryImpl(
            playlistDao = database.playlistDao(),
            channelDao = dao,
            providerDao = database.providerDao(),
            database = database,
            providerLifecycleCoordinator = ProviderLifecycleCoordinator(),
            programmeDao = database.programmeDao(),
            okHttpClient = client,
            m3uParser = M3UParserImpl(),
            xtreamParser = XtreamParserImpl(client),
            workManager = WorkManager.getInstance(context),
            context = context,
            settings = context.settings,
            subscriptionProviderRepository = Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(SubscriptionProviderRepository::class.java),
            ) { _, method, _ -> error("${method.name} is not used") } as SubscriptionProviderRepository,
            extensionContributionScheduler = object : ExtensionContributionScheduler {
                override suspend fun enqueue(playlistUrl: String) = Unit
                override suspend fun cancel(playlistUrl: String) = Unit
            },
            extensionContributionRunCoordinator = ExtensionContributionRunCoordinator(),
            titleDetailsStore = TitleDetailsStore(client),
            contentFilter = contentFilter,
        )
    }

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                userAgents += request.headers["User-Agent"]
                return answer(request)
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
        database.close()
        File(context.noBackupFilesDir, "playlist-shrink").deleteRecursively()
        WorkManager.getInstance(context).cancelUniqueWork("series-now").result.get()
        listOf("series-releases", "finished-series", "new-episodes", "current-episodes")
            .forEach(context::deleteSharedPreferences)
    }

    // M3U

    private val m3uUrl get() = server.url("/list.m3u").toString()

    private fun m3u(range: IntRange, suffix: String = "") = range.joinToString("\n", "#EXTM3U\n", "\n") {
        "#EXTINF:-1 tvg-id=\"c$it\" group-title=\"G\",Channel $it\nhttp://tv.example/$it.ts$suffix"
    }

    private suspend fun updateM3u(response: MockResponse): Throwable? {
        answer = { response }
        return runCatching { repository.m3uOrThrow("TV", m3uUrl) {} }.exceptionOrNull()
    }

    private suspend fun updateM3u(body: String) = updateM3u(MockResponse(body = body))

    private suspend fun m3uTitles() = dao.getByPlaylistUrl(m3uUrl).map(Channel::title).sorted()

    @Test
    fun badAnswersLeaveAnM3uAsItWas() = runBlocking {
        assertEquals(null, updateM3u(m3u(1..5)))
        val before = dao.getByPlaylistUrl(m3uUrl)
        assertEquals(5, before.size)

        mapOf(
            "empty" to MockResponse(),
            "header only" to MockResponse(body = "#EXTM3U\n"),
            "sentence" to MockResponse(body = "Server under maintenance"),
            "page" to MockResponse(body = "<html><body>Blocked</body></html>"),
            "account over" to MockResponse(body = "{\"user_info\":{\"auth\":0}}"),
            "refused" to MockResponse(code = 403),
            "broken" to MockResponse(code = 503),
            "cut" to MockResponse.Builder().body(m3u(1..5000))
                .onResponseBody(SocketEffect.CloseSocket()).build(),
            "false gzip" to MockResponse.Builder().body(m3u(1..5)).addHeader("Content-Encoding", "gzip").build(),
        ).forEach { (name, response) ->
            assertNotNull(name, updateM3u(response))
            assertEquals(name, before, dao.getByPlaylistUrl(m3uUrl))
        }
    }

    @Test
    fun redirectsAndAnswersWithoutLengthWork() = runBlocking {
        val body = m3u(1..300)
        answer = { request ->
            if (request.url.encodedPath == "/list.m3u") {
                MockResponse.Builder().code(302).addHeader("Location", "/other").build()
            } else {
                MockResponse.Builder().chunkedBody(body, 100).build()
            }
        }
        repository.m3uOrThrow("TV", m3uUrl) {}
        assertEquals(300, dao.countByPlaylistUrl(m3uUrl))
    }

    @Test
    fun ordinaryChangesOfAnM3uAreApplied() = runBlocking {
        updateM3u(m3u(1..10))
        dao.switchFavourite(dao.getByPlaylistUrl(m3uUrl).first { it.title == "Channel 1" })
        dao.updateSeen(dao.getByPlaylistUrl(m3uUrl).first { it.title == "Channel 5" }.id, 7)

        assertEquals(null, updateM3u(m3u(3..12)))

        val channels = dao.getByPlaylistUrl(m3uUrl).associateBy(Channel::title)
        // The favourite stays although the server no longer has it.
        assertEquals((listOf(1) + (3..12)).map { "Channel $it" }.toSet(), channels.keys)
        assertTrue(channels.getValue("Channel 1").favourite)
        assertEquals(7L, channels.getValue("Channel 5").seen)
    }

    @Test
    fun theOtherQualitiesOfAFavouriteStay() = runBlocking {
        val list = "#EXTM3U\n" + listOf("HD", "FHD", "4K").joinToString("") {
            "#EXTINF:-1 tvg-id=\"globo\",Globo $it\nhttp://tv.example/$it.ts\n"
        }
        updateM3u(list)
        dao.switchFavourite(dao.getByPlaylistUrl(m3uUrl).first { it.title == "Globo HD" })

        repeat(2) { assertEquals(null, updateM3u(list)) }

        assertEquals(listOf("Globo 4K", "Globo FHD", "Globo HD"), m3uTitles())
        assertEquals(listOf("Globo HD"), dao.getByPlaylistUrl(m3uUrl).filter(Channel::favourite).map(Channel::title))
    }

    @Test
    fun aLargeLossInAnM3uWaitsForConfirmation() = runBlocking {
        updateM3u(m3u(1..200))
        assertEquals(null, updateM3u(m3u(151..220)))
        // Nothing went away, what is new came, and nothing is there twice.
        assertEquals((1..220).map { "Channel $it" }.sorted(), m3uTitles())

        val record = File(context.noBackupFilesDir, "playlist-shrink/${ShrinkGuard.fileName(m3uUrl)}")
        val (since, received) = record.readText().split(' ')
        record.writeText("${since.toLong() - ShrinkGuard.CONFIRMATION_MILLIS} $received")
        assertEquals(null, updateM3u(m3u(151..220)))
        assertEquals((151..220).map { "Channel $it" }.sorted(), m3uTitles())
    }

    @Test
    fun theUserAgentOfAnM3uIsUsedToDownloadIt() = runBlocking {
        updateM3u(m3u(1..2))
        repository.onUpdatePlaylistUserAgent(m3uUrl, "Special/1.0")
        userAgents.clear()
        updateM3u(m3u(1..2))
        assertEquals(listOf<String?>("Special/1.0"), userAgents.toList())
    }

    @Test
    fun aFavouriteDoesNotWaitForTheDownload() = runBlocking {
        updateM3u(m3u(1..3))
        val channels = ChannelRepositoryImpl(dao, database.playlistDao(), context.settings, contentFilter)
        val id = dao.getByPlaylistUrl(m3uUrl).first().id
        val asked = CountDownLatch(1)
        val release = CountDownLatch(1)
        answer = {
            asked.countDown()
            release.await()
            MockResponse(body = m3u(1..3))
        }
        val update = async(Dispatchers.IO) { repository.m3uOrThrow("TV", m3uUrl) {} }
        try {
            asked.await()
            withTimeout(3_000) { channels.favouriteOrUnfavourite(id) }
        } finally {
            release.countDown()
        }
        update.await()
        val after = dao.getByPlaylistUrl(m3uUrl)
        assertEquals(3, after.size)
        assertEquals(1, after.count(Channel::favourite))
    }

    // Xtream

    private val categories = """[{"category_id":"1","category_name":"News"},{"category_id":2,"category_name":"Films"}]"""
    private val account = """{"user_info":{"status":"Active","allowed_output_formats":["ts"]},"server_info":{}}"""

    private fun lives(range: IntRange) = range.joinToString(",", "[", "]") {
        """{"stream_id":${if (it % 2 == 0) "\"$it\"" else "$it"},"name":"Channel $it","category_id":"1","epg_channel_id":null}"""
    }

    private val input get() = XtreamInput(server.url("/").toString().trimEnd('/'), "u", "p", DataSource.Xtream.TYPE_LIVE)
    private val liveUrl get() = XtreamInput.encodeToPlaylistUrl(input)

    private suspend fun updateLives(
        streams: MockResponse,
        categories: MockResponse = MockResponse(body = this.categories),
    ): Throwable? {
        answer = { request ->
            when (request.url.queryParameter("action")) {
                null -> MockResponse(body = account)
                "get_live_categories" -> categories
                "get_live_streams" -> streams
                else -> MockResponse(body = "[]")
            }
        }
        return runCatching {
            repository.xtreamOrThrow("TV", input.basicUrl, input.username, input.password, input.type) {}
        }.exceptionOrNull()
    }

    private suspend fun updateLives(body: String) = updateLives(MockResponse(body = body))

    @Test
    fun badAnswersLeaveAnAccountAsItWas() = runBlocking {
        assertEquals(null, updateLives(lives(1..5)))
        val before = dao.getByPlaylistUrl(liveUrl)
        assertEquals(5, before.size)

        mapOf(
            "account over" to MockResponse(body = "{\"user_info\":{\"auth\":0}}"),
            "object" to MockResponse(body = "{}"),
            "nothing" to MockResponse(body = "[]"),
            "empty" to MockResponse(),
            "null" to MockResponse(body = "null"),
            "page" to MockResponse(body = "<html></html>"),
            "cut" to MockResponse(body = lives(1..5).dropLast(20)),
            "without numbers" to MockResponse(body = """[{"name":"A"},{"stream_id":null}]"""),
            "refused" to MockResponse(code = 429),
        ).forEach { (name, response) ->
            assertNotNull(name, updateLives(response))
            assertEquals(name, before, dao.getByPlaylistUrl(liveUrl))
        }
    }

    @Test
    fun strangeFieldsAreTolerated() = runBlocking {
        val body = """[{"stream_id":"1","name":1917,"category_id":1,"stream_icon":null,"extra":{"a":[1]}},
            {"name":"without number"},{"stream_id":2,"name":null,"category_id":null}]"""
        assertEquals(null, updateLives(body))
        assertEquals(
            listOf("1917" to "News", "" to ""),
            dao.getByPlaylistUrl(liveUrl).sortedBy(Channel::id).map { it.title to it.category },
        )
    }

    @Test
    fun categoriesStayWhenOnlyTheyFail() = runBlocking {
        updateLives(lives(1..5))
        assertEquals(
            null,
            updateLives(MockResponse(body = lives(1..6)), MockResponse(code = 500)),
        )
        assertEquals(
            (1..5).associate { "Channel $it" to "News" } + ("Channel 6" to ""),
            dao.getByPlaylistUrl(liveUrl).associate { it.title to it.category },
        )
    }

    @Test
    fun aLargeLossInAnAccountWaitsForConfirmation() = runBlocking {
        updateLives(lives(1..200))
        // As the first import of an account writes them.
        dao.getByPlaylistUrl(liveUrl).forEach { channel ->
            dao.insertOrReplace(channel.copy(url = channel.url.replace(".ts", ".m3u8")))
        }
        assertEquals(null, updateLives(lives(151..220)))
        assertEquals(
            (1..220).map { "Channel $it" }.sorted(),
            dao.getByPlaylistUrl(liveUrl).map(Channel::title).sorted(),
        )
    }

    @Test
    fun theUserAgentOfAnAccountIsUsedForAllOfIt() = runBlocking {
        updateLives(lives(1..2))
        assertFalse("Special/1.0" in userAgents)
        database.playlistDao().insertOrReplace(
            Playlist(
                title = "Films",
                url = XtreamInput.encodeToPlaylistUrl(input.copy(type = DataSource.Xtream.TYPE_VOD)),
                source = DataSource.Xtream,
                userAgent = "Special/1.0",
            )
        )
        userAgents.clear()
        updateLives(lives(1..2))
        assertEquals(setOf<String?>("Special/1.0"), userAgents.toSet())
        assertEquals(3, userAgents.size)
    }

    // What is new

    private var films = listOf(1, 2, 3)
    private var series = mapOf(1 to "2026-01-01", 2 to "2026-02-01")
    private var episodes = 2
    private var filmDates = emptyMap<Int, LocalDate>()

    private val seriesRepository = SeriesRepositoryImpl(context, OkHttpClient(), repository, dao)

    private fun urlOf(type: String) = XtreamInput.encodeToPlaylistUrl(input.copy(type = type))
    private val filmsUrl get() = urlOf(DataSource.Xtream.TYPE_VOD)
    private val seriesUrl get() = urlOf(DataSource.Xtream.TYPE_SERIES)
    private suspend fun titles(url: String) = dao.getByPlaylistUrl(url).map(Channel::title).sorted()

    /** A whole panel, whose link lists the same as its account. */
    private fun panel(request: RecordedRequest): MockResponse = MockResponse(
        body = when (request.url.queryParameter("action")) {
            null -> if (request.url.encodedPath != "/get.php") {
                """{"user_info":{"auth":1,"status":"Active","allowed_output_formats":["ts"]},"server_info":{}}"""
            } else {
                "#EXTM3U\n#EXTINF:-1,Film 1\n${server.url("/movie/u/p/1.mp4")}\n" +
                    "#EXTINF:-1,Series 1 S01E01\n${server.url("/series/u/p/100.mp4")}\n"
            }
            "get_live_categories", "get_vod_categories", "get_series_categories" -> categories
            "get_live_streams" -> lives(1..3)
            "get_vod_streams" -> films.joinToString(",", "[", "]") {
                """{"stream_id":$it,"name":"Film $it","category_id":"2","container_extension":"mp4","releaseDate":"${filmDates[it] ?: ""}"}"""
            }
            "get_series" -> series.entries.joinToString(",", "[", "]") { (id, date) ->
                """{"series_id":$id,"name":"Series $id","category_id":"2","releaseDate":"$date"}"""
            }
            "get_series_info" -> (1..episodes).joinToString(",", """{"info":{},"episodes":{"1":[""", "]}}") {
                """{"id":"10$it","episode_num":"$it","title":"Episode $it","container_extension":"mp4"}"""
            }
            else -> "[]"
        }
    )

    private suspend fun addAccount() {
        answer = ::panel
        repository.xtreamOrThrow("TV", input.basicUrl, input.username, input.password, null) {}
    }

    private fun releasesWork() = WorkManager.getInstance(context)
        .getWorkInfosForUniqueWork("series-now").get().map { it.id }

    @Test
    fun everyWayToAddAnAccountLooksForItsReleases() = runBlocking {
        answer = ::panel
        val link = server.url("/get.php?username=u&password=p&type=m3u_plus&output=ts").toString()
        val ways = mapOf<String, suspend () -> Unit>(
            "login" to { addAccount() },
            "link" to { repository.m3uOrThrow("TV", link) {} },
        )
        ways.forEach { (name, add) ->
            listOf(liveUrl, filmsUrl, seriesUrl).forEach { url ->
                dao.deleteByPlaylistUrl(url)
                database.playlistDao().deleteByUrl(url)
            }
            val before = releasesWork()
            add()
            assertEquals(name, listOf("Series 1", "Series 2"), titles(seriesUrl))
            assertEquals(name, 1, releasesWork().size)
            assertTrue(name, releasesWork() != before)
        }
    }

    @Test
    fun newFilmsAndSeriesArriveByThemselves() = runBlocking {
        addAccount()
        val lives = dao.getByPlaylistUrl(liveUrl)
        dao.switchFavourite(dao.getByPlaylistUrl(filmsUrl).first { it.title == "Film 1" })
        dao.updateSeen(dao.getByPlaylistUrl(seriesUrl).first { it.title == "Series 1" }.id, 7)
        films = films + 4
        series = series + (3 to "2026-03-01")
        val work = releasesWork()

        assertTrue(repository.refreshTitles())

        assertEquals((1..4).map { "Film $it" }, titles(filmsUrl))
        assertEquals((1..3).map { "Series $it" }, titles(seriesUrl))
        assertEquals(listOf("Film 1"), dao.getByPlaylistUrl(filmsUrl).filter(Channel::favourite).map(Channel::title))
        assertEquals(7L, dao.getByPlaylistUrl(seriesUrl).first { it.title == "Series 1" }.seen)
        assertEquals(lives, dao.getByPlaylistUrl(liveUrl))
        // Whoever brings the titles looks for the dates right after, and not twice.
        assertEquals(work, releasesWork())
    }

    @Test
    fun aPanelThatIsDownLosesNothingAndAPlaylistRemovedStaysAway() = runBlocking {
        addAccount()
        database.playlistDao().deleteByUrl(filmsUrl)
        dao.deleteByPlaylistUrl(filmsUrl)
        answer = { MockResponse(code = 503) }
        assertFalse(repository.refreshTitles())
        assertEquals(listOf("Series 1", "Series 2"), titles(seriesUrl))
        answer = ::panel
        assertTrue(repository.refreshTitles())
        assertEquals(null, database.playlistDao().get(filmsUrl))
        assertEquals(0, dao.countByPlaylistUrl(filmsUrl))
    }

    @Test
    fun aNewSeriesGoesFirstAndAnEmptyAnswerKeepsTheDates() = runBlocking {
        addAccount()
        assertTrue(seriesRepository.refreshReleases())
        assertEquals(listOf("2", "1"), seriesRepository.releases.first()[seriesUrl])
        series = series + (3 to "2026-03-01") + (4 to "2999-01-01")
        assertTrue(repository.refreshTitles())
        assertTrue(seriesRepository.refreshReleases())
        val latest = seriesRepository.releases.first().getValue(seriesUrl)
        assertEquals(listOf("3", "2", "1"), latest)
        assertEquals(3, dao.getVisibleByRelationIds(seriesUrl, latest).size)

        series = emptyMap()
        seriesRepository.refreshReleases()
        assertEquals(latest, seriesRepository.releases.first()[seriesUrl])
    }

    @Test
    fun filmsAreDatedWhenTheServerTells() = runBlocking {
        addAccount()
        assertTrue(seriesRepository.refreshReleases())
        assertEquals(null, seriesRepository.releases.first()[filmsUrl])

        val today = LocalDate.now()
        filmDates = mapOf(1 to today.minusDays(9), 2 to today.minusDays(2), 3 to today.minusYears(5))
        assertTrue(seriesRepository.refreshReleases())
        val latest = seriesRepository.releases.first().getValue(filmsUrl)
        assertEquals(listOf("2", "1"), latest)
        assertEquals(2, dao.getVisibleByRelationIds(filmsUrl, latest).size)
        assertEquals(listOf("2", "1"), seriesRepository.releases.first()[seriesUrl])
    }

    @Test
    fun aNewEpisodeOfAFinishedSeriesIsOffered() = runBlocking {
        addAccount()
        val channel = dao.getByPlaylistUrl(seriesUrl).first { it.title == "Series 1" }
        val store = CurrentEpisodeStore(context)
        store.finish(channel.url, FinishedSeries(seriesUrl, repository.readEpisodesOrThrow(channel).last()))

        seriesRepository.followSeries()
        assertFalse(seriesRepository.hasNewEpisode(channel))

        episodes = 3
        assertEquals(3, repository.readEpisodesOrThrow(channel).size)
        // The daily update writes the series again, and it has to be found after that.
        assertTrue(repository.refreshTitles())
        seriesRepository.followSeries()
        assertTrue(seriesRepository.hasNewEpisode(channel))
        assertEquals("103", store[channel.url]?.id)
        assertTrue(dao.getByPlaylistUrl(seriesUrl).first { it.title == "Series 1" }.seen > 0)
    }
}
