package com.m3u.data.service.internal

import com.m3u.data.database.model.Channel
import com.m3u.data.parser.xtream.XtreamEpisodeInfo
import kotlin.coroutines.cancellation.CancellationException

/** Remembers the episodes of the series being watched: the provider may be down when one ends. */
internal class EpisodeLists(
    private val read: suspend (series: Channel) -> List<XtreamEpisodeInfo>,
) {
    @Volatile
    private var latest: Pair<String, List<XtreamEpisodeInfo>>? = null

    /** The one before and the one after. After the last known one, a new one may have come out. */
    suspend fun around(
        series: Channel,
        episode: XtreamEpisodeInfo,
    ): Pair<XtreamEpisodeInfo?, XtreamEpisodeInfo?> {
        val known = latest
            ?.takeIf { (url, episodes) -> url == series.url && episodes.any { it.id == episode.id } }
            ?.second
        val episodes = if (known != null && known.last().id != episode.id) {
            known
        } else {
            try {
                read(series).also { latest = series.url to it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                known ?: throw e
            }
        }
        val index = episodes.indexOfFirst { it.id == episode.id }
        if (index < 0) return null to null
        return episodes.getOrNull(index - 1) to episodes.getOrNull(index + 1)
    }
}
