package com.m3u.data.repository.playlist

import com.m3u.data.database.dao.KeptChannel
import com.m3u.data.parser.m3u.M3UData
import com.m3u.data.worker.playlistWorkTag
import java.io.File
import java.io.IOException
import kotlin.math.abs

/** How JSON and web pages begin. */
private val NOT_AN_ADDRESS = setOf('{', '[', '<')

/**
 * Whether the first entry of an answer shows that it is not a playlist: a page, the answer of an API or a
 * sentence such as "Server under maintenance", which would become a channel that never plays.
 */
internal fun M3UData.isNotFromAPlaylist(): Boolean {
    if (url.firstOrNull() in NOT_AN_ADDRESS) return true
    // The address of an entry that describes itself is taken as it is, even when it is the name of a file.
    val isDescribed = duration != -1.0 || id.isNotEmpty() || group.isNotEmpty() ||
        title != url.substringAfterLast('/').substringBefore('?')
    if (isDescribed || "://" in url) return false
    return url.any(Char::isWhitespace) || url.none { it in "/.:" }
}

/**
 * Tells which channels of a new M3U are the ones the person marked. The several qualities of a channel often
 * share its guide, so that alone is not enough: the others would be lost.
 *
 * @param missingUrls the addresses of marked channels that are not in the new playlist.
 */
internal class KeptM3uChannels(kept: List<KeptChannel>, missingUrls: Set<String>) {
    private val urls = kept.mapTo(HashSet(), KeptChannel::url)

    /** Some providers change the address every time. Each one stands for a single channel of the new list. */
    private val moved = kept
        .filter { it.url in missingUrls && !it.relationId.isNullOrBlank() }
        .groupingBy { it.relationId to it.title }
        .eachCount()
        .toMutableMap()

    fun isKept(url: String, relationId: String?, title: String): Boolean {
        if (url in urls) return true
        val key = relationId to title
        val left = moved[key] ?: return false
        if (left == 1) moved.remove(key) else moved[key] = left - 1
        return true
    }
}

/**
 * A playlist that suddenly has far fewer items is more often a provider in trouble than a smaller playlist.
 * What is missing stays until a later update finds the same. One small file remembers each case.
 */
internal class ShrinkGuard(
    private val directory: File,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** @return whether what did not come may be removed. */
    fun mayRemove(playlistUrl: String, existing: Int, received: Int): Boolean {
        val file = File(directory, fileName(playlistUrl))
        if (!isSuspicious(existing, received)) {
            file.delete()
            return true
        }
        val (since, before) = read(file) ?: (null to 0)
        val isSame = since != null && since <= now() && abs(received - before) <= before * SAME_SHARE
        if (isSame && now() - since!! >= CONFIRMATION_MILLIS) {
            file.delete()
            return true
        }
        if (!isSame) write(file, received)
        return false
    }

    fun deleteUnused(playlistUrls: List<String>) {
        val used = playlistUrls.mapTo(HashSet(), ::fileName)
        directory.listFiles()?.filterNot { it.name in used }?.forEach(File::delete)
    }

    private fun read(file: File): Pair<Long, Int>? = try {
        val (since, received) = file.readText().split(' ')
        since.toLong() to received.toInt()
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IndexOutOfBoundsException) {
        null
    }

    private fun write(file: File, received: Int) {
        try {
            directory.mkdirs()
            file.writeText("${now()} $received")
        } catch (_: IOException) {
            // Without it the next update waits once more, and nothing is lost.
        }
    }

    companion object {
        const val CONFIRMATION_MILLIS = 60 * 60 * 1000L
        private const val LARGEST_LOSS = 0.2
        private const val SAME_SHARE = 0.05

        /** Losing a few channels of a short list is an ordinary change. */
        private const val SMALLEST_LOSS = 50

        /** Not every file system takes a colon. */
        fun fileName(playlistUrl: String): String = playlistWorkTag(playlistUrl).replace(':', '-')

        fun isSuspicious(existing: Int, received: Int): Boolean =
            existing - received >= SMALLEST_LOSS && existing - received > existing * LARGEST_LOSS
    }
}
