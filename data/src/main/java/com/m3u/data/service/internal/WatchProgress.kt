package com.m3u.data.service.internal

import android.content.Context
import androidx.core.content.edit
import com.m3u.data.parser.xtream.XtreamEpisodeInfo
import com.m3u.data.service.WatchProgress
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val MAX_CREDITS_MILLIS = 5 * 60_000L
private const val MIN_CREDITS_MILLIS = 30_000L
private const val SHORTEST_EPISODE_MILLIS = 60_000L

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

/**
 * Whether the next episode follows. Not after the short clips that providers send in place of a video,
 * which would run through the whole series, nor after a video that was cut off.
 */
internal fun isEpisodeOver(positionMillis: Long, durationMillis: Long): Boolean =
    durationMillis >= SHORTEST_EPISODE_MILLIS && isNearEnd(positionMillis, durationMillis)

/**
 * Kept in one value, because the cache throws everything away when it is opened with more of them.
 * What was stored before is the position alone.
 */
internal fun encodeProgress(progress: WatchProgress): String =
    "${progress.position}/${progress.duration}/${progress.finished}"

internal fun decodeProgress(stored: String?): WatchProgress {
    val parts = stored.orEmpty().split('/')
    return WatchProgress(
        position = parts[0].toLongOrNull() ?: -1L,
        duration = parts.getOrNull(1)?.toLongOrNull() ?: -1L,
        finished = parts.getOrNull(2).toBoolean(),
    )
}

/** The one after [last], also when the server gave the episodes other identifiers. */
internal fun List<XtreamEpisodeInfo>.episodeAfter(last: XtreamEpisodeInfo): XtreamEpisodeInfo? {
    val index = indexOfFirst { it.id == last.id }.takeIf { it >= 0 }
        ?: indexOfFirst { it.season == last.season && it.episodeNum == last.episodeNum }
    return if (index < 0) null else getOrNull(index + 1)
}

/** A series watched up to its last episode, which may still get others. */
internal data class FinishedSeries(val playlistUrl: String, val episode: XtreamEpisodeInfo)

/** Which episode of each series comes next. A series without one is not being watched. */
internal class CurrentEpisodeStore(context: Context) {
    private val current = context.getSharedPreferences("current-episodes", Context.MODE_PRIVATE)
    private val finished = context.getSharedPreferences("finished-series", Context.MODE_PRIVATE)
    private val new = context.getSharedPreferences("new-episodes", Context.MODE_PRIVATE)

    operator fun get(seriesUrl: String): XtreamEpisodeInfo? =
        decode<StoredEpisode>(current.getString(seriesUrl, null))?.toEpisode()

    operator fun set(seriesUrl: String, episode: XtreamEpisodeInfo?) {
        current.edit {
            if (episode == null) remove(seriesUrl)
            else putString(seriesUrl, Json.encodeToString(StoredEpisode(episode)))
        }
        if (seriesUrl in new) new.edit { remove(seriesUrl) }
        forgetFinished(seriesUrl)
    }

    fun isNew(seriesUrl: String): Boolean = seriesUrl in new

    fun finish(seriesUrl: String, series: FinishedSeries) = finished.edit {
        val stored = StoredFinishedSeries(series.playlistUrl, StoredEpisode(series.episode))
        putString(seriesUrl, Json.encodeToString(stored))
    }

    fun finishedSeries(): Map<String, FinishedSeries> = finished.all.entries
        .mapNotNull { (url, stored) ->
            decode<StoredFinishedSeries>(stored as? String)
                ?.let { url to FinishedSeries(it.playlistUrl, it.episode.toEpisode()) }
        }
        .toMap()

    fun forgetFinished(seriesUrl: String) {
        if (seriesUrl in finished) finished.edit { remove(seriesUrl) }
    }

    /** @return false when the series is no longer as it was in [before]. */
    fun offerNew(seriesUrl: String, before: FinishedSeries, episode: XtreamEpisodeInfo): Boolean {
        if (finishedSeries()[seriesUrl] != before) return false
        set(seriesUrl, episode)
        new.edit { putBoolean(seriesUrl, true) }
        return true
    }

    private inline fun <reified T> decode(stored: String?): T? =
        stored?.let { runCatching { Json.decodeFromString<T>(it) }.getOrNull() }

    @Serializable
    private data class StoredFinishedSeries(val playlistUrl: String, val episode: StoredEpisode)

    @Serializable
    private data class StoredEpisode(
        val id: String?,
        val extension: String?,
        val number: String?,
        val title: String?,
        val season: Int? = null,
    ) {
        constructor(episode: XtreamEpisodeInfo) : this(
            id = episode.id,
            extension = episode.containerExtension,
            number = episode.episodeNum,
            title = episode.title,
            season = episode.season,
        )

        fun toEpisode() = XtreamEpisodeInfo(
            containerExtension = extension,
            episodeNum = number,
            id = id,
            title = title,
            season = season,
        )
    }
}
