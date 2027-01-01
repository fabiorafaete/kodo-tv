package com.m3u.data.repository.channel

import androidx.paging.PagingSource
import com.m3u.core.foundation.architecture.preferences.Settings
import com.m3u.core.foundation.wrapper.Sort
import com.m3u.data.database.dao.ChannelDao
import com.m3u.data.database.dao.PlaylistDao
import com.m3u.data.database.model.AdjacentChannels
import com.m3u.data.database.model.Channel
import com.m3u.data.repository.parental.ContentFilter
import com.m3u.data.repository.parental.ContentRule
import com.m3u.data.repository.parental.LeftOut
import com.m3u.data.repository.playlist.PlaylistDataMaintenanceCoordinator
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import kotlin.time.Clock
import kotlin.time.Duration

internal class ChannelRepositoryImpl @Inject constructor(
    private val channelDao: ChannelDao,
    private val playlistDao: PlaylistDao,
    private val settings: Settings,
    private val contentFilter: ContentFilter,
) : ChannelRepository {
    override val contentRule: Flow<ContentRule> = contentFilter.rule
    override val leftOutOfSearch: Flow<LeftOut> = contentFilter.leftOutOfSearch
    override val leftOutOfFavourites: Flow<LeftOut> = contentFilter.leftOutOfFavourites

    override fun observe(id: Int): Flow<Channel?> = channelDao
        .observeById(id)
        .catch { emit(null) }

    override fun observeAllByPlaylistUrl(playlistUrl: String): Flow<List<Channel>> = channelDao
        .observeAllByPlaylistUrl(playlistUrl)
        .catch { emit(emptyList()) }

    override fun observeRelationIdsByPlaylistUrl(playlistUrl: String): Flow<List<String>> = channelDao
        .observeRelationIdsByPlaylistUrl(playlistUrl)
        .catch { emit(emptyList()) }

    override fun pagingAll(query: String): PagingSource<Int, Channel> {
        return channelDao.pagingAll(query)
    }

    override fun pagingAllByPlaylistUrl(
        url: String,
        category: String,
        query: String,
        sort: Sort
    ): PagingSource<Int, Channel> = when (sort) {
        Sort.UNSPECIFIED -> channelDao.pagingAllByPlaylistUrl(url, category, query)
        Sort.ASC -> channelDao.pagingAllByPlaylistUrlAsc(url, category, query)
        Sort.DESC -> channelDao.pagingAllByPlaylistUrlDesc(url, category, query)
        Sort.RECENTLY -> channelDao.pagingAllByPlaylistUrlRecently(url, category, query)
        Sort.MIXED -> error("pagingAllMixed is the one without categories")
    }

    override fun pagingAllMixed(
        url: String,
        query: String,
        leftOut: LeftOut,
    ): PagingSource<Int, Channel> = channelDao.pagingAllByPlaylistUrlMixed(url, query, leftOut.text)

    override suspend fun get(id: Int): Channel? = channelDao.get(id)

    override fun observeAdjacentChannels(
        channelId: Int,
        playlistUrl: String,
        category: String,
    ): Flow<AdjacentChannels> = channelDao.observeAdjacentChannels(
        channelId = channelId,
        playlistUrl = playlistUrl,
        category = category
    )

    override suspend fun getByPlaylistUrl(playlistUrl: String): List<Channel> = channelDao.getByPlaylistUrl(playlistUrl)

    override suspend fun getByRelationIds(relationIds: List<String>): List<Channel> =
        if (relationIds.isEmpty()) emptyList() else channelDao.getByRelationIds(relationIds)

    override suspend fun favouriteOrUnfavourite(id: Int) {
        val selected = channelDao.get(id) ?: return
        PlaylistDataMaintenanceCoordinator.withExclusive {
            val current = resolveCurrentVersion(selected) ?: return@withExclusive
            channelDao.favouriteOrUnfavourite(current.id, !current.favourite)
        }
    }

    override suspend fun hide(id: Int, target: Boolean) {
        val selected = channelDao.get(id) ?: return
        PlaylistDataMaintenanceCoordinator.withExclusive {
            val current = resolveCurrentVersion(selected) ?: return@withExclusive
            channelDao.hide(current.id, target)
        }
    }

    override suspend fun reportPlayed(id: Int) {
        val selected = channelDao.get(id) ?: return
        PlaylistDataMaintenanceCoordinator.withExclusive {
            val currentVersion = resolveCurrentVersion(selected) ?: return@withExclusive
            val current = kotlin.time.Clock.System.now().toEpochMilliseconds()
            channelDao.updateSeen(currentVersion.id, current)
        }
    }

    private suspend fun resolveCurrentVersion(selected: Channel): Channel? {
        val relationId = selected.relationId?.takeIf(String::isNotBlank)
        val sameId = channelDao.get(selected.id)
        val sameStableIdentity = if (relationId != null) {
            sameId?.relationId == relationId
        } else {
            sameId?.url == selected.url
        }
        if (
            sameId?.playlistUrl == selected.playlistUrl &&
            sameStableIdentity
        ) {
            return sameId
        }
        val sameUrl = channelDao.getByPlaylistUrlAndUrl(
            playlistUrl = selected.playlistUrl,
            url = selected.url,
        )
        if (
            sameUrl != null &&
            (relationId == null || sameUrl.relationId == relationId)
        ) {
            return sameUrl
        }
        return relationId?.let { stableId ->
            channelDao.getByPlaylistUrlAndRelationId(
                playlistUrl = selected.playlistUrl,
                relationId = stableId,
            )
        }
    }

    /** Of a query that failed nothing is known, so nothing is shown. */
    private fun Flow<List<Channel>>.allowedOnHome(): Flow<List<Channel>> =
        combine(contentFilter.rule) { channels, rule -> channels.filter(rule::allowsOnHome) }
            .catch { emit(emptyList()) }

    override suspend fun getPlayedRecently(): Channel? = observePlayedRecently().first()

    override fun observePlayedRecently(): Flow<Channel?> =
        observeRecentlyPlayed(limit = 60).map { it.firstOrNull() }

    override fun observeContinueWatchingVodAndSeries(): Flow<List<Channel>> =
        channelDao.observeContinueWatchingVodAndSeries().allowedOnHome()

    override fun observeRecentlyPlayed(limit: Int): Flow<List<Channel>> =
        channelDao.observeRecentlyPlayed(limit).allowedOnHome()

    override suspend fun getVisibleByCategory(
        playlistUrl: String,
        category: String,
        limit: Int,
    ): List<Channel> = channelDao.getVisibleByCategory(playlistUrl, category, limit)

    override suspend fun getVisibleByRelationIds(
        playlistUrl: String,
        relationIds: List<String>,
    ): List<Channel> =
        if (relationIds.isEmpty()) emptyList()
        else channelDao.getVisibleByRelationIds(playlistUrl, relationIds)

    override fun observeAllUnseenFavorites(limit: Duration): Flow<List<Channel>> =
        channelDao.observeAllUnseenFavorites(
            limit = limit.inWholeMilliseconds,
            current = Clock.System.now().toEpochMilliseconds()
        )
            .allowedOnHome()

    override fun observeAllFavorite(): Flow<List<Channel>> = channelDao.observeAllFavorite()
        .allowedOnHome()

    override fun pagingAllFavorite(sort: Sort, leftOut: LeftOut): PagingSource<Int, Channel> {
        return when (sort) {
            Sort.ASC -> channelDao.pagingAllFavoriteAsc(leftOut.text)
            Sort.DESC -> channelDao.pagingAllFavoriteDesc(leftOut.text)
            Sort.RECENTLY -> channelDao.pagingAllFavoriteRecently(leftOut.text)
            else -> channelDao.pagingAllFavorite(leftOut.text)
        }
    }

    override fun observeAllHidden(): Flow<List<Channel>> = channelDao.observeAllHidden()
        .catch { emit(emptyList()) }

    override fun search(query: String, leftOut: LeftOut, playlistUrl: String?): PagingSource<Int, Channel> {
        return if (playlistUrl == null) channelDao.query(query, leftOut.text)
        else channelDao.queryInPlaylist(playlistUrl, query, leftOut.text)
    }
}
