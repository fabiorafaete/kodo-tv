package com.m3u.data.repository.programme

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlin.time.Clock

private const val MINUTE_MILLIS = 60_000L

/** Programmes start on the minute: reads at once and again whenever the clock turns one. */
internal fun <T> everyMinute(
    now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    wait: suspend (Long) -> Unit = { millis -> delay(millis) },
    read: suspend () -> T,
): Flow<T> = flow {
    while (true) {
        emit(read())
        wait(MINUTE_MILLIS - now().mod(MINUTE_MILLIS))
    }
}.distinctUntilChanged()
