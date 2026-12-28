package com.m3u.data.tv.mode

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.coroutines.resume

internal class TvDiscovery @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val nsdManager: NsdManager,
) {
    private val http = OkHttpClient.Builder()
        .callTimeout(4, TimeUnit.SECONDS)
        .build()

    /** The phone's own address on the Wi-Fi (or cable), or null when it is not on a local network. */
    fun localAddress(): Inet4Address? {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = manager.activeNetwork ?: return null
        val capabilities = manager.getNetworkCapabilities(network) ?: return null
        val isLocal = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        if (!isLocal) return null
        return manager.getLinkProperties(network)
            ?.linkAddresses
            ?.firstNotNullOfOrNull { it.address as? Inet4Address }
    }

    /** Emits the growing list of TVs for as long as it is collected. */
    fun discover(): Flow<List<TvDevice>> = merge(ssdp(), googleTvs())
        .runningFold(emptyList<TvDevice>()) { found, device -> found.plusTv(device) }
        .flowOn(Dispatchers.IO)

    private fun ssdp(): Flow<TvDevice> = channelFlow {
        val local = localAddress() ?: return@channelFlow
        val described = mutableSetOf<String>()
        DatagramSocket(InetSocketAddress(local, 0)).use { socket ->
            socket.soTimeout = 1_500
            val group = InetAddress.getByName("239.255.255.250")
            val buffer = ByteArray(4096)
            while (isActive) {
                SEARCH_TARGETS.forEach { target ->
                    val request = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n" +
                        "MAN: \"ssdp:discover\"\r\nMX: 1\r\nST: $target\r\n\r\n"
                    val bytes = request.toByteArray()
                    runCatching { socket.send(DatagramPacket(bytes, bytes.size, group, 1900)) }
                }
                while (isActive) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    if (packet.address == local) continue
                    val reply = String(packet.data, 0, packet.length)
                    val location = headerOf(reply, "LOCATION") ?: continue
                    // Only trust descriptions served by the device that answered.
                    val host = runCatching { URI(location).host }.getOrNull()
                    if (host != packet.address.hostAddress || !described.add(location)) continue
                    launch { describe(location, host)?.let { send(it) } }
                }
            }
        }
    }

    private fun describe(location: String, host: String): TvDevice? {
        val xml = runCatching {
            http.newCall(Request.Builder().url(location).build()).execute()
                .use { response -> response.peekBody(MAX_DESCRIPTION_BYTES).string() }
        }.getOrNull() ?: return null
        return describeTv(xml, host)
    }

    private fun googleTvs(): Flow<TvDevice> = flow {
        // Older Androids resolve one service at a time, hence the queue.
        val services = Channel<NsdServiceInfo>(Channel.UNLIMITED)
        callbackFlow {
            val listener = object : NsdManager.DiscoveryListener {
                override fun onServiceFound(info: NsdServiceInfo) {
                    services.trySend(info)
                    trySend(Unit)
                }

                override fun onStartDiscoveryFailed(type: String?, code: Int) {
                    close()
                }

                override fun onStopDiscoveryFailed(type: String?, code: Int) = Unit
                override fun onDiscoveryStarted(type: String?) = Unit
                override fun onDiscoveryStopped(type: String?) = Unit
                override fun onServiceLost(info: NsdServiceInfo) = Unit
            }
            nsdManager.discoverServices(GOOGLE_TV_SERVICE, NsdManager.PROTOCOL_DNS_SD, listener)
            awaitClose { runCatching { nsdManager.stopServiceDiscovery(listener) } }
        }.collect {
            while (currentCoroutineContext().isActive) {
                val info = services.tryReceive().getOrNull() ?: break
                resolve(info)?.let { emit(it) }
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolve(info: NsdServiceInfo): TvDevice? =
        suspendCancellableCoroutine { continuation ->
            nsdManager.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, code: Int) {
                    if (continuation.isActive) continuation.resume(null)
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    val host = (info.host as? Inet4Address)?.hostAddress
                    val device = host?.let { TvDevice(info.serviceName, it, TvKind.GOOGLE_TV) }
                    if (continuation.isActive) continuation.resume(device)
                }
            })
        }

    private companion object {
        const val GOOGLE_TV_SERVICE = "_androidtvremote2._tcp."
        const val MAX_DESCRIPTION_BYTES = 256L * 1024L
        val SEARCH_TARGETS = listOf(
            "urn:schemas-upnp-org:device:MediaRenderer:1",
            "urn:dial-multiscreen-org:service:dial:1",
            "urn:lge-com:service:webos-second-screen:1",
            "urn:panasonic-com:device:p00RemoteController:1",
            "roku:ecp",
        )
    }
}

internal fun headerOf(message: String, name: String): String? = message.lineSequence()
    .firstOrNull { it.startsWith("$name:", ignoreCase = true) }
    ?.substringAfter(':')
    ?.trim()

internal fun describeTv(xml: String, host: String): TvDevice? {
    fun tag(name: String): String = Regex("<$name>(.*?)</$name>", RegexOption.DOT_MATCHES_ALL)
        .find(xml)?.groupValues?.get(1)?.trim().orEmpty()

    val maker = tag("manufacturer")
    val model = tag("modelName") + " " + tag("modelDescription")
    val type = tag("deviceType")
    // Speakers, consoles and routers answer too.
    val isTvLike = "MediaRenderer" in type || "dialreceiver" in type || "tvdevice" in type ||
        "p00RemoteController" in type ||
        "Basic" in type || "roku" in maker.lowercase()
    if (!isTvLike) return null
    val name = tag("friendlyName")
        .replace("&amp;", "&").replace("&quot;", "\"").replace("&apos;", "'")
        .ifEmpty { model.trim() }
        .ifEmpty { return null }
    val kind = when {
        maker.contains("samsung", ignoreCase = true) -> TvKind.SAMSUNG
        maker.startsWith("LG", ignoreCase = true) &&
            (model.contains("TV", ignoreCase = true) || name.contains("webOS", ignoreCase = true)) ->
            TvKind.LG

        "p00RemoteController" in type -> TvKind.PANASONIC
        else -> TvKind.MEDIA_SOURCE
    }
    return TvDevice(name = name, host = host, kind = kind)
}

/** One entry per TV: the same set usually answers through several protocols. */
internal fun List<TvDevice>.plusTv(device: TvDevice): List<TvDevice> {
    val index = indexOfFirst { it.host == device.host }
    return when {
        index < 0 -> this + device
        this[index].kind == TvKind.MEDIA_SOURCE && device.kind != TvKind.MEDIA_SOURCE ->
            toMutableList().also { it[index] = device }

        else -> this
    }
}
