package com.m3u.data.parser.xtream

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The account behind a panel's own playlist link, such as
 * `http://host/get.php?username=u&password=p&type=m3u_plus`, or behind the address of its API, which is
 * what the app itself copies for an account. Null for any other link.
 */
internal fun String.toXtreamAccountOrNull(): XtreamInput? {
    val url = trim().toHttpUrlOrNull() ?: return null
    if (url.pathSegments.last().lowercase() !in ACCOUNT_PAGES) return null
    val username = url.queryParameter("username")?.takeIf(String::isNotBlank) ?: return null
    val password = url.queryParameter("password")?.takeIf(String::isNotBlank) ?: return null
    return XtreamInput(basicUrl = url.origin(), username = username, password = password)
}

/** The API of a panel never answers with a playlist, even when it was once saved as one. */
internal fun String.isXtreamApiLink(): Boolean =
    trim().toHttpUrlOrNull()?.pathSegments?.last().equals(API_PAGE, ignoreCase = true)

private const val API_PAGE = "player_api.php"
private val ACCOUNT_PAGES = setOf("get.php", API_PAGE)

/** Keeps only the server of an address, because people also paste the whole link there. */
internal fun String.toXtreamServer(): String = trim().toHttpUrlOrNull()?.origin() ?: this

/** Many playlist servers only have http, while links often gain an "s" on the way to the person. */
internal fun String.toPlainHttpOrNull(): String? = trim()
    .takeIf { it.startsWith("https://", ignoreCase = true) }
    ?.let { "http://" + it.substring("https://".length) }

/**
 * The account behind a playlist that a panel wrote, told by the addresses in it: every one is from the same
 * server and account, and there are films or series among them. A list that mixes sources has none.
 */
internal class XtreamAccountFinder {
    private var found: XtreamInput? = null
    private var isMixed = false
    private var hasLibrary = false
    private var channelPrefixes = emptyList<String>()
    private var libraryPrefixes = emptyList<String>()

    val account: XtreamInput? get() = found.takeIf { hasLibrary && !isMixed }

    fun see(url: String) {
        if (isMixed) return
        if (found == null) start(url)
        val isLibrary = libraryPrefixes.any { url.isItemOf(it) }
        hasLibrary = hasLibrary || isLibrary
        if (!isLibrary && channelPrefixes.none { url.isItemOf(it) }) isMixed = true
    }

    private fun start(url: String) {
        val address = url.toHttpUrlOrNull() ?: return
        val segments = address.pathSegments
        val names = if (segments.first() in KINDS) segments.drop(1) else segments
        if (names.size != 3 || names.any(String::isBlank)) return
        // As written, for the other addresses to be compared without being taken apart.
        val server = url.split('/').take(3).joinToString("/")
        val login = url.split('/').dropLast(1).takeLast(2).joinToString("/")
        found = XtreamInput(basicUrl = address.origin(), username = names[0], password = names[1])
        channelPrefixes = listOf("$server/$login/", "$server/live/$login/")
        libraryPrefixes = listOf("$server/movie/$login/", "$server/series/$login/")
    }

    private fun String.isItemOf(prefix: String): Boolean =
        startsWith(prefix) && length > prefix.length && this[prefix.length].isDigit() && indexOf('/', prefix.length) < 0

    private companion object {
        val KINDS = setOf("live", "movie", "series")
    }
}

private fun HttpUrl.origin(): String {
    val server = if (':' in host) "[$host]" else host
    return if (port == HttpUrl.defaultPort(scheme)) "$scheme://$server" else "$scheme://$server:$port"
}
