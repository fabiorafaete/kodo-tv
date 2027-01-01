package com.m3u.data.database.dao

import androidx.paging.PagingSource
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import com.m3u.data.database.model.AdjacentChannels
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.ChannelMetadataBase
import com.m3u.data.database.model.ExtensionChannelMetadataOverlay
import kotlinx.coroutines.flow.Flow

@Dao
interface ChannelDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrReplaceAllRaw(vararg channels: Channel): List<Long>

    @Transaction
    suspend fun insertOrReplace(channel: Channel): Long {
        val id = insertOrReplaceAllRaw(channel).single()
        synchronizeMetadataBases(listOf(channel))
        return id
    }

    @Transaction
    suspend fun insertOrReplaceAll(vararg channels: Channel) {
        insertOrReplaceAllRaw(*channels)
        synchronizeMetadataBases(channels.asList())
    }

    @Transaction
    suspend fun insertOrReplaceAllAndReturnIds(vararg channels: Channel): List<Long> {
        val ids = insertOrReplaceAllRaw(*channels)
        synchronizeMetadataBases(channels.asList())
        return ids
    }

    @Upsert
    suspend fun upsertMetadataBases(vararg bases: ChannelMetadataBase)

    @Upsert
    suspend fun upsertMetadataOverlays(vararg overlays: ExtensionChannelMetadataOverlay)

    @Query(
        """
        SELECT * FROM channel_metadata_bases
        WHERE playlist_url = :playlistUrl
        """
    )
    suspend fun getMetadataBases(playlistUrl: String): List<ChannelMetadataBase>

    @Query(
        """
        SELECT * FROM extension_channel_metadata_overlays
        WHERE playlist_url = :playlistUrl AND extension_id = :extensionId
        """
    )
    suspend fun getMetadataOverlays(
        playlistUrl: String,
        extensionId: String,
    ): List<ExtensionChannelMetadataOverlay>

    @Query(
        """
        SELECT * FROM extension_channel_metadata_overlays
        WHERE extension_id = :extensionId
        """
    )
    suspend fun getMetadataOverlays(
        extensionId: String,
    ): List<ExtensionChannelMetadataOverlay>

    @Query(
        """
        DELETE FROM extension_channel_metadata_overlays
        WHERE playlist_url = :playlistUrl AND extension_id = :extensionId
        """
    )
    suspend fun deleteMetadataOverlays(
        playlistUrl: String,
        extensionId: String,
    ): Int

    @Query(
        """
        DELETE FROM extension_channel_metadata_overlays
        WHERE extension_id = :extensionId
        """
    )
    suspend fun deleteMetadataOverlays(extensionId: String): Int

    @Query(
        """
        UPDATE streams
        SET title = COALESCE(
                (
                    SELECT overlay.title
                    FROM extension_channel_metadata_overlays AS overlay
                    WHERE overlay.playlist_url = :playlistUrl
                    AND overlay.channel_reference = :channelReference
                    AND overlay.title IS NOT NULL
                    ORDER BY overlay.extension_id ASC
                    LIMIT 1
                ),
                (
                    SELECT base.title
                    FROM channel_metadata_bases AS base
                    WHERE base.playlist_url = :playlistUrl
                    AND base.channel_reference = :channelReference
                ),
                title
            ),
            `group` = COALESCE(
                (
                    SELECT overlay.category
                    FROM extension_channel_metadata_overlays AS overlay
                    WHERE overlay.playlist_url = :playlistUrl
                    AND overlay.channel_reference = :channelReference
                    AND overlay.category IS NOT NULL
                    ORDER BY overlay.extension_id ASC
                    LIMIT 1
                ),
                (
                    SELECT base.category
                    FROM channel_metadata_bases AS base
                    WHERE base.playlist_url = :playlistUrl
                    AND base.channel_reference = :channelReference
                ),
                `group`
            )
        WHERE playlist_url = :playlistUrl
        AND relation_id = :channelReference
        """
    )
    suspend fun recomputeEffectiveMetadata(
        playlistUrl: String,
        channelReference: String,
    ): Int

    @Query(
        """
        SELECT DISTINCT channel_reference FROM extension_channel_metadata_overlays
        WHERE playlist_url = :playlistUrl
        """
    )
    suspend fun getOverlaidChannelReferences(playlistUrl: String): List<String>

    @Query(
        """
        DELETE FROM channel_metadata_bases AS base
        WHERE base.playlist_url = :playlistUrl
        AND base.channel_reference NOT IN (
            SELECT streams.relation_id
            FROM streams
            WHERE streams.playlist_url = :playlistUrl
            AND streams.relation_id IS NOT NULL
        )
        """
    )
    suspend fun deleteOrphanedMetadata(playlistUrl: String): Int

    @Transaction
    suspend fun synchronizeMetadataBases(channels: List<Channel>) {
        val bases = channels
            .asSequence()
            .mapNotNull { channel ->
                val reference = channel.relationId?.takeIf(String::isNotBlank)
                    ?: return@mapNotNull null
                ChannelMetadataBase(
                    playlistUrl = channel.playlistUrl,
                    channelReference = reference,
                    title = channel.title,
                    category = channel.category,
                )
            }
            .associateBy { base -> base.playlistUrl to base.channelReference }
            .values
            .toTypedArray()
        if (bases.isEmpty()) return
        upsertMetadataBases(*bases)
        // A channel just written already has its own title and category, so only the ones an
        // extension changes need this. Each call reads the whole playlist: doing it for every
        // channel made large playlists take minutes.
        bases.groupBy(ChannelMetadataBase::playlistUrl).forEach { (playlistUrl, playlistBases) ->
            val overlaid = getOverlaidChannelReferences(playlistUrl).toHashSet()
            playlistBases
                .filter { base -> base.channelReference in overlaid }
                .forEach { base -> recomputeEffectiveMetadata(playlistUrl, base.channelReference) }
        }
    }

    /** In the order the playlist has them. */
    suspend fun getCategoriesByPlaylistUrl(playlistUrl: String, query: String): List<String> =
        if (query.isEmpty()) getAllCategoriesByPlaylistUrl(playlistUrl)
        else getMatchingCategoriesByPlaylistUrl(playlistUrl, query)

    /** In the order the playlist has them. */
    fun observeCategoriesByPlaylistUrl(playlistUrl: String, query: String): Flow<List<String>> =
        if (query.isEmpty()) observeAllCategoriesByPlaylistUrl(playlistUrl)
        else observeMatchingCategoriesByPlaylistUrl(playlistUrl, query)

    @Query(
        """
            SELECT `group`
            FROM streams
            WHERE playlist_url = :playlistUrl
            GROUP BY `group`
            ORDER BY MIN(id)
        """
    )
    suspend fun getAllCategoriesByPlaylistUrl(playlistUrl: String): List<String>

    @Query(
        """
            SELECT `group`
            FROM streams
            WHERE playlist_url = :playlistUrl
            GROUP BY `group`
            ORDER BY MIN(id)
        """
    )
    fun observeAllCategoriesByPlaylistUrl(playlistUrl: String): Flow<List<String>>

    // The plus keeps SQLite from walking the index by group, which jumps all over the table for the titles.
    @Query(
        """
            SELECT `group`
            FROM streams
            WHERE playlist_url = :playlistUrl
            AND title LIKE '%'||:query||'%'
            GROUP BY +`group`
            ORDER BY MIN(id)
        """
    )
    suspend fun getMatchingCategoriesByPlaylistUrl(
        playlistUrl: String,
        query: String
    ): List<String>

    @Query(
        """
            SELECT `group`
            FROM streams
            WHERE playlist_url = :playlistUrl
            AND title LIKE '%'||:query||'%'
            GROUP BY +`group`
            ORDER BY MIN(id)
        """
    )
    fun observeMatchingCategoriesByPlaylistUrl(
        playlistUrl: String,
        query: String
    ): Flow<List<String>>

    @Query("SELECT playlist_url, `group` FROM streams GROUP BY playlist_url, `group`")
    fun observeCategoriesOfAll(): Flow<List<PlaylistCategory>>

    @Delete
    suspend fun delete(channel: Channel)

    @Query("DELETE FROM streams WHERE url = :url")
    suspend fun deleteByUrl(url: String)

    @Query("DELETE FROM streams WHERE playlist_url = :playlistUrl")
    suspend fun deleteByPlaylistUrl(playlistUrl: String)

    @Query("DELETE FROM streams WHERE playlist_url = :playlistUrl AND (favourite = 0 AND hidden = 0)")
    suspend fun deleteByPlaylistUrlIgnoreFavOrHidden(playlistUrl: String)

    @Query("SELECT id, url FROM streams WHERE playlist_url = :playlistUrl")
    suspend fun getChannelUrls(playlistUrl: String): List<ChannelUrl>

    @Query("SELECT url, `group` FROM streams WHERE playlist_url = :playlistUrl")
    suspend fun getSavedCategories(playlistUrl: String): List<ChannelCategory>

    @Query("DELETE FROM streams WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Int>)

    @Query("SELECT url, seen FROM streams WHERE playlist_url = :playlistUrl AND seen > 0")
    suspend fun getSeen(playlistUrl: String): List<ChannelSeen>

    @Query("SELECT id, url FROM streams WHERE playlist_url = :playlistUrl AND url IN (:urls)")
    suspend fun getChannelUrls(playlistUrl: String, urls: List<String>): List<ChannelUrl>

    @Query("SELECT COUNT(*) FROM streams WHERE playlist_url = :playlistUrl")
    suspend fun countByPlaylistUrl(playlistUrl: String): Int

    @Query("DELETE FROM streams WHERE playlist_url = :playlistUrl AND url IN (:urls) AND (favourite = 0 AND hidden = 0)")
    suspend fun deleteByPlaylistUrlAndUrls(playlistUrl: String, urls: List<String>)

    @Query(
        """
        UPDATE streams
        SET `group` = :category, title = :title, cover = :cover, relation_id = :relationId
        WHERE id = :id
        """
    )
    suspend fun updateMetadataById(
        id: Int,
        category: String,
        title: String,
        cover: String?,
        relationId: String?,
    ): Int

    @Query("UPDATE streams SET relation_id = :relationId WHERE id = :id")
    suspend fun updateRelationId(id: Int, relationId: String?)

    @Query("SELECT relation_id FROM streams WHERE relation_id IS NOT NULL AND playlist_url IN (:playlistUrls) AND (favourite = 1 OR hidden = 1)")
    suspend fun getFavOrHiddenRelationIdsByPlaylistUrl(vararg playlistUrls: String): List<String>

    @Query("SELECT url, relation_id AS relationId, title FROM streams WHERE playlist_url IN (:playlistUrls) AND (favourite = 1 OR hidden = 1)")
    suspend fun getKept(vararg playlistUrls: String): List<KeptChannel>

    @Query("SELECT url FROM streams WHERE playlist_url = :playlistUrl AND (favourite = 1 OR hidden = 1)")
    suspend fun getFavOrHiddenUrlsByPlaylistUrl(playlistUrl: String): List<String>

    @Query(
        """
        SELECT s.* FROM streams s
        INNER JOIN playlists p ON s.playlist_url = p.url
        WHERE s.seen > 0 AND s.hidden = 0
        AND (
            p.source != 'xtream'
            OR p.url LIKE '%type=vod%'
            OR p.url LIKE '%type=series%'
        )
        ORDER BY s.seen DESC
        LIMIT 60
        """
    )
    fun observeContinueWatchingVodAndSeries(): Flow<List<Channel>>

    @Query("SELECT * FROM streams WHERE seen > 0 AND hidden = 0 ORDER BY seen DESC LIMIT :limit")
    fun observeRecentlyPlayed(limit: Int): Flow<List<Channel>>

    /** The first ones, in the order the playlist has them. */
    @Query(
        """
        SELECT * FROM streams
        WHERE playlist_url = :playlistUrl
        AND `group` = :category
        AND hidden = 0
        ORDER BY id
        LIMIT :limit
        """
    )
    suspend fun getVisibleByCategory(playlistUrl: String, category: String, limit: Int): List<Channel>

    @Query(
        """
        SELECT * FROM streams
        WHERE playlist_url = :playlistUrl
        AND relation_id IN (:relationIds)
        AND hidden = 0
        ORDER BY id
        """
    )
    suspend fun getVisibleByRelationIds(playlistUrl: String, relationIds: List<String>): List<Channel>

    @Query("SELECT * FROM streams WHERE id = :id")
    suspend fun get(id: Int): Channel?

    @Query(
        """
        SELECT * FROM streams
        WHERE hidden = 0
        AND playlist_url NOT IN (:seriesPlaylistUrls)
        ORDER BY RANDOM()
        LIMIT 1
    """
    )
    suspend fun randomIgnoreSeriesAndHidden(vararg seriesPlaylistUrls: String): Channel?

    @Query(
        """
        SELECT * FROM streams
        WHERE favourite = 1
        AND playlist_url NOT IN (:seriesPlaylistUrls)
        ORDER BY RANDOM()
        LIMIT 1
    """
    )
    suspend fun randomIgnoreSeriesInFavorite(vararg seriesPlaylistUrls: String): Channel?

    @Query("SELECT * FROM streams WHERE url = :url AND playlist_url = :playlistUrl")
    suspend fun getByPlaylistUrlAndUrl(playlistUrl: String, url: String): Channel?

    @Query("SELECT * FROM streams WHERE title = :title AND playlist_url = :playlistUrl")
    suspend fun getByPlaylistUrlAndTitle(playlistUrl: String, title: String): Channel?

    @Query("SELECT * FROM streams WHERE playlist_url = :playlistUrl")
    suspend fun getByPlaylistUrl(playlistUrl: String): List<Channel>

    @Query(
        """
        SELECT stream.url AS url,
            COALESCE(base.category, stream.`group`) AS `group`,
            COALESCE(base.title, stream.title) AS title,
            stream.cover AS cover,
            stream.playlist_url AS playlist_url,
            stream.license_type AS license_type,
            stream.license_key AS license_key,
            stream.id AS id,
            stream.favourite AS favourite,
            stream.hidden AS hidden,
            stream.seen AS seen,
            stream.relation_id AS relation_id
        FROM streams AS stream
        LEFT JOIN channel_metadata_bases AS base
            ON base.playlist_url = stream.playlist_url
            AND base.channel_reference = stream.relation_id
        """
    )
    suspend fun getAllWithSourceMetadata(): List<Channel>

    @Query("SELECT * FROM streams WHERE playlist_url = :playlistUrl AND relation_id = :relationId")
    suspend fun getByPlaylistUrlAndRelationId(playlistUrl: String, relationId: String): Channel?

    @Query("SELECT * FROM streams WHERE relation_id IN (:relationIds) AND hidden = 0")
    suspend fun getByRelationIds(relationIds: List<String>): List<Channel>

    @Query("SELECT * FROM streams WHERE id = :id")
    fun observeById(id: Int): Flow<Channel?>

    @Query("SELECT * FROM streams WHERE playlist_url = :playlistUrl ORDER BY id LIMIT 1500")
    fun observeAllByPlaylistUrl(playlistUrl: String): Flow<List<Channel>>

    @Query("SELECT DISTINCT relation_id FROM streams WHERE playlist_url = :playlistUrl AND relation_id IS NOT NULL")
    fun observeRelationIdsByPlaylistUrl(playlistUrl: String): Flow<List<String>>

    @Query("SELECT * FROM streams WHERE hidden = 0 AND id > :id ORDER BY id LIMIT :limit")
    suspend fun getVisibleAfter(id: Int, limit: Int): List<Channel>

    @Query("SELECT * FROM streams WHERE hidden = 0 LIMIT 1500")
    fun observeAllUnhidden(): Flow<List<Channel>>

    @Query("SELECT * FROM streams WHERE favourite = 1")
    fun observeAllFavorite(): Flow<List<Channel>>

    @Query("SELECT * FROM streams WHERE hidden = 1")
    fun observeAllHidden(): Flow<List<Channel>>

    @Query(
        """
            SELECT * FROM streams 
            WHERE playlist_url = :url
            AND title LIKE '%'||:query||'%'
            AND `group` = :category
            AND hidden = 0
            ORDER BY id
        """
    )
    fun pagingAllByPlaylistUrl(
        url: String,
        category: String,
        query: String
    ): PagingSource<Int, Channel>

    @Query(
        """
            SELECT * FROM streams 
            WHERE playlist_url = :url
            AND title LIKE '%'||:query||'%'
            AND `group` = :category
            AND hidden = 0
            ORDER BY title ASC
        """
    )
    fun pagingAllByPlaylistUrlAsc(
        url: String,
        category: String,
        query: String
    ): PagingSource<Int, Channel>

    @Query(
        """
            SELECT * FROM streams 
            WHERE playlist_url = :url
            AND title LIKE '%'||:query||'%'
            AND `group` = :category
            AND hidden = 0
            ORDER BY title DESC
        """
    )
    fun pagingAllByPlaylistUrlDesc(
        url: String,
        category: String,
        query: String
    ): PagingSource<Int, Channel>

    @Query(
        """
            SELECT * FROM streams 
            WHERE playlist_url = :url
            AND title LIKE '%'||:query||'%'
            AND `group` = :category
            AND hidden = 0
            ORDER BY seen DESC, id
        """
    )
    fun pagingAllByPlaylistUrlRecently(
        url: String,
        category: String,
        query: String
    ): PagingSource<Int, Channel>

    @Query(
        """
            SELECT * FROM streams 
            WHERE playlist_url = :url
            AND title LIKE '%'||:query||'%'
            AND hidden = 0
            AND instr(:leftOut, char(10) || playlist_url || char(9) || `group` || char(10)) = 0
            ORDER BY id
        """
    )
    fun pagingAllByPlaylistUrlMixed(
        url: String,
        query: String,
        leftOut: String
    ): PagingSource<Int, Channel>

    @Query("SELECT COUNT(playlist_url) FROM streams WHERE playlist_url = :playlistUrl")
    fun observeCountByPlaylistUrl(playlistUrl: String): Flow<Int>

    @Query("SELECT COUNT(playlist_url) FROM streams WHERE playlist_url = :playlistUrl")
    suspend fun getCountByPlaylistUrl(playlistUrl: String): Int

    @Query("SELECT * FROM streams WHERE favourite = 1 AND seen + :limit < :current ORDER BY seen, id")
    fun observeAllUnseenFavorites(
        limit: Long,
        current: Long
    ): Flow<List<Channel>>

    @Query("UPDATE streams SET favourite = :target WHERE id = :id")
    suspend fun favouriteOrUnfavourite(id: Int, target: Boolean)

    @Query("UPDATE streams SET hidden = :target WHERE id = :id")
    suspend fun hide(id: Int, target: Boolean)

    @Query("UPDATE streams SET seen = :target WHERE id = :id")
    suspend fun updateSeen(id: Int, target: Long)

    // An update of the playlist replaces its rows in one transaction. These find the row that is there now and
    // change it in another one, so they never wait for a download.
    @Transaction
    suspend fun switchFavourite(selected: Channel) {
        val current = getCurrentVersion(selected) ?: return
        favouriteOrUnfavourite(current.id, !current.favourite)
    }

    /** What the person marked stays as it is. */
    @Transaction
    suspend fun renameUnmarked(id: Int, title: String) {
        val current = get(id)?.takeUnless { it.favourite || it.hidden } ?: return
        insertOrReplace(current.copy(title = title))
    }

    @Transaction
    suspend fun hideCurrent(selected: Channel, target: Boolean) {
        val current = getCurrentVersion(selected) ?: return
        hide(current.id, target)
    }

    @Transaction
    suspend fun updateSeenOfCurrent(selected: Channel, target: Long) {
        val current = getCurrentVersion(selected) ?: return
        updateSeen(current.id, target)
    }

    /** The row that [selected] is now: an update of its playlist may have given it another one. */
    suspend fun getCurrentVersion(selected: Channel): Channel? {
        val relationId = selected.relationId?.takeIf(String::isNotBlank)
        val sameId = get(selected.id)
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
        val sameUrl = getByPlaylistUrlAndUrl(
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
            getByPlaylistUrlAndRelationId(
                playlistUrl = selected.playlistUrl,
                relationId = stableId,
            )
        }
    }

    /** In the order of the list on the screen: next is the one below. */
    @Query(
        """
            SELECT
                (SELECT MIN(id) FROM streams
                 WHERE playlist_url = :playlistUrl
                   AND `group` = :category
                   AND id > :channelId) AS next_id,
                (SELECT MAX(id) FROM streams
                 WHERE playlist_url = :playlistUrl
                   AND `group` = :category
                   AND id < :channelId) AS prev_id
        """
    )
    fun observeAdjacentChannels(
        channelId: Int,
        playlistUrl: String,
        category: String,
    ): Flow<AdjacentChannels>


    @Query(
        """
            SELECT * FROM streams WHERE 1
            AND title LIKE '%'||:query||'%'
            AND hidden = 0
            AND instr(:leftOut, char(10) || playlist_url || char(9) || `group` || char(10)) = 0
        """
    )
    fun query(
        query: String,
        leftOut: String
    ): PagingSource<Int, Channel>

    @Query(
        """
            SELECT * FROM streams
            WHERE playlist_url = :playlistUrl
            AND title LIKE '%'||:query||'%'
            AND hidden = 0
            AND instr(:leftOut, char(10) || playlist_url || char(9) || `group` || char(10)) = 0
            ORDER BY id
        """
    )
    fun queryInPlaylist(
        playlistUrl: String,
        query: String,
        leftOut: String
    ): PagingSource<Int, Channel>

    @Query(
        """
            SELECT * FROM streams WHERE 1
            AND favourite = 1
            AND instr(:leftOut, char(10) || playlist_url || char(9) || `group` || char(10)) = 0
        """
    )
    fun pagingAllFavorite(leftOut: String): PagingSource<Int, Channel>
    @Query(
        """
            SELECT * FROM streams WHERE 1
            AND favourite = 1
            AND instr(:leftOut, char(10) || playlist_url || char(9) || `group` || char(10)) = 0
            ORDER BY title ASC
            
        """
    )
    fun pagingAllFavoriteAsc(leftOut: String): PagingSource<Int, Channel>
    @Query(
        """
            SELECT * FROM streams WHERE 1
            AND favourite = 1
            AND instr(:leftOut, char(10) || playlist_url || char(9) || `group` || char(10)) = 0
            ORDER BY title DESC
        """
    )
    fun pagingAllFavoriteDesc(leftOut: String): PagingSource<Int, Channel>
    @Query(
        """
            SELECT * FROM streams WHERE 1
            AND favourite = 1
            AND instr(:leftOut, char(10) || playlist_url || char(9) || `group` || char(10)) = 0
            ORDER BY seen DESC, id
        """
    )
    fun pagingAllFavoriteRecently(leftOut: String): PagingSource<Int, Channel>
    @Query(
        """
            SELECT * FROM streams WHERE 1
            AND title LIKE '%'||:query||'%'
        """
    )
    fun pagingAll(query: String): PagingSource<Int, Channel>
}

data class PlaylistCategory(
    @ColumnInfo(name = "playlist_url")
    val playlistUrl: String,
    @ColumnInfo(name = "group")
    val category: String,
)

data class ChannelSeen(
    val url: String,
    val seen: Long,
)

data class ChannelCategory(
    val url: String,
    @ColumnInfo(name = "group")
    val category: String,
)

/** A channel the person marked, which an update leaves as it is. */
data class KeptChannel(
    val url: String,
    val relationId: String?,
    val title: String,
)

data class ChannelUrl(
    val id: Int,
    val url: String,
)
