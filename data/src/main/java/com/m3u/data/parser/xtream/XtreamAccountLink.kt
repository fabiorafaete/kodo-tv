package com.m3u.data.parser.xtream

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The account behind a panel's own playlist link, such as
 * `http://host/get.php?username=u&password=p&type=m3u_plus`, or null for any other link.
 */
internal fun String.toXtreamAccountOrNull(): XtreamInput? {
    val url = trim().toHttpUrlOrNull() ?: return null
    if (!url.pathSegments.last().equals("get.php", ignoreCase = true)) return null
    val username = url.queryParameter("username")?.takeIf(String::isNotBlank) ?: return null
    val password = url.queryParameter("password")?.takeIf(String::isNotBlank) ?: return null
    return XtreamInput(basicUrl = url.origin(), username = username, password = password)
}

/** Keeps only the server of an address, because people also paste the whole link there. */
internal fun String.toXtreamServer(): String = trim().toHttpUrlOrNull()?.origin() ?: this

/** Many playlist servers only have http, while links often gain an "s" on the way to the person. */
internal fun String.toPlainHttpOrNull(): String? = trim()
    .takeIf { it.startsWith("https://", ignoreCase = true) }
    ?.let { "http://" + it.substring("https://".length) }

private fun HttpUrl.origin(): String {
    val server = if (':' in host) "[$host]" else host
    return if (port == HttpUrl.defaultPort(scheme)) "$scheme://$server" else "$scheme://$server:$port"
}
