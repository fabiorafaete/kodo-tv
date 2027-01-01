package com.m3u.data.repository.series

import com.m3u.data.database.model.Channel
import kotlinx.coroutines.flow.Flow

interface SeriesRepository {
    /**
     * By the address of the playlist, the identifiers of the series or films that came out last, latest
     * first. Only of the servers that say when each one did.
     */
    val releases: Flow<Map<String, List<String>>>

    /** Whether the episode to go on with came out after all the others were watched. */
    suspend fun hasNewEpisode(series: Channel): Boolean

    /** @return false when some server did not answer. */
    suspend fun refreshReleases(): Boolean

    /** Looks for new episodes of the series watched to the end. */
    suspend fun followSeries()
}
