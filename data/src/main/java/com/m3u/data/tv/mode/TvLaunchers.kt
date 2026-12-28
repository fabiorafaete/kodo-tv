package com.m3u.data.tv.mode

import android.content.Context
import android.util.Base64
import androidx.core.content.edit
import com.m3u.data.Certs
import com.m3u.data.SSLs
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.add
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds

internal enum class LaunchOutcome { SENT, DENIED, UNREACHABLE }

/** Pairing keys TVs hand out once the person allows this phone. */
internal class TvKeyStore @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val preferences = context.getSharedPreferences("tv-mode", Context.MODE_PRIVATE)

    operator fun get(host: String): String? = preferences.getString(host, null)
    operator fun set(host: String, key: String?) = preferences.edit { putString(host, key) }
}

/**
 * Opens an address on Samsung and LG TVs. Both talk JSON over a WebSocket on the TV itself, with a
 * certificate the TV signs on its own, which is why only this client accepts it.
 */
internal class TvLaunchers @Inject constructor(
    private val keys: TvKeyStore,
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .sslSocketFactory(SSLs.TLSTrustAll.socketFactory, Certs.TrustAll)
        .hostnameVerifier { _, _ -> true }
        .build()

    suspend fun samsung(host: String, url: String, appId: String): LaunchOutcome {
        val name = Base64.encodeToString(CLIENT_NAME.toByteArray(), Base64.NO_WRAP)
        val token = keys[host]?.let { "&token=$it" }.orEmpty()
        val channel = "wss://$host:8002/api/v2/channels/samsung.remote.control?name=$name$token"
        return talk(channel) { socket, incoming ->
            for (message in incoming) {
                when (message.text("event")) {
                    "ms.channel.connect" -> {
                        message["data"]?.jsonObject?.text("token")?.let { keys[host] = it }
                        socket.send(samsungLaunch(appId, url))
                        return@talk LaunchOutcome.SENT
                    }

                    "ms.channel.unauthorized", "ms.channel.timeOut" -> {
                        keys[host] = null
                        return@talk LaunchOutcome.DENIED
                    }
                }
            }
            LaunchOutcome.DENIED
        }
    }

    suspend fun lg(host: String, url: String): LaunchOutcome {
        val secure = lg("wss://$host:3001", host, url)
        // Sets before 2018 only have the plain port.
        return if (secure == LaunchOutcome.UNREACHABLE) lg("ws://$host:3000", host, url) else secure
    }

    private suspend fun lg(endpoint: String, host: String, url: String): LaunchOutcome =
        talk(endpoint) { socket, incoming ->
            socket.send(lgRegister(keys[host]))
            for (message in incoming) {
                when (message.text("type")) {
                    "registered" -> {
                        message["payload"]?.jsonObject?.text("client-key")?.let { keys[host] = it }
                        socket.send(lgOpen(url))
                    }

                    "response" -> if (message.text("id") == LG_OPEN_ID) {
                        return@talk LaunchOutcome.SENT
                    }

                    "error" -> {
                        keys[host] = null
                        return@talk LaunchOutcome.DENIED
                    }
                }
            }
            LaunchOutcome.DENIED
        }

    /** Leaves the person enough time to find the remote and accept the request on the TV. */
    private suspend fun talk(
        endpoint: String,
        conversation: suspend (WebSocket, ReceiveChannel<JsonObject>) -> LaunchOutcome,
    ): LaunchOutcome {
        val incoming = Channel<JsonObject>(Channel.UNLIMITED)
        val opened = Channel<Boolean>(Channel.CONFLATED)
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened.trySend(true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching { Json.parseToJsonElement(text).jsonObject }
                    .onSuccess { incoming.trySend(it) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                incoming.close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                opened.trySend(false)
                incoming.close()
            }
        }
        val socket = client.newWebSocket(Request.Builder().url(endpoint).build(), listener)
        return try {
            if (withTimeoutOrNull(8.seconds) { opened.receive() } != true) {
                LaunchOutcome.UNREACHABLE
            } else {
                withTimeoutOrNull(45.seconds) { conversation(socket, incoming) }
                    ?: LaunchOutcome.DENIED
            }
        } finally {
            // Closing right away would drop the command still in the queue.
            socket.close(1000, null)
        }
    }

    private companion object {
        const val CLIENT_NAME = "Kodo TV"
    }
}

private const val LG_OPEN_ID = "open"

private fun JsonObject.text(key: String): String? =
    runCatching { this[key]?.jsonPrimitive?.contentOrNull }.getOrNull()

internal fun samsungLaunch(appId: String, url: String): String = buildJsonObject {
    put("method", "ms.channel.emit")
    putJsonObject("params") {
        put("event", "ed.apps.launch")
        put("to", "host")
        putJsonObject("data") {
            put("appId", appId)
            put("action_type", "NATIVE_LAUNCH")
            put("metaTag", url)
        }
    }
}.toString()

internal fun lgRegister(clientKey: String?): String = buildJsonObject {
    put("type", "register")
    put("id", "register")
    putJsonObject("payload") {
        put("forcePairing", false)
        put("pairingType", "PROMPT")
        if (clientKey != null) put("client-key", clientKey)
        putJsonObject("manifest") {
            put("manifestVersion", 1)
            put("appVersion", "1.0")
            putJsonArray("permissions") {
                add("LAUNCH")
                add("LAUNCH_WEBAPP")
            }
        }
    }
}.toString()

internal fun lgOpen(url: String): String = buildJsonObject {
    put("type", "request")
    put("id", LG_OPEN_ID)
    put("uri", "ssap://system.launcher/open")
    putJsonObject("payload") { put("target", url) }
}.toString()
