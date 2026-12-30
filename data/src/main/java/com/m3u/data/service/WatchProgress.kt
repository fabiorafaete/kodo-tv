package com.m3u.data.service

import androidx.compose.runtime.Immutable

/**
 * How much of a film or episode was watched.
 *
 * @param duration zero or less when it is not known.
 */
@Immutable
data class WatchProgress(
    val position: Long,
    val duration: Long = -1L,
    val finished: Boolean = false,
)
