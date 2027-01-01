package com.m3u.business.foryou

import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.DataSource
import com.m3u.data.database.model.Playlist
import com.m3u.data.database.model.type
import com.m3u.data.repository.channel.ChannelRepository
import com.m3u.data.repository.playlist.PlaylistRepository
import com.m3u.data.repository.programme.ProgrammeRepository
import javax.inject.Inject

/** Chooses what the first screen and the subject screens show. */
internal class HomeReader @Inject constructor(
    private val playlistRepository: PlaylistRepository,
    private val channelRepository: ChannelRepository,
    private val programmeRepository: ProgrammeRepository,
) {
    suspend fun readHome(
        /** Those of one server. */
        playlists: List<Playlist>,
        favourites: List<Channel>,
        /** Latest first. */
        played: List<Channel>,
        /** Already offered above the rows. */
        continuing: Set<Int>,
        /** The latest series of each playlist, when its server tells. */
        releases: Map<String, List<String>> = emptyMap(),
    ): Home {
        val byKind = playlists.groupBy { it.kind }
        val sections = SECTIONS.mapNotNull { kind ->
            byKind[kind]?.let { candidates -> kind to candidates.first() }
        }
        val rows = sections.mapNotNull { (kind, playlist) ->
            if (kind == HomeRow.Kind.LIVE) readLive(playlist, favourites, played)
            else readTitles(kind, playlist, continuing, releases[playlist.url].orEmpty())
        }
        val soapOperas = readSoapOperas(playlists, continuing, shown = rows)
        val subjects = Subject.entries.filter { subject ->
            playlists.any { playlist -> subject.categoriesOf(playlist).isNotEmpty() }
        }
        return Home(
            topics = sections.map { (kind, playlist) -> Topic.Section(kind, playlist) } +
                subjects.map { subject -> Topic.About(subject) },
            rows = rows + listOfNotNull(soapOperas),
            isEmpty = playlists.isEmpty(),
        )
    }

    /** One row for each category about [subject]. */
    suspend fun readSubject(subject: Subject, playlists: List<Playlist>): List<HomeRow> = playlists
        .sortedBy { playlist -> playlist.kind }
        // A soap opera is followed by its episodes; channels are the second choice.
        .sortedBy { playlist -> subject == Subject.SOAP_OPERAS && playlist.kind == HomeRow.Kind.LIVE }
        .flatMap { playlist ->
            subject.categoriesOf(playlist).mapNotNull { category ->
                val channels = channelsOf(playlist, category)
                if (channels.isEmpty()) null
                else HomeRow(playlist.kind, playlist, category, channels)
            }
        }

    /** The categories where matches are looked for, by the address of each playlist that has them. */
    suspend fun matchCategories(playlists: List<Playlist>): Map<String, MatchCategories> = playlists
        .filterNot { playlist -> playlist.kind in TITLES }
        .associate { playlist ->
            val categories = visibleCategories(playlist)
            playlist.url to MatchCategories(
                named = categories.filter(CategoryNames::isMatches),
                guided = categories.filter { CategoryNames.isSports(it) || CategoryNames.isMatches(it) },
            )
        }
        .filterValues { it.guided.isNotEmpty() }

    private suspend fun readLive(
        playlist: Playlist,
        favourites: List<Channel>,
        played: List<Channel>,
    ): HomeRow? {
        val categories = visibleCategories(playlist)
        val allowed = categories.toSet()
        fun List<Channel>.here() = filter { channel ->
            channel.playlistUrl == playlist.url && !channel.hidden && channel.category in allowed
        }

        val programmes = programmeRepository.getProgrammesCurrently(playlist.url)
        val events = programmes.values
            .filter { programme -> programme.isEvent() }
            .take(MAX_EVENTS)
            .map { programme -> programme.channelId }
        val channels = pickLiveChannels(
            familiar = (favourites.here() + played.here()).distinctBy(Channel::id),
            events = channelRepository.getVisibleByRelationIds(playlist.url, events).here(),
            first = firstOf(playlist, categories, enough = CANDIDATES),
            programmes = programmes,
        )
        return if (channels.isEmpty()) null
        else HomeRow(HomeRow.Kind.LIVE, playlist, category = null, channels = channels)
    }

    /**
     * The category the person pinned, or what came out last, or the releases of the server, or a
     * little of each category. Dubbed titles go first in any of them.
     */
    private suspend fun readTitles(
        kind: HomeRow.Kind,
        playlist: Playlist,
        continuing: Set<Int>,
        releases: List<String>,
    ): HomeRow? {
        val categories = visibleCategories(playlist)
        suspend fun firstWithTitles(chosen: List<String>): HomeRow? {
            for (category in chosen) {
                val channels = titlesOf(playlist, category, continuing)
                if (channels.isNotEmpty()) return HomeRow(kind, playlist, category, channels)
            }
            return null
        }
        firstWithTitles(categories.filter { it in playlist.pinnedCategories })?.let { return it }
        val latest = latestOf(playlist, categories.toSet(), releases, continuing)
        if (latest.isNotEmpty()) {
            return HomeRow(kind, playlist, category = null, channels = latest, isLatest = true)
        }
        val dubbedFirst = categories.sortedBy(::audioOfCategory)
        firstWithTitles(dubbedFirst.filter(CategoryNames::isReleases))?.let { return it }
        val channels = mixOf(playlist, dubbedFirst, continuing)
        return if (channels.isEmpty()) null
        else HomeRow(kind, playlist, category = null, channels = channels)
    }

    private suspend fun latestOf(
        playlist: Playlist,
        categories: Set<String>,
        releases: List<String>,
        except: Set<Int>,
    ): List<Channel> {
        val places = releases.withIndex().associate { (place, id) -> id to place }
        val latest = channelRepository.getVisibleByRelationIds(playlist.url, releases)
            .filter { channel -> channel.category in categories && channel.id !in except }
            .sortedBy { channel -> places[channel.relationId] ?: Int.MAX_VALUE }
            .dubbedFirst()
            .distinctVersions()
            .take(ROW_SIZE)
        // Two or three would look like all there is.
        return if (latest.size < ROW_SIZE) emptyList() else latest
    }

    private suspend fun readSoapOperas(
        playlists: List<Playlist>,
        continuing: Set<Int>,
        shown: List<HomeRow>,
    ): HomeRow? {
        val except = continuing + shown.flatMap { row -> row.channels.map(Channel::id) }
        return playlists
            .filter { playlist -> playlist.kind in TITLES }
            // A soap opera is followed by its episodes.
            .sortedByDescending { playlist -> playlist.kind }
            .firstNotNullOfOrNull { playlist ->
                val categories = Subject.SOAP_OPERAS.categoriesOf(playlist)
                val channels = mixOf(playlist, categories, except)
                if (channels.isEmpty()) null
                else HomeRow(
                    kind = playlist.kind,
                    playlist = playlist,
                    category = null,
                    channels = channels,
                    subject = Subject.SOAP_OPERAS,
                )
            }
    }

    /** One of each category in turn, so the first one does not take the whole row. */
    private suspend fun mixOf(
        playlist: Playlist,
        categories: List<String>,
        except: Set<Int>,
    ): List<Channel> {
        val some = mutableListOf<List<Channel>>()
        for (category in categories) {
            if (some.size == ROW_SIZE) break
            titlesOf(playlist, category, except).takeIf { it.isNotEmpty() }?.let(some::add)
        }
        return some.alternated().distinctVersions().take(ROW_SIZE)
    }

    private suspend fun firstOf(
        playlist: Playlist,
        categories: List<String>,
        enough: Int,
    ): List<Channel> {
        val channels = mutableListOf<Channel>()
        for (category in categories) {
            if (channels.size >= enough) break
            channels += channelsOf(playlist, category)
        }
        return channels.distinctVersions()
    }

    private suspend fun channelsOf(playlist: Playlist, category: String): List<Channel> = channelRepository
        // More than shown, because the versions of a title count once.
        .getVisibleByCategory(playlist.url, category, limit = CANDIDATES)
        .distinctVersions()
        .take(ROW_SIZE)

    /** Films and series, of which the dubbed version is kept. */
    private suspend fun titlesOf(
        playlist: Playlist,
        category: String,
        except: Set<Int>,
    ): List<Channel> = channelRepository
        .getVisibleByCategory(playlist.url, category, limit = TITLE_CANDIDATES)
        .filterNot { channel -> channel.id in except }
        .dubbedFirst()
        .distinctVersions()
        .take(ROW_SIZE)

    private suspend fun visibleCategories(playlist: Playlist): List<String> = playlistRepository
        .getCategoriesByPlaylistUrlIgnoreHidden(playlist.url, query = "")
        .filterNot(CategoryNames::isAdult)

    private suspend fun Subject.categoriesOf(playlist: Playlist): List<String> = when {
        // Films and series about sports are not what someone after a match looks for.
        this == Subject.SPORTS && playlist.kind in TITLES -> emptyList()
        this == Subject.SPORTS -> visibleCategories(playlist).filter(CategoryNames::isSports)
        this == Subject.SOAP_OPERAS -> CategoryNames.soapOperas(visibleCategories(playlist))
        else -> visibleCategories(playlist).filter(CategoryNames::isKids)
    }

    private companion object {
        const val MAX_EVENTS = 30
        const val CANDIDATES = 40

        /** Enough to find dubbed ones after many subtitled ones. */
        const val TITLE_CANDIDATES = 200
        val SECTIONS = listOf(
            HomeRow.Kind.LIVE,
            HomeRow.Kind.MOVIES,
            HomeRow.Kind.SERIES,
            HomeRow.Kind.MIXED,
        )
        val TITLES = setOf(HomeRow.Kind.MOVIES, HomeRow.Kind.SERIES)
    }
}

internal data class MatchCategories(
    /** Their channels have the name of a match. */
    val named: List<String>,
    /** Their guide may have matches. */
    val guided: List<String>,
)

internal val Playlist.kind: HomeRow.Kind
    get() = when (type) {
        DataSource.Xtream.TYPE_LIVE -> HomeRow.Kind.LIVE
        DataSource.Xtream.TYPE_VOD -> HomeRow.Kind.MOVIES
        DataSource.Xtream.TYPE_SERIES -> HomeRow.Kind.SERIES
        else -> HomeRow.Kind.MIXED
    }
