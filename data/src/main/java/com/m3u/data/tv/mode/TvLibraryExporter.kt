package com.m3u.data.tv.mode

import android.content.Context
import com.m3u.core.foundation.architecture.preferences.Settings
import com.m3u.core.foundation.architecture.preferences.themePreferences
import com.m3u.data.database.dao.ChannelDao
import com.m3u.data.database.dao.PlaylistDao
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Playlist
import com.m3u.data.database.model.isSeries
import com.m3u.data.database.model.isVod
import com.m3u.data.nativebridge.SmartIptvNative
import com.m3u.data.service.PlayerManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

/** Hands what is stored on the phone to the local server, page by page to keep memory flat. */
internal class TvLibraryExporter @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val channelDao: ChannelDao,
    private val playlistDao: PlaylistDao,
    private val playerManager: PlayerManager,
    private val settings: Settings,
) {
    /** @return how many items the TV can show. */
    suspend fun export(): Int = withContext(Dispatchers.IO) {
        // It holds stream addresses, so it only exists while it is being read.
        val file = File.createTempFile("tv-library", ".tsv", context.cacheDir)
        try {
            val playlists = playlistDao.getAll().associateBy { it.url }
            val continuing = channelDao.observeContinueWatchingVodAndSeries().first()
                .mapNotNull { item -> playerManager.getContinuePosition(item)?.let { item to it } }
                .take(MAX_CONTINUING)
            val episodes = continuing.mapNotNull { (item, position) ->
                playerManager.getCurrentEpisode(item)?.id?.let { "E\tc${item.id}\t$it\t$position" }
            }
            val positions = continuing.associate { (item, position) -> item.id to position }
            val accent = settings.themePreferences().first().selection.argb
            file.bufferedWriter().use { out ->
                out.append("A\t#%06x\n".format(readableAccent(accent)))
                var lastId = 0
                while (true) {
                    val page = channelDao.getVisibleAfter(lastId, PAGE_SIZE)
                    page.forEach { channel ->
                        val line = playlists[channel.playlistUrl]
                            ?.let { tvLibraryLine(channel, it, positions[channel.id] ?: 0L) }
                        if (line != null) out.append(line).append('\n')
                    }
                    lastId = page.lastOrNull()?.id ?: break
                }
                episodes.forEach { out.append(it).append('\n') }
                positions.keys.forEach { id -> out.append("C\tc$id\n") }
            }
            SmartIptvNative.loadTvLibrary(file.absolutePath)
        } finally {
            file.delete()
        }
    }

    private companion object {
        const val PAGE_SIZE = 2_000
        const val MAX_CONTINUING = 20
    }
}

/** Lightens dark theme colours: the TV interface is always dark. */
internal fun readableAccent(argb: Int): Int {
    var (r, g, b) = listOf(argb shr 16 and 0xff, argb shr 8 and 0xff, argb and 0xff)
    while (0.299 * r + 0.587 * g + 0.114 * b < 140) {
        r += (255 - r) / 8 + 1
        g += (255 - g) / 8 + 1
        b += (255 - b) / 8 + 1
    }
    return (r.coerceAtMost(255) shl 16) or (g.coerceAtMost(255) shl 8) or b.coerceAtMost(255)
}

internal fun tvLibraryLine(channel: Channel, playlist: Playlist, positionMs: Long): String? {
    // Kodi style addresses carry options after a pipe.
    val url = channel.url.substringBefore('|')
    val isHttp = url.startsWith("http://") || url.startsWith("https://")
    // Browsers cannot unlock protected channels with the keys of the list.
    if (!isHttp || !channel.licenseType.isNullOrEmpty()) return null
    if (channel.category in playlist.hiddenCategories) return null
    val kind = when {
        playlist.isSeries -> "series"
        playlist.isVod || url.looksLikeFile() -> "movie"
        else -> "live"
    }
    val userAgent = channel.url.substringAfter('|', "")
        .split('&')
        .firstOrNull { it.startsWith("user-agent=", ignoreCase = true) }
        ?.substringAfter('=')
        ?: playlist.userAgent
    return listOf(
        "I",
        kind,
        "c${channel.id}",
        if (channel.favourite) "1" else "0",
        positionMs.toString(),
        channel.category,
        channel.title,
        channel.cover.orEmpty(),
        url,
        userAgent.orEmpty(),
    ).joinToString("\t") { it.replace(LINE_BREAKERS, " ") }
}

private val LINE_BREAKERS = Regex("[\\t\\r\\n]")
private val FILE_EXTENSIONS = listOf(".mp4", ".mkv", ".avi", ".mov", ".webm", ".m4v")

private fun String.looksLikeFile(): Boolean {
    val path = substringBefore('?').lowercase()
    return FILE_EXTENSIONS.any(path::endsWith)
}
