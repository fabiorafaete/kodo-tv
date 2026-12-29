package com.m3u.data.nativebridge

/** JNI bridge to `libsmart_iptv_core.so`: local server for the phone's player, sync and casting. */
object SmartIptvNative {
    @Volatile
    private var serverPort: Int = -1

    init {
        System.loadLibrary("smart_iptv_core")
    }

    external fun startLocalServer(preferredPort: Int): Int
    external fun getProxyUrl(originalUrl: String): String
    external fun syncXtreamDeltaToFile(
        baseUrl: String,
        username: String,
        password: String,
        manifestPath: String,
        outputPath: String,
    ): String

    /** Takes a few seconds. @return `[{"name", "location"}]` */
    external fun castFind(localIp: String): String
    external fun castConnect(location: String, localIp: String): Boolean
    external fun castDisconnect()
    external fun castLoad(videoJson: String, fromMillis: Long)

    /** What follows the video known as [after]; nothing when [videoJson] is empty. */
    external fun castSetNext(after: String, videoJson: String)
    external fun castSetPlaying(on: Boolean)
    external fun castSeek(toMillis: Long)
    external fun castSetVolume(volume: Int)

    /** How the TV is and what happened since the last call; empty without a connection. */
    external fun castReport(): String

    fun ensureServerStarted(preferredPort: Int = 8765): Int {
        if (serverPort > 0) return serverPort
        return synchronized(this) {
            if (serverPort > 0) serverPort
            else startLocalServer(preferredPort).also { port ->
                if (port > 0) serverPort = port
            }
        }
    }
}
