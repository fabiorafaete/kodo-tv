package com.m3u.data.reminder

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.minutes

/** Something the person asked to be told about before it starts. */
@Immutable
@Serializable
data class Reminder(
    val title: String,
    val start: Long,
    val end: Long,
    /** May be another channel after its playlist is refreshed: [channelTag] tells. */
    val channelId: Int,
    val channelTitle: String,
    /** A digest of the address, which is not kept because it has a password in it. */
    val channelTag: String,
    val playlistTag: String,
) {
    /** One for each thing that starts on a channel. */
    val key: String get() = "$channelTag@$start"

    /** With time to sit down and open the channel, or at the start when it is closer than that. */
    fun remindAt(now: Long): Long =
        (start - LEAD.inWholeMilliseconds).takeIf { it > now } ?: start.coerceAtLeast(now)

    companion object {
        val LEAD = 10.minutes
    }
}

/** The one for something that starts on a channel, if the person asked for it. */
fun List<Reminder>.find(channelUrl: String, start: Long): Reminder? {
    val candidates = filter { it.start == start }
    if (candidates.isEmpty()) return null
    val tag = channelTag(channelUrl)
    return candidates.find { it.channelTag == tag }
}
