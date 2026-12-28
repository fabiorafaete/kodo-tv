package com.m3u.data.update

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppUpdateManifestTest {
    private val ours = newKey()
    private val publicKey = Base64.getEncoder().encodeToString(ours.public.encoded)

    @Test
    fun `accepts what we signed`() {
        val content = manifest("kodo-tv-2.0.0.apk")
        assertEquals("2.0.0", verify(content, sign(content, ours))?.versionName)
    }

    @Test
    fun `refuses another key, changed content and garbage`() {
        val content = manifest("kodo-tv-2.0.0.apk")
        assertNull(verify(content, sign(content, newKey())))
        assertNull(verify(manifest("other.apk"), sign(content, ours)))
        assertNull(verify(content, byteArrayOf(1, 2, 3)))
    }

    @Test
    fun `refuses a file outside the release`() {
        val content = manifest("../../evil.apk")
        assertNull(verify(content, sign(content, ours)))
    }

    private fun verify(content: ByteArray, signature: ByteArray) =
        AppUpdateManifest.verified(content, signature, publicKey)

    private fun manifest(file: String) =
        """{"versionCode":200,"versionName":"2.0.0","file":"$file","size":10,"sha256":"00"}"""
            .encodeToByteArray()

    private fun sign(content: ByteArray, key: KeyPair) =
        Signature.getInstance("SHA256withECDSA").run {
            initSign(key.private)
            update(content)
            sign()
        }

    private fun newKey(): KeyPair = KeyPairGenerator.getInstance("EC")
        .apply { initialize(ECGenParameterSpec("secp256r1")) }
        .generateKeyPair()
}
