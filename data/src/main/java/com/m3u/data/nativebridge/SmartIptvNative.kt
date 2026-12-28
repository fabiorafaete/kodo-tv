package com.m3u.data.nativebridge

/**
 * JNI bridge to `libsmart_iptv_core.so` (Rust engine + local TV server).
 */
object SmartIptvNative {
    @Volatile
    private var serverPort: Int = -1

    init {
        System.loadLibrary("smart_iptv_core")
    }

    external fun parseM3uJson(rawM3u: String): String
    external fun startLocalServer(preferredPort: Int): Int
    external fun getProxyUrl(originalUrl: String): String
    external fun syncXtreamToFile(
        baseUrl: String,
        username: String,
        password: String,
        outputPath: String,
    ): String
    external fun syncXtreamDeltaToFile(
        baseUrl: String,
        username: String,
        password: String,
        manifestPath: String,
        outputPath: String,
    ): String
    external fun updateContinueWatching(entryJson: String): String

    /** Lets TVs holding [code] in, or nobody when it is empty. [sourceToken] is the media source path. */
    external fun setTvAccess(code: String, sourceToken: String, localIp: String)

    /** @return the number of items loaded, or -1. An empty [path] clears the library. */
    external fun loadTvLibrary(path: String): Int

    /** Blocks until something is done on the TV or the time is over. */
    external fun nextTvEvent(timeoutMillis: Int): String?
    external fun tvIdleSeconds(): Int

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
