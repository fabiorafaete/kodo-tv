package com.m3u.data.service.internal.spare

import android.os.Build
import android.os.Process
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi

/** The spare engine only enters when the main player got the stream and could not understand it. */
@OptIn(UnstableApi::class)
internal object SpareEnginePolicy {
    /** Older phones do not carry it. */
    val isInstalled: Boolean by lazy {
        Process.is64Bit() && Build.SUPPORTED_64_BIT_ABIS.firstOrNull() == "arm64-v8a"
    }

    /** Protected streams and the ones with a provider's session belong to the main player. */
    fun canOpen(url: String, isProtected: Boolean, isFromProvider: Boolean): Boolean =
        !isProtected && !isFromProvider && url.substringBefore("://", "").lowercase() in SCHEMES

    fun canHelpWith(errorCode: Int): Boolean = errorCode in FORMAT_ERRORS

    /** Without a decoder the main player does not fail: it plays in silence, or sound over a black screen. */
    fun isMissingDecoder(tracks: Tracks): Boolean =
        isMissingDecoder(tracks.groups.map { group -> group.type to group.isSupported(true) })

    /** @param tracks the type of each one and whether it can be decoded. */
    fun isMissingDecoder(tracks: List<Pair<Int, Boolean>>): Boolean =
        listOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO).any { wanted ->
            val supports = tracks.filter { (type, _) -> type == wanted }
            supports.isNotEmpty() && supports.none { (_, isSupported) -> isSupported }
        }

    /** An address comes from somebody's list; the engine also has schemes that read the phone's files. */
    private val SCHEMES = setOf("http", "https", "rtsp", "rtmp")

    private val FORMAT_ERRORS = setOf(
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    )
}
