package com.m3u.data.repository.programme

import androidx.compose.runtime.Immutable
import androidx.paging.PagingData
import androidx.paging.map
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Programme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/** A channel and what is on it now, if its guide says so. */
@Immutable
data class ChannelWithProgramme(
    val channel: Channel,
    val programme: Programme?,
)

/**
 * The same list keeps its place while the programmes change, so whoever is browsing it, by touch or
 * with a screen reader, stays where they are.
 *
 * The receiver must be cached: its pages are presented again each time a programme changes.
 */
fun Flow<PagingData<Channel>>.withProgrammes(
    programmes: Flow<Map<String, Programme>>,
): Flow<PagingData<ChannelWithProgramme>> = combine(programmes) { channels, current ->
    channels.map { channel ->
        ChannelWithProgramme(
            channel = channel,
            programme = channel.relationId?.let(current::get),
        )
    }
}
