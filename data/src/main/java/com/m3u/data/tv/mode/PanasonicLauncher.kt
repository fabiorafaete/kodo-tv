package com.m3u.data.tv.mode

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import timber.log.Timber

/**
 * Opens an address in the browser of a Panasonic Viera: the TV starts it, calls the phone back and
 * reads the address from that connection.
 */
internal class PanasonicLauncher @Inject constructor() {
    private val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()

    suspend fun open(host: String, url: String, port: Int = PORT): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val reply = command(
                    host,
                    port,
                    "X_LaunchApp",
                    "<X_AppType>vc_app</X_AppType>" +
                        "<X_LaunchKeyword>resource_id=$BROWSER</X_LaunchKeyword>",
                )
                val session = Regex("<X_SessionId>(.*?)</X_SessionId>").find(reply)?.groupValues?.get(1)
                    ?: return@withContext false
                ServerSocket(0).use { server ->
                    server.soTimeout = CALLBACK_TIMEOUT_MILLIS
                    val local = localAddressTowards(host, port)
                    command(
                        host,
                        port,
                        "X_ConnectApp",
                        "<X_AppType>vc_app</X_AppType><X_SessionId>$session</X_SessionId>" +
                            "<X_ConnectKeyword>Kodo TV</X_ConnectKeyword>" +
                            "<X_ConnectAddr>$local:${server.localPort}</X_ConnectAddr>",
                    )
                    server.accept().use { tv ->
                        // Somebody else on the network must not get the address.
                        if (tv.inetAddress != InetAddress.getByName(host)) return@withContext false
                        tv.getOutputStream().apply {
                            write(panasonicAddress(url))
                            flush()
                        }
                    }
                }
                true
            } catch (e: IOException) {
                Timber.tag("TvMode").w("Panasonic did not open the browser: ${e.javaClass.simpleName}")
                false
            }
        }

    private fun localAddressTowards(host: String, port: Int): String =
        Socket(host, port).use { it.localAddress.hostAddress.orEmpty() }

    private fun command(host: String, port: Int, action: String, arguments: String): String {
        val body = """<?xml version="1.0" encoding="utf-8"?>""" +
            """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" """ +
            """s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>""" +
            """<u:$action xmlns:u="urn:$SERVICE">$arguments</u:$action></s:Body></s:Envelope>"""
        val request = Request.Builder()
            .url("http://$host:$port/nrc/control_0")
            .header("SOAPAction", "\"urn:$SERVICE#$action\"")
            .post(body.toRequestBody("text/xml; charset=utf-8".toMediaType()))
            .build()
        return http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            response.peekBody(MAX_REPLY_BYTES).string()
        }
    }

    private companion object {
        const val PORT = 55000
        const val BROWSER = "1063"
        const val SERVICE = "panasonic-com:service:p00NetworkControl:1"
        const val CALLBACK_TIMEOUT_MILLIS = 15_000
        const val MAX_REPLY_BYTES = 64L * 1024
    }
}

internal fun panasonicAddress(url: String): ByteArray = ByteArrayOutputStream().apply {
    val bytes = url.encodeToByteArray()
    write(byteArrayOf(0xF4.toByte(), 1, 1, 0, 0, 0, 0, bytes.size.toByte()))
    write(bytes)
    write(0)
}.toByteArray()
