package com.m3u.data.service.internal

import android.content.Context
import androidx.core.content.edit
import com.m3u.data.parser.xtream.XtreamEpisodeInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val MAX_CREDITS_MILLIS = 5 * 60_000L
private const val MIN_CREDITS_MILLIS = 30_000L

/**
 * Whether only the credits are left: the last 5%, at most five minutes. The local server applies
 * the same rule to what is watched on a TV.
 */
internal fun isNearEnd(positionMillis: Long, durationMillis: Long): Boolean {
    if (durationMillis <= 0L) return false
    val shortest = minOf(MIN_CREDITS_MILLIS, durationMillis / 10)
    val credits = (durationMillis / 20).coerceIn(shortest, MAX_CREDITS_MILLIS)
    return durationMillis - positionMillis <= credits
}

/** Which episode of each series comes next. A series without one is not being watched. */
internal class CurrentEpisodeStore(context: Context) {
    private val preferences = context.getSharedPreferences("current-episodes", Context.MODE_PRIVATE)

    operator fun get(seriesUrl: String): XtreamEpisodeInfo? {
        val stored = preferences.getString(seriesUrl, null) ?: return null
        return runCatching { Json.decodeFromString<StoredEpisode>(stored) }.getOrNull()?.let {
            XtreamEpisodeInfo(
                containerExtension = it.extension,
                episodeNum = it.number,
                id = it.id,
                title = it.title,
            )
        }
    }

    operator fun set(seriesUrl: String, episode: XtreamEpisodeInfo?) {
        preferences.edit {
            if (episode == null) {
                remove(seriesUrl)
            } else {
                val stored = StoredEpisode(
                    id = episode.id,
                    extension = episode.containerExtension,
                    number = episode.episodeNum,
                    title = episode.title,
                )
                putString(seriesUrl, Json.encodeToString(stored))
            }
        }
    }

    @Serializable
    private data class StoredEpisode(
        val id: String?,
        val extension: String?,
        val number: String?,
        val title: String?,
    )
}
