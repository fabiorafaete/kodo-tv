package com.m3u.data.tv.mode

import android.content.Context
import android.util.Base64
import androidx.core.content.edit
import com.m3u.data.Certs
import com.m3u.data.SSLs
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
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
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.Base64 as Base64Encoder
import javax.inject.Inject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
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
    private val http = OkHttpClient.Builder().callTimeout(6, TimeUnit.SECONDS).build()

    /**
     * Sets differ in what they accept, so each way is only tried when [loaded] says the previous
     * one did not bring the interface up:
     * 1. the command that carries the address, for sets up to around 2020;
     * 2. opening the browser and typing the address into it, for the ones that ignore the first.
     */
    suspend fun samsung(
        host: String,
        url: String,
        loaded: suspend (Duration) -> Boolean,
    ): LaunchOutcome {
        val name = Base64.encodeToString(CLIENT_NAME.toByteArray(), Base64.NO_WRAP)
        val token = keys[host]?.let { "&token=$it" }.orEmpty()
        val channel = "wss://$host:8002/api/v2/channels/samsung.remote.control?name=$name$token"
        return talk(channel) { socket, incoming ->
            when (val allowed = withTimeoutOrNull(PERMISSION_TIMEOUT) { allowed(host, incoming) }) {
                LaunchOutcome.SENT -> Unit
                else -> return@talk allowed ?: LaunchOutcome.DENIED
            }
            val installed = SAMSUNG_BROWSERS.filter { samsungApp(host, it, "GET") }
            // Sets with the renamed browser ignore the address, so they go straight to typing it.
            // The older one is tried even when missing here, as some sets do not list it.
            if (RENAMED_BROWSER !in installed) {
                socket.send(samsungLaunch(BUILT_IN_BROWSER, url))
                if (loaded(LAUNCH_TIMEOUT)) return@talk LaunchOutcome.SENT
            }
            for (appId in installed) {
                repeat(TYPING_ATTEMPTS) {
                    typeOnSamsung(host, appId, url, socket, incoming)
                    if (loaded(LAUNCH_TIMEOUT)) return@talk LaunchOutcome.SENT
                }
            }
            LaunchOutcome.SENT
        }
    }

    private suspend fun allowed(host: String, incoming: ReceiveChannel<JsonObject>): LaunchOutcome {
        for (message in incoming) {
            when (message.text("event")) {
                "ms.channel.connect" -> {
                    message["data"]?.jsonObject?.text("token")?.let { keys[host] = it }
                    return LaunchOutcome.SENT
                }

                "ms.channel.unauthorized", "ms.channel.timeOut" -> {
                    keys[host] = null
                    return LaunchOutcome.DENIED
                }
            }
        }
        return LaunchOutcome.DENIED
    }

    /** Points at the address bar like the remote's pointer does, then fills it in. */
    private suspend fun typeOnSamsung(
        host: String,
        appId: String,
        url: String,
        socket: WebSocket,
        incoming: ReceiveChannel<JsonObject>,
    ) {
        // Always from its start page, where the address bar is in a known place.
        samsungApp(host, appId, "DELETE")
        delay(1.5.seconds)
        if (!samsungApp(host, appId, "POST")) return
        delay(BROWSER_START)
        while (incoming.tryReceive().isSuccess) Unit
        suspend fun move(x: Int, y: Int) {
            socket.send(samsungPointerMove(x, y))
            delay(120.milliseconds)
        }
        repeat(12) { move(-300, -300) }
        repeat(8) { move(60, 0) }
        repeat(POINTER_ROWS) {
            move(0, 30)
            socket.send(samsungPointerClick())
            val focused = withTimeoutOrNull(1.seconds) {
                incoming.receiveAsFlow().first { it.text("event") == "ms.remote.imeStart" }
            } != null
            if (focused) {
                delay(500.milliseconds)
                socket.send(samsungText(url))
                delay(1.5.seconds)
                socket.send(samsungTextEnd())
                return
            }
        }
    }

    private suspend fun samsungApp(host: String, appId: String, method: String): Boolean =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("http://$host:8001/api/v2/applications/$appId")
                .method(method, if (method == "POST") ByteArray(0).toRequestBody() else null)
                .build()
            try {
                http.newCall(request).execute().use { it.isSuccessful }
            } catch (_: IOException) {
                false
            }
        }

    suspend fun lg(host: String, url: String, loaded: suspend (Duration) -> Boolean): LaunchOutcome {
        val secure = lg("wss://$host:3001", host, url, loaded)
        // Sets before 2018 only have the plain port.
        return if (secure == LaunchOutcome.UNREACHABLE) {
            lg("ws://$host:3000", host, url, loaded)
        } else {
            secure
        }
    }

    private suspend fun lg(
        endpoint: String,
        host: String,
        url: String,
        loaded: suspend (Duration) -> Boolean,
    ): LaunchOutcome = talk(endpoint) { socket, incoming ->
        socket.send(lgRegister(keys[host]))
        val allowed = withTimeoutOrNull(PERMISSION_TIMEOUT) {
            incoming.receiveAsFlow().firstOrNull { it.text("type") in setOf("registered", "error") }
        }
        if (allowed?.text("type") != "registered") {
            keys[host] = null
            return@talk LaunchOutcome.DENIED
        }
        allowed["payload"]?.jsonObject?.text("client-key")?.let { keys[host] = it }
        socket.send(lgOpen(url))
        if (!loaded(LAUNCH_TIMEOUT)) socket.send(lgBrowser(url))
        LaunchOutcome.SENT
    }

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
                conversation(socket, incoming)
            }
        } finally {
            // Closing right away would drop the command still in the queue.
            socket.close(1000, null)
        }
    }

    private companion object {
        const val CLIENT_NAME = "Kodo TV"

        const val BUILT_IN_BROWSER = "org.tizen.browser"
        const val RENAMED_BROWSER = "3202010022079"
        val SAMSUNG_BROWSERS = listOf(BUILT_IN_BROWSER, RENAMED_BROWSER)
        const val TYPING_ATTEMPTS = 2
        const val POINTER_ROWS = 11
        val BROWSER_START = 6.seconds
        val LAUNCH_TIMEOUT = 7.seconds

        /** Enough to find the remote and accept the request on the TV. */
        val PERMISSION_TIMEOUT = 45.seconds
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

private fun samsungRemote(params: JsonObjectBuilder.() -> Unit): String = buildJsonObject {
    put("method", "ms.remote.control")
    putJsonObject("params", params)
}.toString()

internal fun samsungPointerMove(x: Int, y: Int): String = samsungRemote {
    put("Cmd", "Move")
    put("TypeOfRemote", "ProcessMouseDevice")
    putJsonObject("Position") {
        put("x", x)
        put("y", y)
        put("Time", System.currentTimeMillis().toString())
    }
}

internal fun samsungPointerClick(): String = samsungRemote {
    put("Cmd", "LeftClick")
    put("TypeOfRemote", "ProcessMouseDevice")
}

internal fun samsungText(text: String): String = samsungRemote {
    put("Cmd", Base64Encoder.getEncoder().encodeToString(text.toByteArray()))
    put("DataOfCmd", "base64")
    put("TypeOfRemote", "SendInputString")
}

/** Closes the TV's keyboard, which also takes the browser to what was typed. */
internal fun samsungTextEnd(): String = samsungRemote { put("TypeOfRemote", "SendInputEnd") }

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

/** For sets that open nothing with the plain request. */
internal fun lgBrowser(url: String): String = buildJsonObject {
    put("type", "request")
    put("id", "browser")
    put("uri", "ssap://system.launcher/launch")
    putJsonObject("payload") {
        put("id", "com.webos.app.browser")
        putJsonObject("params") { put("target", url) }
    }
}.toString()
