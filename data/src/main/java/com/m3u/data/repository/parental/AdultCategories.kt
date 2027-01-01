package com.m3u.data.repository.parental

private val ADULT = Regex(
    """\b(?:adult|xxx|porn|er[oó]tic|hentai|sexy|sexo|onlyfans|privacy)""",
    RegexOption.IGNORE_CASE,
)
private val ADULT_AGE = Regex("""\+\s*18|18\s*\+""")

/** Cartoons for grown-ups, in spite of the name. */
private val NOT_ADULT = Regex("""\badult swim""", RegexOption.IGNORE_CASE)

/** Servers have no field for this, only the name of the category. */
fun isAdultCategory(name: String): Boolean =
    (ADULT.containsMatchIn(name) && !NOT_ADULT.containsMatchIn(name)) || ADULT_AGE.containsMatchIn(name)
