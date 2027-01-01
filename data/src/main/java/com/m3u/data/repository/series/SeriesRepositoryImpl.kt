package com.m3u.data.repository.series

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import com.m3u.data.api.OkhttpClient
import com.m3u.data.database.dao.ChannelDao
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.DataSource
import com.m3u.data.parser.xtream.XtreamInput
import com.m3u.data.parser.xtream.XtreamParser
import com.m3u.data.repository.playlist.PlaylistRepository
import com.m3u.data.service.internal.CurrentEpisodeStore
import com.m3u.data.service.internal.episodeAfter
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

@Singleton
internal class SeriesRepositoryImpl @Inject constructor(
    @ApplicationContext context: Context,
    @OkhttpClient(true) private val okHttpClient: OkHttpClient,
    private val playlistRepository: PlaylistRepository,
    private val channelDao: ChannelDao,
) : SeriesRepository {
    private val preferences by lazy { context.getSharedPreferences("series-releases", Context.MODE_PRIVATE) }
    private val episodes = CurrentEpisodeStore(context)
    private val known by lazy { MutableStateFlow(readKnown()) }

    override val releases: Flow<Map<String, List<String>>> = flow { emitAll(known) }.flowOn(Dispatchers.IO)

    override suspend fun hasNewEpisode(series: Channel): Boolean =
        withContext(Dispatchers.IO) { episodes.isNew(series.url) }

    override suspend fun refreshReleases(): Boolean = withContext(Dispatchers.IO) {
        val before = known.value
        var isComplete = true
        val after = playlistRepository.getAll()
            .mapNotNull { playlist ->
                XtreamInput.decodeFromPlaylistUrlOrNull(playlist.url)
                    ?.takeIf { it.type == DataSource.Xtream.TYPE_SERIES || it.type == DataSource.Xtream.TYPE_VOD }
                    ?.let { playlist.url to it }
            }
            .associate { (url, input) ->
                url to try {
                    // A busy server may answer with an empty list, which must not erase the good one.
                    readReleases(input) ?: before[url].orEmpty()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Without its message, which may have the address of the server.
                    Log.w(TAG, "releases unavailable: ${e.javaClass.simpleName}")
                    isComplete = false
                    before[url].orEmpty()
                }
            }
            .filterValues { it.isNotEmpty() }
        Log.i(TAG, "releases of ${after.size} playlists: ${after.values.map { it.size }}")
        if (after != before) {
            preferences.edit {
                clear()
                after.forEach { (url, ids) -> putString(url, ids.joinToString(",")) }
            }
            known.value = after
        }
        isComplete
    }

    override suspend fun followSeries() = withContext(Dispatchers.IO) {
        episodes.finishedSeries().forEach { (seriesUrl, finished) ->
            val series = channelDao.getByPlaylistUrlAndUrl(finished.playlistUrl, seriesUrl)
            if (series == null) {
                episodes.forgetFinished(seriesUrl)
                return@forEach
            }
            val next = try {
                playlistRepository.readEpisodesOrThrow(series).episodeAfter(finished.episode)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "episodes unavailable: ${e.javaClass.simpleName}")
                null
            }
            // Someone may have started it again while the server answered.
            if (next != null && episodes.offerNew(seriesUrl, finished, next)) {
                // Brings it to the front of what is being watched.
                channelDao.updateSeen(series.id, Clock.System.now().toEpochMilliseconds())
            }
        }
    }

    private suspend fun readReleases(input: XtreamInput): List<String>? {
        val isFilms = input.type == DataSource.Xtream.TYPE_VOD
        val request = Request.Builder()
            .url(
                XtreamParser.createInfoUrl(
                    input.basicUrl,
                    input.username,
                    input.password,
                    "action" to if (isFilms) "get_vod_streams" else "get_series",
                )
            )
            .build()
        return runInterruptible {
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val today = LocalDate.now()
                readReleases(
                    answer = response.body.byteStream(),
                    today = today.toString(),
                    // Servers that only date old films have a category that tells better what is new.
                    since = if (isFilms) today.minusYears(1).toString() else "",
                )
            }
        }
    }

    private fun readKnown(): Map<String, List<String>> = preferences.all.entries
        .mapNotNull { (url, ids) -> (ids as? String)?.let { url to it.split(',') } }
        .toMap()

    private companion object {
        const val TAG = "KodoTV_Series"
    }
}
