package com.m3u.data.tv.cast

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/** A TV of the network. [location] is how the native side finds it. */
@Immutable
@Serializable
data class TvDevice(
    val name: String,
    val location: String,
)

/** A connection to a TV. [number] tells apart two connections to the same one. */
@Immutable
data class TvSession(
    val device: TvDevice,
    val number: Int,
)

enum class TvConnectResult { CONNECTED, NO_WIFI, UNREACHABLE }

/** What to show on the TV. */
@Serializable
internal data class TvVideo(
    val id: String,
    val title: String,
    val url: String,
    val userAgent: String? = null,
    /** Known to be a channel. Otherwise the provider's answer tells. */
    val live: Boolean = false,
    val resumeMs: Long = 0L,
    /** Only an episode gives way to the next one when it ends. */
    val goesOn: Boolean = false,
)

@Immutable
@Serializable
data class TvReport(
    val videoId: String = "",
    val playing: Boolean = false,
    val loading: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val volume: Int = 0,
    val live: Boolean = false,
    val events: List<TvEvent> = emptyList(),
)

/** Which fields are filled depends on [kind]. */
@Immutable
@Serializable
data class TvEvent(
    val kind: String,
    val id: String = "",
    val from: String = "",
    val to: String = "",
    val ended: Boolean = false,
    val message: String = "",
) {
    companion object {
        const val ENDED = "ended"

        /** The TV went to the next video by itself, or by its remote. */
        const val MOVED = "moved"

        /** The video could not be shown. The TV stays connected. */
        const val TROUBLE = "trouble"
        const val WANTS_NEXT = "wantsNext"
        const val WANTS_PREVIOUS = "wantsPrevious"
    }
}
