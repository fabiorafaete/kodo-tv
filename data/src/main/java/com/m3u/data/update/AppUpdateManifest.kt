package com.m3u.data.update

import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What a release says about itself. Published as `update.json`, next to its signature. */
@Serializable
data class AppUpdateManifest(
    val versionCode: Long,
    val versionName: String,
    /** Name of the APK, in the same place as the manifest. */
    val file: String,
    val size: Long,
    val sha256: String,
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val fileName = Regex("[A-Za-z0-9._-]+\\.apk")

        /** Returns null unless [content] was signed by the owner of [publicKey] (Base64, X.509). */
        fun verified(
            content: ByteArray,
            signature: ByteArray,
            publicKey: String,
        ): AppUpdateManifest? = runCatching {
            val key = KeyFactory.getInstance("EC")
                .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicKey)))
            val valid = Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(content)
                verify(signature)
            }
            if (!valid) return null
            json.decodeFromString<AppUpdateManifest>(content.decodeToString())
                .takeIf { fileName.matches(it.file) && it.size > 0 }
        }.getOrNull()
    }
}
