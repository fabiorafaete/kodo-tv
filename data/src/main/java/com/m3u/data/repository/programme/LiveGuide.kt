package com.m3u.data.repository.programme

import com.m3u.data.api.OkhttpClient
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.DataSource
import com.m3u.data.database.model.Programme
import com.m3u.data.parser.xtream.XtreamInput
import com.m3u.data.parser.xtream.XtreamParser
import com.m3u.data.repository.playlist.xtreamStreamId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

/**
 * Asks an Xtream server what is on a few channels now, instead of downloading its whole guide.
 *
 * An answer is kept until its programme ends, so opening a screen again asks for nothing.
 */
@Singleton
internal class LiveGuide @Inject constructor(
    @OkhttpClient(true) okHttpClient: OkHttpClient,
) {
    private class Answer(val programme: Programme?, val validUntil: Long)

    private val client = okHttpClient.newBuilder()
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()
    private val answers = ConcurrentHashMap<String, Answer>()
    private val permits = Semaphore(MAX_CALLS_AT_ONCE)

    /** By channel id. A channel whose server says nothing about it is left out. */
    suspend fun programmesNow(channels: List<Channel>): Map<Int, Programme> = coroutineScope {
        channels
            .map { channel -> async { programmeNow(channel)?.let { channel.id to it } } }
            .awaitAll()
            .filterNotNull()
            .toMap()
    }

    private suspend fun programmeNow(channel: Channel): Programme? {
        val request = channel.shortGuideRequestOrNull() ?: return null
        return permits.withPermit {
            val now = now()
            answers[channel.url]
                ?.takeIf { answer -> now < answer.validUntil }
                ?.let { answer -> return@withPermit answer.programme }
            val programme = try {
                runInterruptible(Dispatchers.IO) { read(request) }
                    ?.let { body -> parseShortGuide(body, channel.relationId.orEmpty(), now) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
                null
            }
            answers[channel.url] = Answer(
                programme = programme,
                validUntil = programme?.end ?: (now + SILENCE.inWholeMilliseconds),
            )
            programme
        }
    }

    private fun read(request: Request): String? = client.newCall(request).execute().use { response ->
        // Some servers ignore the question and send everything they have.
        if (response.isSuccessful) response.peekBody(MAX_ANSWER_BYTES).string() else null
    }

    private fun Channel.shortGuideRequestOrNull(): Request? {
        val streamId = url.xtreamStreamId().toLongOrNull() ?: return null
        val input = runCatching { XtreamInput.decodeFromPlaylistUrl(playlistUrl) }.getOrNull()
            ?.takeIf { it.type == DataSource.Xtream.TYPE_LIVE }
            ?: return null
        return runCatching {
            Request.Builder()
                .url(
                    XtreamParser.createInfoUrl(
                        input.basicUrl,
                        input.username,
                        input.password,
                        "action" to "get_short_epg",
                        "stream_id" to streamId,
                        "limit" to 2,
                    )
                )
                .build()
        }.getOrNull()
    }

    private fun now(): Long = Clock.System.now().toEpochMilliseconds()

    private companion object {
        const val CALL_TIMEOUT_SECONDS = 8L
        const val MAX_CALLS_AT_ONCE = 4
        const val MAX_ANSWER_BYTES = 256L * 1024L

        /** How long to wait before asking again about a channel that got no answer. */
        val SILENCE = 10.minutes
    }
}

/** The programme on at [now] in the answer to `get_short_epg`, or null when it does not say. */
internal fun parseShortGuide(body: String, relationId: String, now: Long): Programme? {
    val listings = runCatching { Json.parseToJsonElement(body) }.getOrNull()
        .let { it as? JsonObject }
        ?.get("epg_listings") as? JsonArray
        ?: return null
    return listings.asSequence()
        .filterIsInstance<JsonObject>()
        .mapNotNull { listing ->
            Programme(
                channelId = relationId,
                epgUrl = "",
                start = listing.seconds("start_timestamp") ?: return@mapNotNull null,
                end = listing.seconds("stop_timestamp") ?: return@mapNotNull null,
                title = listing.text("title").ifBlank { return@mapNotNull null },
                description = listing.text("description"),
                categories = emptyList(),
            )
        }
        .firstOrNull { programme -> now in programme.start until programme.end }
}

private fun JsonObject.string(name: String): String? =
    (get(name) as? JsonPrimitive)?.contentOrNull

private fun JsonObject.seconds(name: String): Long? =
    string(name)?.toLongOrNull()?.let { it * 1_000L }

private val TITLES = Base64.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL)

/** Servers send Base64, and a few plain text. */
private fun JsonObject.text(name: String): String {
    val raw = string(name).orEmpty()
    return runCatching {
        TITLES.decode(raw.filterNot { it == '\n' || it == '\r' })
            .decodeToString(throwOnInvalidSequence = true)
    }
        .getOrNull()
        ?.takeIf { decoded -> decoded.none { it.isISOControl() && !it.isWhitespace() } }
        .let { it ?: raw }
        .trim()
}
