package com.m3u.data.repository.match

import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.m3u.core.foundation.architecture.preferences.Settings
import com.m3u.data.api.OkhttpClient
import com.m3u.data.database.dao.ChannelDao
import com.m3u.data.database.dao.PlaylistDao
import com.m3u.data.database.dao.ProgrammeDao
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.DataSource
import com.m3u.data.database.model.epgUrlsOrXtreamXmlUrl
import com.m3u.data.parser.xtream.XtreamInput
import com.m3u.data.parser.xtream.XtreamParser
import com.m3u.data.repository.playlist.PlaylistDataMaintenanceCoordinator
import com.m3u.data.repository.playlist.xtreamStreamId
import com.m3u.data.repository.programme.ChannelWithProgramme
import com.m3u.data.repository.programme.guideRefreshedAtKey
import com.m3u.data.worker.SubscriptionWorker
import com.m3u.data.worker.epgSubscriptionWorkName
import dev.oxyroid.parser.xtream.XtreamCategory
import dev.oxyroid.parser.xtream.XtreamLive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

internal class MatchRepositoryImpl @Inject constructor(
    private val playlistDao: PlaylistDao,
    private val channelDao: ChannelDao,
    private val programmeDao: ProgrammeDao,
    private val settings: Settings,
    private val workManager: WorkManager,
    @OkhttpClient(true) okHttpClient: OkHttpClient,
) : MatchRepository {
    private val client = okHttpClient.newBuilder()
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    override suspend fun getVersusProgrammes(
        playlistUrl: String,
        categories: List<String>,
    ): List<ChannelWithProgramme> {
        val epgUrls = playlistDao.get(playlistUrl)?.epgUrlsOrXtreamXmlUrl().orEmpty()
        if (epgUrls.isEmpty() || categories.isEmpty()) return emptyList()
        val programmes = programmeDao.getVersus(playlistUrl, epgUrls, categories, MAX_PROGRAMMES)
        val channels = programmes.map { it.channelId }
            .distinct()
            .chunked(MAX_RELATIONS_AT_ONCE)
            .flatMap { relationIds -> channelDao.getVisibleByRelationIds(playlistUrl, relationIds) }
            .filter { channel -> channel.category in categories }
            .groupBy(Channel::relationId)
        return programmes.mapNotNull { programme ->
            channels[programme.channelId]?.first()?.let { ChannelWithProgramme(it, programme) }
        }
    }

    override suspend fun refreshChannels(
        playlistUrl: String,
        categories: List<String>,
    ): List<Channel> {
        val input = XtreamInput.decodeFromPlaylistUrlOrNull(playlistUrl)
            ?.takeIf { it.type == DataSource.Xtream.TYPE_LIVE }
            ?: return emptyList()
        if (categories.isEmpty()) return emptyList()
        val lives = try {
            ask<XtreamCategory>(input, "action" to "get_live_categories")
                .filter { it.categoryId != null && it.categoryName in categories }
                .take(MAX_CATEGORIES)
                .flatMap { category ->
                    ask<XtreamLive>(
                        input,
                        "action" to "get_live_streams",
                        "category_id" to category.categoryId!!,
                    )
                        // Some servers ignore the category and send everything they have.
                        .filter { it.categoryId == category.categoryId }
                        .take(MAX_CHANNELS)
                        .map { live -> category.categoryName!! to live }
                }
        } catch (_: IOException) {
            return emptyList()
        } catch (_: SerializationException) {
            return emptyList()
        }
        return if (lives.isEmpty()) emptyList()
        else PlaylistDataMaintenanceCoordinator.withExclusive { save(playlistUrl, lives) }
    }

    private suspend fun save(
        playlistUrl: String,
        lives: List<Pair<String, XtreamLive>>,
    ): List<Channel> {
        // The playlist may have been removed in the meantime.
        playlistDao.get(playlistUrl) ?: return emptyList()
        val saved = channelDao.getChannelUrls(playlistUrl)
        // A new channel has the address of any other one, except for its number.
        val sample = saved.firstOrNull()?.url ?: return emptyList()
        val before = sample.substringBeforeLast('/')
        val after = sample.substringAfterLast('/').substringAfter('.', "")
        val idByStream = saved.associate { it.url.xtreamStreamId() to it.id }
        return lives.mapNotNull { (category, live) ->
            val streamId = live.streamId ?: return@mapNotNull null
            val name = live.name?.trim().orEmpty().ifEmpty { return@mapNotNull null }
            val known = idByStream[streamId.toString()]?.let { channelDao.get(it) }
            if (known != null) {
                val renamed = known.copy(title = name)
                // What the person marked stays as it is.
                if (known.title.trim() != name && !known.favourite && !known.hidden) {
                    channelDao.insertOrReplace(renamed)
                }
                renamed.takeUnless(Channel::hidden)
            } else {
                val channel = Channel(
                    url = "$before/$streamId" + if (after.isEmpty()) "" else ".$after",
                    category = category,
                    title = name,
                    cover = live.streamIcon,
                    playlistUrl = playlistUrl,
                    relationId = live.epgChannelId,
                )
                channel.copy(id = channelDao.insertOrReplace(channel).toInt())
            }
        }
    }

    override suspend fun keepGuideFresh(playlistUrl: String) {
        val epgUrls = playlistDao.get(playlistUrl)?.epgUrlsOrXtreamXmlUrl().orEmpty()
        if (epgUrls.isEmpty()) return
        val now = Clock.System.now().toEpochMilliseconds()
        val isOver = epgUrls.all { epgUrl ->
            (programmeDao.getMaxEndByEpgUrl(epgUrl) ?: 0L) < now + AHEAD.inWholeMilliseconds
        }
        val refreshedAt = settings.data.first().let { saved ->
            epgUrls.minOf { epgUrl -> saved[guideRefreshedAtKey(epgUrl)] ?: 0L }
        }
        val age = now - refreshedAt
        val pending = workManager
            .getWorkInfosForUniqueWorkFlow(epgSubscriptionWorkName(playlistUrl))
            .first()
            .map(WorkInfo::state)
        when {
            // Asking again would start it over.
            WorkInfo.State.RUNNING in pending -> Unit

            // A server without a guide is not asked every time the screen opens.
            isOver && age > RETRY.inWholeMilliseconds ->
                SubscriptionWorker.epg(workManager, playlistUrl, ignoreCache = true)

            age > OLD.inWholeMilliseconds ->
                SubscriptionWorker.epg(
                    workManager, playlistUrl, ignoreCache = true, onlyUnmetered = true
                )
        }
        SubscriptionWorker.epgDaily(workManager, playlistUrl)
    }

    private suspend inline fun <reified T> ask(
        input: XtreamInput,
        vararg params: Pair<String, Any>,
    ): List<T> {
        val url = XtreamParser.createInfoUrl(input.basicUrl, input.username, input.password, *params)
        val body = runInterruptible(Dispatchers.IO) {
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                response.peekBody(MAX_ANSWER_BYTES).string()
            }
        }
        return JSON.decodeFromString<List<T>>(body)
    }

    private companion object {
        const val CALL_TIMEOUT_SECONDS = 15L
        const val MAX_ANSWER_BYTES = 4L * 1024L * 1024L
        const val MAX_CATEGORIES = 3
        const val MAX_CHANNELS = 100
        const val MAX_PROGRAMMES = 5_000
        const val MAX_RELATIONS_AT_ONCE = 500

        /** A guide that ends sooner than this has no matches to announce. */
        val AHEAD = 3.hours
        val RETRY = 3.hours
        val OLD = 12.hours
        val JSON = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
            isLenient = true
        }
    }
}
