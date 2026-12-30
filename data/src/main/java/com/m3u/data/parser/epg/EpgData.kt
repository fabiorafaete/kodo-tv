package com.m3u.data.parser.epg

import com.m3u.data.database.model.Programme
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneOffset

data class EpgProgramme(
    val channel: String,
    // use [readEpochMilliseconds]
    val start: String? = null,
    // use [readEpochMilliseconds]
    val stop: String? = null,
    val title: String? = null,
    val desc: String? = null,
    val icon: String? = null,
    val categories: List<String>
) {
    companion object {
        /**
         * Reads `20261229010000 -0300` and the ways providers vary it: without seconds, without the
         * space, with a colon in the offset, or without an offset, which XMLTV takes as UTC.
         */
        fun readEpochMilliseconds(time: String): Long? {
            val (digits, offset) = EPG_DATE_TIME.matchEntire(time.trim())?.destructured ?: return null
            fun part(from: Int, to: Int) = digits.substring(from, to).toInt()
            return try {
                LocalDateTime.of(
                    part(0, 4),
                    part(4, 6),
                    part(6, 8),
                    part(8, 10),
                    part(10, 12),
                    if (digits.length == 14) part(12, 14) else 0,
                )
                    .toInstant(
                        if (offset.startsWith('+') || offset.startsWith('-')) ZoneOffset.of(offset)
                        else ZoneOffset.UTC
                    )
                    .toEpochMilli()
            } catch (_: DateTimeException) {
                null
            }
        }

        private val EPG_DATE_TIME =
            Regex("""(\d{14}|\d{12})\s*([+-]\d{2}:?\d{2}|Z|UTC|GMT|)""")
    }
}

/** Null when nobody can tell when it starts: one bad programme must not cost the whole guide. */
fun EpgProgramme.toProgrammeOrNull(
    epgUrl: String
): Programme? = Programme(
    epgUrl = epgUrl,
    start = start?.let {
        EpgProgramme.readEpochMilliseconds(it)
    } ?: return null,
    end = stop?.let {
        EpgProgramme.readEpochMilliseconds(it)
    } ?: 0L,
    title = title.orEmpty(),
    description = desc.orEmpty(),
    icon = icon,
    categories = categories,
    channelId = channel
)
