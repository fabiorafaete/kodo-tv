package com.m3u.business.foryou

import com.m3u.data.database.model.Channel

/**
 * How a film or a series is heard, in the order they are offered. Servers have no field for it, only
 * marks in the name of the title or of its category, and many mark just one of the two or none: what
 * has no mark stays between the others, so a server without marks keeps its own order.
 */
internal enum class Audio { DUBBED, UNKNOWN, SUBTITLED }

private fun marks(words: String, inBrackets: String): Regex =
    Regex("""(?<![\p{L}\p{N}])(?:$words)(?![\p{L}\p{N}])|[\[(]\s*(?:$inBrackets)\s*[])]""")

// One letter, or a word that titles also have, only counts between brackets.
private val DUBBED = marks(
    words = """dub|dublad[oa]s?|dubbed|doblad[oa]s?|dual[ -]?audio|audio[ -]latino""",
    inBrackets = """d|dual|latino|d\s*[/|&+-]\s*l|l\s*[/|&+-]\s*d""",
)
private val SUBTITLED = marks(
    words = """leg|legendad[oa]s?|subtitulad[oa]s?|subtitled|subbed|vose|vostfr""",
    inBrackets = """l|sub|subs""",
)

/** What the title says comes before what its category says. */
internal val Channel.audio: Audio
    get() {
        val name = title.simplified()
        return when {
            // With both there is a dubbed version to choose.
            DUBBED in name -> Audio.DUBBED
            SUBTITLED in name -> Audio.SUBTITLED
            else -> audioOfCategory(category)
        }
    }

/** A category for both tells nothing about each of its titles. */
internal fun audioOfCategory(category: String): Audio {
    val name = category.simplified()
    val isDubbed = DUBBED in name
    return when {
        isDubbed == SUBTITLED in name -> Audio.UNKNOWN
        isDubbed -> Audio.DUBBED
        else -> Audio.SUBTITLED
    }
}

internal fun List<Channel>.dubbedFirst(): List<Channel> = sortedBy { channel -> channel.audio }
