package com.m3u.business.foryou

import androidx.compose.runtime.Immutable
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Programme
import com.m3u.data.repository.programme.ChannelWithProgramme
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.math.abs
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/** A match someone can watch now or be reminded of. */
@Immutable
data class Match(
    val title: String,
    val start: Long,
    val end: Long,
    val channel: Channel,
) {
    val key: String get() = "${channel.id}@$start"

    fun isOn(now: Long): Boolean = now in start until end
}

private val TEAMS = Regex("""^(.*?\p{L}.*?)\s(?:x|vs\.?)\s+(.*\p{L}.*)$""", RegexOption.IGNORE_CASE)
private val COMPETITION = Regex("""^.*(?::\s|\s[|–-]\s)""")
private val AFTER_TEAMS = Regex("""\s*(?:[(|,;]|\s[–-]\s|:\s).*$""")

/** The teams alone, the same whatever is written around them, or null when it is not a match. */
internal fun teamsOf(title: String): String? {
    val (home, away) = TEAMS.find(title.trim())?.destructured ?: return null
    val names = listOf(home.replace(COMPETITION, ""), away.replace(AFTER_TEAMS, ""))
        .map { it.withoutVersion() }
    return names.takeIf { all -> all.all(String::isNotEmpty) }?.joinToString(" x ")
}

private val HOUR = Regex(
    """(?<![\d/])([01]?\d|2[0-3])\s*(?:(?::|h)\s*([0-5]\d)(?!\d)|h(?:rs?|oras?)?\b)""",
    RegexOption.IGNORE_CASE,
)
private val DATE = Regex("""(?<!\d)([0-3]?\d)/([01]?\d)(?:/(?:20)?\d{2})?(?!\d)""")
private val LEFTOVERS = Regex("""^[\s|,;:•@(–-]+|[\s|,;:•@(–-]+$|\(\s*\)|\[\s*]""")
private val AT = Regex("""\s+(?:às|as|at)$""", RegexOption.IGNORE_CASE)

/** How long a match takes when nobody says. */
private val USUAL_LENGTH = 2.hours

/**
 * Reads a channel named after its match, such as "Palmeiras x Flamengo 21h30". Without a date it is
 * today, because these channels change every day.
 */
internal fun Channel.toMatchOrNull(now: Long, zone: TimeZone): Match? {
    if (teamsOf(title) == null) return null
    val today = Instant.fromEpochMilliseconds(now).toLocalDateTime(zone).date
    val dateFound = DATE.find(title)
    val date = dateFound?.let { found ->
        val (day, month) = found.destructured
        nearest(today, day.toInt(), month.toInt()) ?: return null
    } ?: today
    val withoutDate = dateFound?.let { title.replace(it.value, " ") } ?: title
    val hour = HOUR.findAll(withoutDate).lastOrNull() ?: return null
    val start = LocalDateTime(
        year = date.year,
        month = date.month.number,
        day = date.day,
        hour = hour.groupValues[1].toInt(),
        minute = hour.groupValues[2].toIntOrNull() ?: 0,
    ).toInstant(zone)
    val name = withoutDate.removeRange(hour.range)
        .replace(LEFTOVERS, " ").trim()
        .replace(AT, "")
        .replace(Regex("""\s+"""), " ")
        .replace(LEFTOVERS, "")
    return Match(
        title = name,
        start = start.toEpochMilliseconds(),
        end = (start + USUAL_LENGTH).toEpochMilliseconds(),
        channel = this,
    )
}

/** Late in December, 02/01 is of next year. */
private fun nearest(today: LocalDate, day: Int, month: Int): LocalDate? =
    listOf(today.year - 1, today.year, today.year + 1)
        .mapNotNull { year -> runCatching { LocalDate(year, month, day) }.getOrNull() }
        .minByOrNull { abs(it.toEpochDays() - today.toEpochDays()) }

/**
 * The matches of a guide, each one once. The guide does not say what is live, and channels repeat
 * matches for days, so only the first time counts, or the one announced as live.
 */
internal fun List<ChannelWithProgramme>.toMatches(): List<Match> = this
    .mapNotNull { (channel, programme) -> programme?.let { Triple(channel, it, teamsOf(it.title)) } }
    .filter { (_, programme, teams) -> teams != null && !programme.isRepeated() }
    .groupBy { (_, _, teams) -> teams }
    .map { (_, showings) ->
        val (channel, programme) = showings.minWith(
            compareBy({ (_, it) -> !it.isLive() }, { (_, it) -> it.start })
        )
        Match(programme.title.trim(), programme.start, programme.end, channel)
    }

/** What is on or still to come, soonest first. The [named] ones are of today, so they are trusted more. */
internal fun upcomingMatches(named: List<Match>, guided: List<Match>, now: Long): List<Match> {
    val limit = now + AHEAD.inWholeMilliseconds
    return (named + guided)
        .distinctBy { match -> teamsOf(match.title) }
        .filter { match -> match.end > now && match.start < limit }
        .sortedBy(Match::start)
}

private val AHEAD = 7.days
