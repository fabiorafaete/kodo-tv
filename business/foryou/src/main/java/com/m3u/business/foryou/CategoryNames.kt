package com.m3u.business.foryou

import com.m3u.data.repository.parental.isAdultCategory

/**
 * Servers have no field for the subject of a category, only its name, so these read the name.
 * They look for the start of a word: "esport" finds "Esportes" and "| ESPORTES HD", not "Transporte".
 */
internal object CategoryNames {
    private val SPORTS = words(
        "esport", "sport", "deport", "futebol", "football", "futbol", "soccer", "premiere", "espn",
        "combate", "ufc", "nba", "nfl", "dazn", "brasileirao", "libertadores", "campeonato",
        "formula 1", "conmebol",
    )
    private val KIDS = words(
        "infanti", "kids", "crianca", "desenho", "animacao", "animacoes", "gloob", "cartoon",
        "children", "nino", "ninos",
    )

    /** In the order they are shown. */
    private val SOAP_OPERAS = listOf(
        words("novela", "telenovela", "soap opera"),
        words("turca", "turco", "turkish"),
        words("dorama", "k-drama", "kdrama"),
    )

    /** Channels that servers rename every day after the matches they will show. */
    private val MATCHES = words(
        "jogos do dia", "jogos de hoje", "jogos da semana", "jogos ao vivo", "futebol ao vivo",
        "partidas", "eventos",
    )
    private val RELEASES = words(
        "lancamento", "novidade", "estreia", "recem", "recentes", "adicionad", "novos", "novas",
        "em cartaz", "new release", "recently added", "estreno",
    )

    fun isAdult(category: String): Boolean = isAdultCategory(category)

    fun isSports(category: String): Boolean = SPORTS in category.simplified() && !isAdult(category)

    fun isMatches(category: String): Boolean = MATCHES in category.simplified() && !isAdult(category)

    fun isKids(category: String): Boolean = KIDS in category.simplified() && !isAdult(category)

    /** Novelas, then the Turkish ones, then doramas: they are looked for by different people. */
    fun soapOperas(categories: List<String>): List<String> = categories
        .filterNot(::isAdult)
        .map { category -> category to SOAP_OPERAS.indexOfFirst { it in category.simplified() } }
        .filter { (_, place) -> place >= 0 }
        .sortedBy { (_, place) -> place }
        .map { (category, _) -> category }

    fun isReleases(category: String): Boolean = RELEASES in category.simplified()

    private fun words(vararg beginnings: String): Regex =
        Regex(beginnings.joinToString(separator = "|", prefix = """\b(?:""", postfix = ")", transform = Regex::escape))
}

private val BRACKETS = Regex("""\[[^]]*]""")
private val VERSIONS = Regex(
    """\b(?:4k|8k|uhd|fhd|hd|sd|h\.?26[45]|hevc|1080p?|720p?|leg|legendad[oa]s?|dub|dublad[oa]s?|alt|hdr|cam)\b"""
)
private val NOT_LETTERS_OR_DIGITS = Regex("""[^\p{L}\p{N}]+""")

/** The same for "Globo SP FHD", "Globo SP [H265]" and "Globo SP": they are one choice, not three. */
internal fun String.withoutVersion(): String {
    val name = simplified()
    return name
        .replace(BRACKETS, " ")
        .replace(VERSIONS, " ")
        .replace(NOT_LETTERS_OR_DIGITS, " ")
        .trim()
        .ifEmpty { name }
}

private const val ACCENTED = "áàâãäéèêëíìîïóòôõöúùûüçñ"
private const val PLAIN = "aaaaaeeeeiiiiooooouuuucn"

internal fun String.simplified(): String = lowercase()
    .map { char -> ACCENTED.indexOf(char).let { if (it < 0) char else PLAIN[it] } }
    .joinToString("")

/** Except what belongs to the name, as in "+18" and "[XXX] Adultos". */
private val DECORATION = Regex(
    """^(?:(?!\+\s?\d|\[[^\]]*[\p{L}\p{N}][^\]]*]|\([^)]*[\p{L}\p{N}][^)]*\))[^\p{L}\p{N}])+""" +
        """|[^\p{L}\p{N})\]!?.+]+$"""
)
private val KIND = Regex(
    """^(?:canais|canal|filmes?|s[eé]ries?|vod|tv|movies?|live)\s*[|:•-]\s*(?=\S)""",
    RegexOption.IGNORE_CASE,
)

/** "▶️CANAIS | PREMIERE" is "PREMIERE": the row already says that these are channels. */
fun String.categoryLabel(): String {
    val name = replace(DECORATION, "")
    return name.replace(KIND, "").replace(DECORATION, "").ifEmpty { name }.ifEmpty { trim() }
}

/**
 * What to call each of these when they are side by side. The kind stays in the names that would be
 * the same without it.
 */
fun List<String>.categoryLabels(): Map<String, String> {
    val labels = associateWith(String::categoryLabel)
    val times = labels.values.groupingBy { it }.eachCount()
    return labels.mapValues { (category, label) ->
        if (times.getValue(label) == 1) label
        else category.replace(DECORATION, "").ifEmpty { category }
    }
}
