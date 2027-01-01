package com.m3u.data.repository.parental

import com.m3u.data.database.dao.ChannelDao
import com.m3u.data.database.dao.PlaylistCategory
import com.m3u.data.database.dao.PlaylistDao
import com.m3u.data.database.model.Channel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import javax.inject.Inject
import javax.inject.Singleton

/** What can be shown now. */
data class ContentRule(
    val state: ParentalState,
    /** By the address of the playlist. */
    val hiddenCategories: Map<String, Set<String>> = emptyMap(),
) {
    /** Whether it can be opened. Without a PIN everything can. */
    fun allows(playlistUrl: String, category: String): Boolean = state != ParentalState.LOCKED ||
        !(isAdultCategory(category) || isHidden(playlistUrl, category))

    fun allows(channel: Channel): Boolean = allows(channel.playlistUrl, channel.category)

    /** For what anybody sees on opening the app, such as "continue watching": never adult. */
    fun allowsOnHome(channel: Channel): Boolean =
        !isAdultCategory(channel.category) && allows(channel)

    /**
     * For lists of everything, such as the search, where nobody went after a category. What is
     * hidden is never here, and what is adult only after the PIN.
     */
    fun allowsInSearch(playlistUrl: String, category: String): Boolean =
        !isHidden(playlistUrl, category) &&
            (state == ParentalState.UNLOCKED || !isAdultCategory(category))

    private fun isHidden(playlistUrl: String, category: String): Boolean =
        category in hiddenCategories[playlistUrl].orEmpty()
}

/**
 * The categories a query leaves out. One text instead of a list: a query takes a limited number of
 * values, and a person may hide more categories than that.
 */
@JvmInline
value class LeftOut internal constructor(internal val text: String)

internal fun leftOut(categories: List<PlaylistCategory>): LeftOut = LeftOut(
    if (categories.isEmpty()) ""
    else categories.joinToString("\n", prefix = "\n", postfix = "\n") { "${it.playlistUrl}\t${it.category}" }
)

@Singleton
internal class ContentFilter @Inject constructor(
    channelDao: ChannelDao,
    playlistDao: PlaylistDao,
    parentalControl: ParentalControl,
) {
    val rule: Flow<ContentRule> = combine(
        playlistDao.observeAll(),
        parentalControl.state,
    ) { playlists, state ->
        ContentRule(
            state = state,
            hiddenCategories = playlists
                .filter { it.hiddenCategories.isNotEmpty() }
                .associate { it.url to it.hiddenCategories.toSet() },
        )
    }.distinctUntilChanged()

    private val categories = channelDao.observeCategoriesOfAll().distinctUntilChanged()

    val leftOutOfSearch: Flow<LeftOut> = leftOutUnless(ContentRule::allowsInSearch)
    val leftOutOfFavourites: Flow<LeftOut> = leftOutUnless(ContentRule::allows)

    private fun leftOutUnless(
        isAllowed: ContentRule.(playlistUrl: String, category: String) -> Boolean,
    ): Flow<LeftOut> = combine(rule, categories) { rule, categories ->
        leftOut(categories.filterNot { rule.isAllowed(it.playlistUrl, it.category) })
    }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)
}
