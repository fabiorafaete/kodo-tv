@file:Suppress("unused")
package com.m3u.data.parser.xtream

import androidx.compose.runtime.Immutable

typealias XtreamChannelInfo = dev.oxyroid.parser.xtream.XtreamChannelInfo

@Immutable
data class XtreamEpisodeInfo(
    val containerExtension: String?,
    val episodeNum: String?,
    val id: String?,
    val title: String?,
    /** As the server groups them: the titles are not reliable. Null when it is not a number. */
    val season: Int? = null,
)

/** The seasons to choose from; empty when there is one, or when not every episode is known to be in one. */
fun List<XtreamEpisodeInfo>.seasons(): List<Int> {
    val seasons = map { it.season ?: return emptyList() }.distinct()
    return if (seasons.size > 1) seasons else emptyList()
}

/** The first one, leaving aside the extras that servers put in season zero. */
fun List<Int>.firstSeason(): Int? = firstOrNull { it > 0 } ?: firstOrNull()

internal fun dev.oxyroid.parser.xtream.XtreamChannelInfo.Episode.toXtreamEpisodeInfo(
    season: String,
): XtreamEpisodeInfo =
    XtreamEpisodeInfo(
        containerExtension = containerExtension,
        episodeNum = episodeNum,
        id = id,
        title = title,
        season = season.trim().toIntOrNull(),
    )
