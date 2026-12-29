package com.m3u.data.tv.cast

import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.ContextCompat
import com.m3u.data.nativebridge.SmartIptvNative
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.net.Inet4Address
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The connection with a TV of the same Wi-Fi. The TV plays with its own player, the native side keeps
 * it on the video, and only [disconnect] ends it.
 */
@Singleton
class TvCast @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val timber = Timber.tag("TvCast")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycle = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private var polling: Job? = null

    private val _session = MutableStateFlow<TvSession?>(null)
    val session: StateFlow<TvSession?> = _session.asStateFlow()

    private val _report = MutableStateFlow(TvReport())
    val report: StateFlow<TvReport> = _report.asStateFlow()

    private val _mediaToken = MutableStateFlow<MediaSession.Token?>(null)

    /** For a screen to send its volume buttons to the TV. */
    val mediaToken: StateFlow<MediaSession.Token?> = _mediaToken.asStateFlow()

    private val _events = Channel<TvEvent>(Channel.UNLIMITED)
    internal val events: Flow<TvEvent> = _events.receiveAsFlow()

    /** Emits the growing list of TVs for as long as it is collected. */
    fun discover(): Flow<List<TvDevice>> = flow {
        val found = linkedMapOf<String, TvDevice>()
        while (true) {
            localAddress()?.let { ip ->
                runCatching { json.decodeFromString<List<TvDevice>>(SmartIptvNative.castFind(ip)) }
                    .onFailure { timber.w(it, "search failed") }
                    .getOrDefault(emptyList())
                    .forEach { found[it.location] = it }
                emit(found.values.toList())
            }
            delay(2.seconds)
        }
    }
        .flowOn(Dispatchers.IO)

    /** Goes through to the end even if whoever asked is gone, so the TV is never left half connected. */
    suspend fun connect(device: TvDevice): TvConnectResult = scope.async {
        lifecycle.withLock {
            val ip = localAddress() ?: return@withLock TvConnectResult.NO_WIFI
            val isConnected = runCatching { SmartIptvNative.castConnect(device.location, ip) }
                .onFailure { timber.w(it, "connection failed") }
                .getOrDefault(false)
            if (!isConnected) return@withLock TvConnectResult.UNREACHABLE
            _report.value = TvReport()
            _session.value = TvSession(device, number = (_session.value?.number ?: 0) + 1)
            polling?.cancel()
            polling = scope.launch {
                while (isActive) {
                    refresh()
                    delay(500.milliseconds)
                }
            }
            // Refused when the person has already left the app; the TV works all the same.
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, TvCastService::class.java))
            }.onFailure { timber.w(it, "no service") }
            TvConnectResult.CONNECTED
        }
    }.await()

    /** The last report stays, for the phone to go on from there. */
    fun disconnect() {
        scope.launch {
            lifecycle.withLock {
                if (_session.value == null) return@withLock
                polling?.cancel()
                polling = null
                runCatching { SmartIptvNative.castDisconnect() }
                _session.value = null
            }
        }
    }

    internal fun publish(token: MediaSession.Token?) {
        _mediaToken.value = token
    }

    internal fun load(video: TvVideo) = command {
        SmartIptvNative.castLoad(json.encodeToString(video), video.resumeMs)
    }

    internal fun setNext(after: String, video: TvVideo?) = command {
        SmartIptvNative.castSetNext(after, video?.let { json.encodeToString(it) }.orEmpty())
    }

    internal fun setPlaying(on: Boolean) = command { SmartIptvNative.castSetPlaying(on) }

    internal fun seek(toMillis: Long) = command { SmartIptvNative.castSeek(toMillis) }

    /** @param fraction from 0 to 1. */
    fun setVolume(fraction: Float) = command {
        SmartIptvNative.castSetVolume((fraction.coerceIn(0f, 1f) * 100).roundToInt())
    }

    /** The native side only takes note and answers at once; [report] is up to date afterwards. */
    private fun command(what: () -> Unit) {
        if (_session.value == null) return
        what()
        refresh()
    }

    @Synchronized
    private fun refresh() {
        val text = SmartIptvNative.castReport().ifEmpty { return }
        val report = runCatching { json.decodeFromString<TvReport>(text) }
            .onFailure { timber.e(it, "unreadable report") }
            .getOrNull() ?: return
        _report.value = report.copy(events = emptyList())
        report.events.forEach { _events.trySend(it) }
    }

    /** The phone's own address on the Wi-Fi (or cable), or null when it is not on a local network. */
    private fun localAddress(): String? {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = manager.activeNetwork ?: return null
        val capabilities = manager.getNetworkCapabilities(network) ?: return null
        val isLocal = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        if (!isLocal) return null
        return manager.getLinkProperties(network)
            ?.linkAddresses
            ?.firstNotNullOfOrNull { it.address as? Inet4Address }
            ?.hostAddress
    }
}
