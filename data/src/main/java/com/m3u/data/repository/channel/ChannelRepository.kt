package com.m3u.data.repository.channel

import androidx.paging.PagingData
import androidx.paging.PagingSource
import com.m3u.core.foundation.wrapper.Sort
import com.m3u.data.database.model.AdjacentChannels
import com.m3u.data.database.model.Channel
import com.m3u.data.repository.parental.ContentRule
import com.m3u.data.repository.parental.LeftOut
import kotlinx.coroutines.flow.Flow
import kotlin.time.Duration

interface ChannelRepository {
    val contentRule: Flow<ContentRule>

    /** For [search] and [pagingAllMixed]. */
    val leftOutOfSearch: Flow<LeftOut>

    /** For [pagingAllFavorite]. */
    val leftOutOfFavourites: Flow<LeftOut>

    fun observe(id: Int): Flow<Channel?>

    fun observeAllByPlaylistUrl(playlistUrl: String): Flow<List<Channel>>
    fun observeRelationIdsByPlaylistUrl(playlistUrl: String): Flow<List<String>>
    fun pagingAll(query: String): PagingSource<Int, Channel>
    fun pagingAllByPlaylistUrl(
        url: String,
        category: String,
        query: String,
        sort: Sort
    ): PagingSource<Int, Channel>

    /** The whole playlist, without categories. */
    fun pagingAllMixed(url: String, query: String, leftOut: LeftOut): PagingSource<Int, Channel>

    suspend fun get(id: Int): Channel?
    fun observeAdjacentChannels(
        channelId: Int,
        playlistUrl: String,
        category: String,
    ): Flow<AdjacentChannels>

    suspend fun getByPlaylistUrl(playlistUrl: String): List<Channel>
    suspend fun getByRelationIds(relationIds: List<String>): List<Channel>
    suspend fun favouriteOrUnfavourite(id: Int)
    suspend fun hide(id: Int, target: Boolean)
    suspend fun reportPlayed(id: Int)

    // What follows is for the first screen, so none of it is adult.
    suspend fun getPlayedRecently(): Channel?
    fun observePlayedRecently(): Flow<Channel?>
    fun observeContinueWatchingVodAndSeries(): Flow<List<Channel>>
    fun observeRecentlyPlayed(limit: Int): Flow<List<Channel>>

    /** The first channels of a category that are not hidden, in the order the playlist has them. */
    suspend fun getVisibleByCategory(playlistUrl: String, category: String, limit: Int): List<Channel>

    suspend fun getVisibleByRelationIds(playlistUrl: String, relationIds: List<String>): List<Channel>
    fun observeAllUnseenFavorites(limit: Duration): Flow<List<Channel>>
    fun observeAllFavorite(): Flow<List<Channel>>
    fun pagingAllFavorite(sort: Sort, leftOut: LeftOut): PagingSource<Int, Channel>
    fun observeAllHidden(): Flow<List<Channel>>
    /** Looks only inside [playlistUrl] when it is given. */
    fun search(query: String, leftOut: LeftOut, playlistUrl: String? = null): PagingSource<Int, Channel>
}
