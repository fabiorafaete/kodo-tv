package com.m3u.data.tv.mode

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.m3u.data.database.dao.ChannelDao
import com.m3u.data.database.dao.PlaylistDao
import com.m3u.data.nativebridge.SmartIptvNative
import com.m3u.data.parser.xtream.XtreamEpisodeInfo
import com.m3u.data.service.PlayerManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import timber.log.Timber
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Puts the app's interface on a TV of the same Wi-Fi and keeps both in sync.
 *
 * The phone serves the interface and relays the video; the TV runs it and is driven by its own
 * remote. Nothing is reachable from the network while [session] is null.
 */
@Singleton
class TvModeManager @Inject internal constructor(
    @param:ApplicationContext private val context: Context,
    private val discovery: TvDiscovery,
    private val launchers: TvLaunchers,
    private val googleTvRemote: GoogleTvRemote,
    private val panasonic: PanasonicLauncher,
    private val exporter: TvLibraryExporter,
    private val channelDao: ChannelDao,
    private val playlistDao: PlaylistDao,
    private val playerManager: PlayerManager,
) {
    private val timber = Timber.tag("TvMode")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycle = Mutex()
    private var work: Job? = null

    private val _session = MutableStateFlow<TvSession?>(null)
    val session: StateFlow<TvSession?> = _session.asStateFlow()

    fun discover(): Flow<List<TvDevice>> = discovery.discover()

    /** @param askCode asks for the code a Google TV shows the first time; null means giving up. */
    suspend fun connect(device: TvDevice, askCode: suspend () -> String?): TvConnectResult {
        start()?.let { return it }
        val url = _session.value?.address ?: return TvConnectResult.NO_WIFI
        _session.update { it?.copy(connectedHost = null) }
        return when (device.kind) {
            TvKind.SAMSUNG -> launchers.samsung(device.host, url) { loaded(device.host, it) }
                .toResult { loaded(device.host) }

            TvKind.LG -> launchers.lg(device.host, url) { loaded(device.host, it) }
                .toResult { loaded(device.host) }

            TvKind.GOOGLE_TV -> {
                val result = googleTvRemote.open(device.host, url, askCode)
                when {
                    result != TvConnectResult.OPENED -> result
                    loaded(device.host) -> result
                    else -> TvConnectResult.NOT_LOADED
                }
            }

            // Sets since 2019 want an encrypted pairing; those still list the phone as a source.
            TvKind.PANASONIC -> if (panasonic.open(device.host, url) && loaded(device.host)) {
                TvConnectResult.OPENED
            } else {
                TvConnectResult.PICK_SOURCE
            }

            TvKind.MEDIA_SOURCE -> TvConnectResult.PICK_SOURCE
        }
    }

    private suspend fun LaunchOutcome.toResult(loaded: suspend () -> Boolean) = when (this) {
        LaunchOutcome.UNREACHABLE -> TvConnectResult.UNREACHABLE
        LaunchOutcome.DENIED -> TvConnectResult.DENIED
        LaunchOutcome.SENT -> if (loaded()) TvConnectResult.OPENED else TvConnectResult.NOT_LOADED
    }

    /** Sending the command proves nothing; the TV asking for the page does. */
    private suspend fun loaded(host: String, timeout: Duration = PAGE_LOAD_TIMEOUT): Boolean =
        withTimeoutOrNull(timeout) { _session.first { it?.connectedHost == host } } != null

    /** Makes the interface available. @return why it could not, or null. */
    suspend fun start(): TvConnectResult? = lifecycle.withLock {
        withContext(Dispatchers.IO) {
            val ip = discovery.localAddress()?.hostAddress ?: return@withContext TvConnectResult.NO_WIFI
            val current = _session.value
            if (current != null && "//$ip:" in current.address) return@withContext null
            val port = SmartIptvNative.ensureServerStarted()
            if (port <= 0) return@withContext TvConnectResult.UNREACHABLE
            if (exporter.export() <= 0) return@withContext TvConnectResult.EMPTY_LIBRARY
            val random = SecureRandom()
            val code = "%06d".format(random.nextInt(1_000_000))
            val sourceToken = "%016x".format(random.nextLong())
            SmartIptvNative.setTvAccess(code, sourceToken, ip)
            _session.value = TvSession(address = "http://$ip:$port/$code")
            work?.cancel()
            work = scope.launch {
                launch { followTv() }
                launch { followPhone() }
            }
            ContextCompat.startForegroundService(context, Intent(context, TvModeService::class.java))
            null
        }
    }

    fun stop() {
        scope.launch {
            lifecycle.withLock {
                if (_session.value == null) return@withLock
                work?.cancel()
                work = null
                SmartIptvNative.setTvAccess("", "", "")
                SmartIptvNative.loadTvLibrary("")
                _session.value = null
            }
        }
    }

    private suspend fun followTv() {
        while (currentCoroutineContext().isActive) {
            // Blocks a thread of the IO pool, so there is no polling while nothing happens.
            val event = SmartIptvNative.nextTvEvent(EVENT_WAIT_MILLIS)
            if (event == null) {
                if (SmartIptvNative.tvIdleSeconds() > IDLE_LIMIT.inWholeSeconds) stop()
                continue
            }
            runCatching { apply(Json.parseToJsonElement(event).jsonObject) }
                .onFailure { timber.w(it, "TV event ignored") }
        }
    }

    private suspend fun apply(event: JsonObject) {
        fun text(key: String) = event[key]?.jsonPrimitive?.contentOrNull
        val channelId = text("id")?.removePrefix("c")?.toIntOrNull()
        when (text("type")) {
            "connected" -> {
                _session.update { it?.copy(connectedHost = text("ip")) }
                // The TV takes over; many accounts only allow one stream at a time.
                withContext(Dispatchers.Main) { playerManager.player.value?.stop() }
            }

            "favorite" -> channelDao.favouriteOrUnfavourite(
                id = channelId ?: return,
                target = event["value"]?.jsonPrimitive?.booleanOrNull ?: return,
            )

            "played" -> channelDao.updateSeen(channelId ?: return, System.currentTimeMillis())
            "progress" -> {
                // Episodes are not stored on their own, so they are known by address only.
                val url = channelId?.let { channelDao.get(it)?.url } ?: text("url") ?: return
                val position = event["position_ms"]?.jsonPrimitive?.longOrNull ?: return
                playerManager.setCwPosition(url, position.takeIf { it > 0L } ?: -1L)
                val series = text("series")?.removePrefix("c")?.toIntOrNull()
                    ?.let { channelDao.get(it) }
                    ?: return
                val next = event["episode"] as? JsonObject
                playerManager.setCurrentEpisode(
                    series = series,
                    episode = next?.let {
                        XtreamEpisodeInfo(
                            containerExtension = it["extension"]?.jsonPrimitive?.contentOrNull,
                            episodeNum = it["number"]?.jsonPrimitive?.contentOrNull,
                            id = it["id"]?.jsonPrimitive?.contentOrNull,
                            title = it["title"]?.jsonPrimitive?.contentOrNull,
                        )
                    },
                )
            }
        }
    }

    @OptIn(FlowPreview::class)
    private suspend fun followPhone() {
        combine(
            channelDao.observeAllFavorite().map { list -> list.map { it.id }.toSet() },
            playlistDao.observeAllCounts().map { list ->
                list.associate { it.playlist.url to it.count }
            },
        ) { favourites, playlists -> favourites to playlists }
            .distinctUntilChanged()
            .drop(1)
            .debounce(5.seconds)
            .collect { exporter.export() }
    }

    private companion object {
        val PAGE_LOAD_TIMEOUT: Duration = 15.seconds
        val IDLE_LIMIT: Duration = 10.minutes
        const val EVENT_WAIT_MILLIS = 15_000
    }
}
