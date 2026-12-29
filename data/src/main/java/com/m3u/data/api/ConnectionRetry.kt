package com.m3u.data.api

import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException

/**
 * Playlist servers refuse connections for a moment when they are busy, and the next one works.
 * Only repeats a GET that got no answer, and never one that has already taken long. A refused https
 * usually means that the server only has http, which is for the caller to try.
 */
internal class ConnectionRetry(
    private val delaysMillis: List<Long> = listOf(1_000, 3_000, 6_000),
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val sleep: (Long) -> Unit = Thread::sleep,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val startedAt = now()
        var attempt = 0
        while (true) {
            try {
                return chain.proceed(request)
            } catch (error: IOException) {
                val isConnection = error is ConnectException || error is SocketTimeoutException
                val delay = delaysMillis.getOrNull(attempt++)
                if (!isConnection || delay == null || request.method != "GET" || request.isHttps ||
                    now() - startedAt > PATIENCE_MILLIS || chain.call().isCanceled()
                ) {
                    throw error
                }
                sleep(delay)
            }
        }
    }

    private companion object {
        const val PATIENCE_MILLIS = 30_000
    }
}
