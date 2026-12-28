package com.m3u.data.tv.mode

import androidx.compose.runtime.Immutable

/** How the interface gets onto a given TV. Each brand only accepts its own way. */
enum class TvKind {
    /** The TV's remote-control channel opens its browser. */
    SAMSUNG,

    /** webOS opens the address in its browser. */
    LG,

    /** TCL, Sony, Philips and others with Google TV: Android TV Remote protocol. */
    GOOGLE_TV,

    /** Older Panasonic Viera: the network remote opens the browser. */
    PANASONIC,

    /** Anything else that plays media from the network: the phone shows up in the TV's sources. */
    MEDIA_SOURCE,
}

@Immutable
data class TvDevice(
    val name: String,
    val host: String,
    val kind: TvKind,
)

enum class TvConnectResult {
    /** The interface was loaded by the TV. */
    OPENED,

    /** The person has to pick "Kodo TV" in the TV's own sources menu. */
    PICK_SOURCE,

    /** The TV took the command but never loaded the interface. */
    NOT_LOADED,
    DENIED,
    WRONG_CODE,
    UNREACHABLE,
    NO_WIFI,
    EMPTY_LIBRARY,
}

@Immutable
data class TvSession(
    /** Shown only as a fallback for TVs that refuse to be opened from the phone. */
    val address: String,
    val connectedHost: String? = null,
)
