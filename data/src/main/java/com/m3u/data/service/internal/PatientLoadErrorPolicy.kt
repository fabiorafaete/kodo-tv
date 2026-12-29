package com.m3u.data.service.internal

import androidx.media3.common.C
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The local server already insists with the provider before it reports a failure. Repeating all of
 * that here would leave the person minutes in front of a video that is not coming.
 */
internal class PatientLoadErrorPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorInfo): Long {
        val isRefusal = loadErrorInfo.exception is InvalidResponseCodeException
        val waited = loadErrorInfo.loadEventInfo.loadDurationMs.milliseconds
        return if (isRefusal && isFinalRefusal(waited)) {
            C.TIME_UNSET
        } else {
            super.getRetryDelayMsFor(loadErrorInfo)
        }
    }
}

/** A refusal that comes quickly may be a passing one. */
internal fun isFinalRefusal(waited: Duration): Boolean = waited >= 5.seconds
