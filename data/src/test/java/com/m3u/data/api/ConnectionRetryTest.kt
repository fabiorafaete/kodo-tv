package com.m3u.data.api

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ConnectionRetryTest {
    private var asked = 0
    private var time = 0L

    private fun client(failures: Int, takes: Long = 0, error: () -> IOException = { ConnectException() }) =
        OkHttpClient.Builder()
            .addInterceptor(ConnectionRetry(now = { time }, sleep = { time += it }))
            .addInterceptor { chain ->
                time += takes
                if (asked++ < failures) throw error()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("").body("ok".toResponseBody()).build()
            }
            .build()

    private val request = Request.Builder().url("http://provider.example/get.php").build()

    @Test
    fun `a server that refuses for a moment is asked again`() {
        assertEquals(200, client(failures = 3).newCall(request).execute().code)
        assertEquals(4, asked)
    }

    @Test
    fun `gives up on a server that stays down`() {
        assertFailsWith<ConnectException> { client(failures = 9).newCall(request).execute() }
        assertEquals(4, asked)
    }

    @Test
    fun `long waits are not repeated`() {
        assertFailsWith<ConnectException> {
            client(failures = 9, takes = 60_000).newCall(request).execute()
        }
        assertEquals(1, asked)
    }

    @Test
    fun `other failures and requests that change something are not repeated`() {
        assertFailsWith<UnknownHostException> {
            client(failures = 9) { UnknownHostException() }.newCall(request).execute()
        }
        assertEquals(1, asked)
        val post = request.newBuilder().post("".toRequestBody()).build()
        assertFailsWith<ConnectException> { client(failures = 9).newCall(post).execute() }
        assertEquals(2, asked)
        val https = request.newBuilder().url("https://provider.example/get.php").build()
        assertFailsWith<ConnectException> { client(failures = 9).newCall(https).execute() }
        assertEquals(3, asked)
    }
}
