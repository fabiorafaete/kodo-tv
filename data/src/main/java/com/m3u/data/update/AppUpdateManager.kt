package com.m3u.data.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller.SessionParams
import com.m3u.data.BuildConfig
import com.m3u.data.api.ProviderOkhttpClient
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber

sealed interface AppUpdateState {
    data object None : AppUpdateState
    data class Available(val versionName: String) : AppUpdateState
    data class Downloading(val versionName: String, val progress: Float) : AppUpdateState
    data class Ready(val versionName: String) : AppUpdateState
    data class Failed(val versionName: String) : AppUpdateState
}

/**
 * Looks for a newer release, downloads it and hands it to Android, which asks the person to confirm
 * and refuses an APK signed by somebody else.
 */
@Singleton
class AppUpdateManager @Inject constructor(
    @ApplicationContext private val context: Context,
    // The other client accepts any certificate, which suits IPTV servers but not this.
    @ProviderOkhttpClient private val client: OkHttpClient,
) {
    private val timber = Timber.tag("AppUpdateManager")
    private val directory = File(context.cacheDir, "update")
    private var manifest: AppUpdateManifest? = null
    private var apk: File? = null

    private val _state = MutableStateFlow<AppUpdateState>(AppUpdateState.None)
    val state: StateFlow<AppUpdateState> = _state.asStateFlow()

    /** Only official builds know where to look. */
    val isEnabled: Boolean
        get() = BuildConfig.UPDATE_URL.isNotBlank() && BuildConfig.UPDATE_PUBLIC_KEY.isNotBlank()

    /** Returns whether there is something newer, or null when it could not be checked. */
    suspend fun check(): Boolean? = withContext(Dispatchers.IO) {
        if (!isEnabled) return@withContext null
        if (_state.value is AppUpdateState.Downloading) return@withContext true
        try {
            val found = AppUpdateManifest.verified(
                content = small(MANIFEST),
                signature = small("$MANIFEST.sig"),
                publicKey = BuildConfig.UPDATE_PUBLIC_KEY,
            ) ?: throw IOException("The update is not signed by us")
            if (found.versionCode <= installedVersionCode()) {
                directory.deleteRecursively()
                return@withContext false
            }
            manifest = found
            _state.value = AppUpdateState.Available(found.versionName)
            true
        } catch (e: IOException) {
            timber.w("Could not check for updates: ${e.message}")
            null
        }
    }

    suspend fun download() = withContext(Dispatchers.IO) {
        val target = manifest ?: return@withContext
        _state.value = AppUpdateState.Downloading(target.versionName, 0f)
        val file = File(directory, target.file)
        try {
            directory.deleteRecursively()
            directory.mkdirs()
            val digest = MessageDigest.getInstance("SHA-256")
            get(target.file).use { response ->
                val input = response.body.byteStream()
                file.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    var shown = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > target.size) throw IOException("Larger than announced")
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                        val percent = total * 100 / target.size
                        if (percent != shown) {
                            shown = percent
                            _state.value =
                                AppUpdateState.Downloading(target.versionName, percent / 100f)
                        }
                    }
                }
            }
            val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
            if (!sha256.equals(target.sha256, ignoreCase = true)) {
                throw IOException("The file is damaged")
            }
            apk = file
            _state.value = AppUpdateState.Ready(target.versionName)
            install()
        } catch (e: CancellationException) {
            directory.deleteRecursively()
            _state.value = AppUpdateState.Available(target.versionName)
            throw e
        } catch (e: IOException) {
            timber.w("Could not download the update: ${e.message}")
            directory.deleteRecursively()
            _state.value = AppUpdateState.Failed(target.versionName)
        }
    }

    suspend fun install() = withContext(Dispatchers.IO) {
        val target = manifest ?: return@withContext
        val file = apk ?: return@withContext
        try {
            // A session goes straight to the system installer; opening the file would offer any app
            // that says it handles APKs.
            val installer = context.packageManager.packageInstaller
            val parameters = SessionParams(SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setSize(file.length())
            }
            val id = installer.createSession(parameters)
            installer.openSession(id).use { session ->
                session.openWrite("update", 0, file.length()).use { output ->
                    file.inputStream().use { it.copyTo(output) }
                    session.fsync(output)
                }
                val result = PendingIntent.getBroadcast(
                    context,
                    id,
                    Intent(context, AppUpdateReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(result.intentSender)
            }
        } catch (e: IOException) {
            timber.w("Could not hand over the update: ${e.message}")
            _state.value = AppUpdateState.Failed(target.versionName)
        }
    }

    internal fun onInstallFailed() {
        manifest?.let { _state.value = AppUpdateState.Failed(it.versionName) }
    }

    /** Hides the update until the app is opened again. */
    fun dismiss() {
        _state.value = AppUpdateState.None
    }

    private fun small(name: String): ByteArray = get(name).use { response ->
        val source = response.body.source()
        if (source.request(MAX_MANIFEST_BYTES + 1)) throw IOException("$name is too large")
        source.readByteArray()
    }

    private fun get(name: String): Response {
        val request = Request.Builder().url("${BuildConfig.UPDATE_URL}/$name").build()
        val response = client.newCall(request).execute()
        if (!response.isSuccessful) {
            response.close()
            throw IOException("HTTP ${response.code}")
        }
        return response
    }

    private fun installedVersionCode(): Long =
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode

    private companion object {
        const val MANIFEST = "update.json"
        const val MAX_MANIFEST_BYTES = 64L * 1024
    }
}
