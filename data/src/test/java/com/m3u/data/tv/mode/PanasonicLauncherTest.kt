package com.m3u.data.tv.mode

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanasonicLauncherTest {
    private val url = "http://127.0.0.1:8899/123456"

    @Test
    fun `hands the address over when the TV calls back`() {
        var received = byteArrayOf()
        var callback: Thread? = null
        val tv = tv { action, body ->
            if ("X_LaunchApp" in action) {
                "<X_SessionId>7</X_SessionId>"
            } else {
                val (host, port) = Regex("<X_ConnectAddr>(.*?):(\\d+)<").find(body)!!.destructured
                callback = thread {
                    Socket(host, port.toInt()).use { received = it.getInputStream().readBytes() }
                }
                ""
            }
        }
        try {
            assertTrue(runBlocking { PanasonicLauncher().open("127.0.0.1", url, tv.address.port) })
            callback?.join()
            assertArrayEquals(panasonicAddress(url), received)
        } finally {
            tv.stop(0)
        }
    }

    @Test
    fun `gives up on a TV that only takes encrypted commands`() {
        val tv = tv { _, _ -> null }
        try {
            assertFalse(runBlocking { PanasonicLauncher().open("127.0.0.1", url, tv.address.port) })
        } finally {
            tv.stop(0)
        }
    }

    private fun tv(answer: (action: String, body: String) -> String?): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/nrc/control_0") { exchange ->
                val reply = answer(
                    exchange.requestHeaders.getFirst("SOAPAction"),
                    exchange.requestBody.readBytes().decodeToString(),
                )
                val bytes = reply.orEmpty().encodeToByteArray()
                exchange.sendResponseHeaders(if (reply == null) 500 else 200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
}
