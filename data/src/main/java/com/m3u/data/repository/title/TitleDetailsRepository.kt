package com.m3u.data.repository.title

import com.m3u.data.database.model.Channel
import kotlinx.coroutines.flow.Flow

interface TitleDetailsRepository {
    /**
     * The summary of a film or a series. Null while it is not known; empty details mean that the
     * server had nothing to say. The one of a series arrives together with its episodes.
     */
    fun observe(title: Channel): Flow<TitleDetails?>

    /** Asks the server about a film, once. False when it did not answer. */
    suspend fun load(film: Channel): Boolean
}
