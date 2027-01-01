package com.m3u.data.service.internal

import android.net.Uri
import androidx.core.net.toUri
import com.jakewharton.disklrucache.DiskLruCache
import com.m3u.data.service.WatchProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

internal class ChannelPreferenceProvider(
    directory: File
) {
    private val limitedParallelism = Dispatchers.IO.limitedParallelism(1, "channel-preference")
    private val cache = openPreferenceCache(directory)

    suspend operator fun get(
        channelUrl: String
    ): ChannelPreference? = withContext(limitedParallelism) {
        runCatching {
            val key = encodeKey(channelUrl)
            val snapshot = cache.get(key) ?: return@withContext null
            snapshot.use {
                val progress = decodeProgress(it.getString(0))
                ChannelPreference(
                    cwPosition = progress.position,
                    duration = progress.duration,
                    finished = progress.finished,
                    mineType = it.getString(1)?.takeIf { it.isNotEmpty() },
                    thumbnail = it.getString(2)?.toUri()
                )
            }
        }
            .getOrNull()
    }

    suspend operator fun set(
        channelUrl: String,
        value: ChannelPreference
    ) = withContext(limitedParallelism) {
        runCatching {
            val key = encodeKey(channelUrl)
            val editor = cache.edit(key) ?: return@withContext
            editor.set(0, encodeProgress(WatchProgress(value.cwPosition, value.duration, value.finished)))
            editor.set(1, value.mineType.orEmpty())
            editor.set(2, value.thumbnail?.toString().orEmpty())
            editor.commit()
        }
    }

    // [a-z0-9_-]{1,64}
    private fun encodeKey(channelUrl: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hashBytes = digest.digest(channelUrl.toByteArray(Charsets.UTF_8))
        return hashBytes.joinToString("") { "%02x".format(it) }
    }
}

private const val FIRST_VERSION = 1
private const val VALUES_PER_ENTRY = 3
private const val MAX_BYTES = 4 * 1024 * 1024L

/**
 * The cache erases itself when it is opened with another version. It used to get the one of the app,
 * so every update lost where each video was left; now it always gets the one it already has.
 */
internal fun openPreferenceCache(directory: File): DiskLruCache = DiskLruCache.open(
    directory,
    versionOf(directory) ?: FIRST_VERSION,
    VALUES_PER_ENTRY,
    MAX_BYTES,
)

/** The third line of the journal, after its name and the version of its format. */
private fun versionOf(directory: File): Int? =
    sequenceOf("journal", "journal.bkp")
        .map(directory::resolve)
        .firstOrNull(File::exists)
        ?.let { journal ->
            runCatching { journal.useLines { lines -> lines.elementAtOrNull(2)?.toIntOrNull() } }.getOrNull()
        }
        ?.takeIf { it > 0 }

/**
 * @param cwPosition the continue watching position of the channel.
 * @param duration how long the channel is, when it is known.
 * @param finished whether it was watched to the end since it was last started over.
 * @param mineType the mine type of the channel.
 */
internal data class ChannelPreference(
    val cwPosition: Long = -1L,
    val duration: Long = -1L,
    val finished: Boolean = false,
    val mineType: String? = null,
    val thumbnail: Uri? = null
)
