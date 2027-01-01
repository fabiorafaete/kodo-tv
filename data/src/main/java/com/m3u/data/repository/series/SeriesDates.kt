package com.m3u.data.repository.series

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.DecodeSequenceMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeToSequence
import java.io.InputStream

private const val MAX_RELEASES = 300
private val DATE = Regex("""^(?:19|20)\d{2}-\d{2}-\d{2}""")
private val JSON = Json { ignoreUnknownKeys = true }

/**
 * Reads the list of series or films of a server one at a time, as it may have tens of thousands.
 *
 * @param today as in 2026-12-31. What comes out after it is announced, not released.
 * @param since what came out before it does not count.
 * @return their identifiers, the latest premiere first, or null when the list has nothing at all.
 */
@OptIn(ExperimentalSerializationApi::class)
internal fun readReleases(answer: InputStream, today: String, since: String = ""): List<String>? {
    var isEmpty = true
    val releases = JSON
        .decodeToSequence<DatedTitle>(answer, DecodeSequenceMode.ARRAY_WRAPPED)
        .onEach { isEmpty = false }
        .mapNotNull { title ->
            val id = title.seriesId.text() ?: title.filmId.text() ?: return@mapNotNull null
            val date = listOf(title.releaseDate, title.otherReleaseDate)
                .firstNotNullOfOrNull { it.text()?.let(DATE::find)?.value }
                ?: return@mapNotNull null
            if (date in since..today) id to date else null
        }
        .sortedByDescending { (_, date) -> date }
        .map { (id, _) -> id }
        .distinct()
        .take(MAX_RELEASES)
        .toList()
    return releases.takeUnless { isEmpty }
}

private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }

@Serializable
private data class DatedTitle(
    @SerialName("series_id") val seriesId: JsonElement? = null,
    @SerialName("stream_id") val filmId: JsonElement? = null,
    @SerialName("releaseDate") val releaseDate: JsonElement? = null,
    @SerialName("release_date") val otherReleaseDate: JsonElement? = null,
)
