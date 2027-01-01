package com.m3u.data.repository.title

import com.m3u.data.api.OkhttpClient
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.DataSource
import com.m3u.data.parser.xtream.XtreamInput
import com.m3u.data.parser.xtream.XtreamParser
import com.m3u.data.repository.playlist.xtreamStreamId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Remembers the last summaries, so opening a title again asks for nothing. */
@Singleton
internal class TitleDetailsStore @Inject constructor(
    @OkhttpClient(true) okHttpClient: OkHttpClient,
) : TitleDetailsRepository {
    private val client = okHttpClient.newBuilder()
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()
    private val known = MutableStateFlow<Map<String, TitleDetails>>(emptyMap())

    override fun observe(title: Channel): Flow<TitleDetails?> =
        known.map { it[title.url] }.distinctUntilChanged()

    override suspend fun load(film: Channel): Boolean {
        if (film.url in known.value) return true
        val request = film.infoRequestOrNull() ?: return false
        val info = try {
            runInterruptible(Dispatchers.IO) { read(request) }
        } catch (_: IOException) {
            return false
        }
        keep(film, info)
        return true
    }

    fun keep(title: Channel, info: JsonElement?) {
        val details = parseTitleDetails(info)
        known.update { before ->
            // The oldest go first: maps keep the order things were added in.
            (before - title.url + (title.url to details)).let { all ->
                if (all.size <= MAX_KEPT) all
                else all.entries.drop(all.size - MAX_KEPT).associate { it.toPair() }
            }
        }
    }

    private fun read(request: Request): JsonElement? = client.newCall(request).execute().use { response ->
        if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
        val answer = runCatching {
            Json.parseToJsonElement(response.peekBody(MAX_ANSWER_BYTES).string())
        }.getOrNull()
        (answer as? JsonObject)?.get("info")
    }

    private fun Channel.infoRequestOrNull(): Request? {
        val id = url.xtreamStreamId().toLongOrNull() ?: return null
        val input = XtreamInput.decodeFromPlaylistUrlOrNull(playlistUrl)
            ?.takeIf { it.type == DataSource.Xtream.TYPE_VOD }
            ?: return null
        return runCatching {
            Request.Builder()
                .url(
                    XtreamParser.createInfoUrl(
                        input.basicUrl,
                        input.username,
                        input.password,
                        "action" to "get_vod_info",
                        "vod_id" to id,
                    )
                )
                .build()
        }.getOrNull()
    }

    private companion object {
        const val CALL_TIMEOUT_SECONDS = 10L
        const val MAX_ANSWER_BYTES = 1024L * 1024L
        const val MAX_KEPT = 50
    }
}
