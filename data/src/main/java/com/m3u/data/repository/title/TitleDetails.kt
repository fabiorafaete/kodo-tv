package com.m3u.data.repository.title

import androidx.compose.runtime.Immutable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** What the server tells about a film or a series. Any of it may be missing. */
@Immutable
data class TitleDetails(
    val plot: String? = null,
    val year: Int? = null,
    val genre: String? = null,
    val duration: Duration? = null,
    /** From 0 to 10. */
    val rating: Double? = null,
    val cast: String? = null,
    val director: String? = null,
)

/** Reads the `info` of `get_vod_info` and `get_series_info`, whose names and types vary by server. */
internal fun parseTitleDetails(info: JsonElement?): TitleDetails {
    val fields = info as? JsonObject ?: return TitleDetails()
    return TitleDetails(
        plot = fields.text("plot", "description", "overview"),
        year = fields.text("releasedate", "releaseDate", "release_date", "year")
            ?.let { YEAR.find(it)?.value?.toInt() },
        genre = fields.text("genre")?.commaSeparated(),
        duration = fields.duration(),
        rating = fields.text("rating")?.replace(',', '.')?.toDoubleOrNull()
            ?.takeIf { it > 0.0 && it <= 10.0 },
        cast = fields.text("cast", "actors")?.commaSeparated(),
        director = fields.text("director")?.commaSeparated(),
    )
}

private val YEAR = Regex("""\b(?:19|20)\d{2}\b""")
private val NOTHING = setOf("n/a", "null", "none", "undefined", "[]", "-")

private fun JsonObject.text(vararg names: String): String? = names.firstNotNullOfOrNull { name ->
    when (val value = get(name)) {
        is JsonPrimitive -> value.contentOrNull
        is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString()
        else -> null
    }
        ?.trim()
        ?.takeIf { it.isNotEmpty() && it.lowercase() !in NOTHING }
}

private fun String.commaSeparated(): String? = split(',', '/', '|')
    .map(String::trim)
    .filter(String::isNotEmpty)
    .distinct()
    .joinToString()
    .ifEmpty { null }

private fun JsonObject.duration(): Duration? {
    val seconds = text("duration_secs")?.toDoubleOrNull()?.toLong()?.seconds
    val clock = text("duration")?.split(':')?.map { it.trim().toIntOrNull() }?.let { parts ->
        if (parts.size !in 2..3 || null in parts) null
        else parts[0]!!.hours + parts[1]!!.minutes
    }
    // The usual length of an episode, in minutes.
    val run = text("episode_run_time")?.toIntOrNull()?.minutes
    return listOfNotNull(seconds, clock, run).firstOrNull { it >= 1.minutes && it < 24.hours }
}
