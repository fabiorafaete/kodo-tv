package com.m3u.business.foryou

import androidx.compose.runtime.Immutable
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Playlist
import com.m3u.data.database.model.Programme

/** What the first screen shows between its title and the playlists. */
@Immutable
data class Home(
    val topics: List<Topic> = emptyList(),
    val rows: List<HomeRow> = emptyList(),
    /** Nobody added a playlist yet. */
    val isEmpty: Boolean = false,
)

@Immutable
sealed interface Topic {
    /** Opens a playlist. */
    @Immutable
    data class Section(val kind: HomeRow.Kind, val playlist: Playlist) : Topic

    /** Opens the categories about a subject, from every playlist of the server. */
    @Immutable
    data class About(val subject: Subject) : Topic
}

enum class Subject { SPORTS, KIDS, SOAP_OPERAS }

@Immutable
data class HomeRow(
    val kind: Kind,
    val playlist: Playlist,
    /** Where all of [channels] come from, or null when they come from several. */
    val category: String?,
    val channels: List<Channel>,
    /** They were chosen by when they came out, not by their category. */
    val isLatest: Boolean = false,
    /** What they are about, or null when they are any of their kind. */
    val subject: Subject? = null,
) {
    val isReleases: Boolean
        get() = isLatest || (category != null && CategoryNames.isReleases(category))

    enum class Kind {
        LIVE, MOVIES, SERIES,

        /** A playlist that does not say what it holds, such as an M3U one. */
        MIXED,
    }
}

internal const val ROW_SIZE = 8

/** Favourites and channels played lately leave room for what is on. */
private const val MAX_FAMILIAR = 4

private val VERSUS = Regex("""\p{L}[^:]*\s(?:x|vs\.?)\s+\p{L}""", RegexOption.IGNORE_CASE)
private val LIVE = Regex("""\bao vivo\b""", RegexOption.IGNORE_CASE)
private val REPEATED = Regex(
    """\b(?:reprise|reapresenta\p{L}*|compacto|melhores momentos|vt)\b""",
    RegexOption.IGNORE_CASE,
)

/** The first of each, then the second of each, and so on. */
internal fun <T> List<List<T>>.alternated(): List<T> =
    (0 until (maxOfOrNull { it.size } ?: 0)).flatMap { place -> mapNotNull { it.getOrNull(place) } }

/** A match or a live broadcast, as far as the guide says. */
internal fun Programme.isEvent(): Boolean =
    (VERSUS.containsMatchIn(title) || LIVE.containsMatchIn(title)) && !isRepeated()

internal fun Programme.isLive(): Boolean = LIVE.containsMatchIn(title)

internal fun Programme.isRepeated(): Boolean = REPEATED.containsMatchIn(title)

internal fun List<Channel>.distinctVersions(): List<Channel> =
    distinctBy { channel -> channel.title.withoutVersion() }

/**
 * The channels of the first screen: those the person knows, then the events on now, then the first
 * of the playlist. Channels with the same programme count once while there are others to show, and
 * those without one, which servers also use as notices, come last.
 */
internal fun pickLiveChannels(
    familiar: List<Channel>,
    events: List<Channel>,
    first: List<Channel>,
    programmes: Map<String, Programme>,
    limit: Int = ROW_SIZE,
): List<Channel> {
    fun Channel.programmeTitle(): String? = programmes[relationId]?.title?.simplified()

    val known = familiar.distinctVersions().take(MAX_FAMILIAR)
    val shown = known.mapNotNullTo(mutableSetOf()) { channel -> channel.programmeTitle() }
    val (tells, silent) = first.partition { channel -> channel.programmeTitle() != null }
    val (different, repeated) = (known + events + tells + silent)
        .distinctVersions()
        .drop(known.size)
        .partition { channel -> channel.programmeTitle()?.let(shown::add) ?: true }
    return (known + different + repeated).take(limit)
}
