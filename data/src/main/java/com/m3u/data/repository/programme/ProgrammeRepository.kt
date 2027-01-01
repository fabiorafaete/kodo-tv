package com.m3u.data.repository.programme

import androidx.paging.PagingData
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Programme
import com.m3u.data.database.model.ProgrammeRange
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface ProgrammeRepository {
    fun pagingProgrammes(
        playlistUrl: String,
        relationId: String
    ): Flow<PagingData<Programme>>

    fun observeProgrammeRange(
        playlistUrl: String,
        relationId: String
    ): Flow<ProgrammeRange>

    fun observeProgrammeRange(
        playlistUrl: String
    ): Flow<ProgrammeRange>

    val refreshingEpgUrls: StateFlow<List<String>>
    fun checkOrRefreshProgrammesOrThrow(
        vararg playlistUrls: String,
        ignoreCache: Boolean
    ): Flow<Int>

    suspend fun getById(id: Int): Programme?
    suspend fun getProgrammeCurrently(channelId: Int): Programme?
    suspend fun getProgrammesCurrently(playlistUrl: String): Map<String, Programme>

    /** What is on a channel now, following the clock. */
    fun observeProgrammeCurrently(channelId: Int): Flow<Programme?>

    /** What is on each channel of the playlist now, by relation id, following the clock. */
    fun observeProgrammesCurrently(playlistUrl: String): Flow<Map<String, Programme>>

    /**
     * What is on these few channels now, by channel id, following the clock. The saved guide answers
     * first, and then the server, when it can tell about one channel at a time.
     */
    fun observeProgrammesCurrently(channels: List<Channel>): Flow<Map<Int, Programme>>
}
