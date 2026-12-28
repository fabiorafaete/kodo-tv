package com.m3u.data.tv.mode

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.m3u.data.Certs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import javax.inject.Inject
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

/**
 * Opens an address on Google TV / Android TV sets using the protocol of Google's own remote app.
 * The TV recognises this phone by its certificate, accepted once by typing the code it shows.
 */
internal class GoogleTvRemote @Inject constructor() {

    /** @param askCode returns what the person read on the TV, or null when they gave up. */
    suspend fun open(
        host: String,
        url: String,
        askCode: suspend () -> String?,
        remotePort: Int = REMOTE_PORT,
        pairingPort: Int = PAIRING_PORT,
    ): TvConnectResult = withContext(Dispatchers.IO) {
        try {
            when (launch(host, remotePort, url)) {
                true -> return@withContext TvConnectResult.OPENED
                false -> Unit
            }
            pair(host, pairingPort, askCode)?.let { return@withContext it }
            if (launch(host, remotePort, url)) TvConnectResult.OPENED else TvConnectResult.DENIED
        } catch (_: IOException) {
            TvConnectResult.UNREACHABLE
        }
    }

    /** @return false when the TV does not know this phone yet. */
    private fun launch(host: String, port: Int, url: String): Boolean {
        try {
            connect(host, port).use { socket ->
                val input = socket.inputStream
                var features = FEATURES
                repeat(MAX_HANDSHAKE_MESSAGES) {
                    val message = ProtoReader(input.readDelimited())
                    when {
                        CONFIGURE in message -> {
                            features = FEATURES and
                                ProtoReader(message.bytes(CONFIGURE)).varint(1)
                            socket.write(
                                proto {
                                    message(CONFIGURE) {
                                        varint(1, features)
                                        message(2) {
                                            varint(3, 1)
                                            string(4, "1")
                                            string(5, "atvremote")
                                            string(6, "1.0.0")
                                        }
                                    }
                                }
                            )
                        }

                        SET_ACTIVE in message -> {
                            socket.write(proto { message(SET_ACTIVE) { varint(1, features) } })
                            socket.write(proto { message(APP_LINK) { string(1, url) } })
                            // Give the TV time to read the command before the connection goes away.
                            Thread.sleep(700)
                            return true
                        }

                        PING in message -> socket.write(
                            proto {
                                message(PONG) {
                                    varint(1, ProtoReader(message.bytes(PING)).varint(1))
                                }
                            }
                        )
                    }
                }
            }
            return false
        } catch (_: SSLException) {
            return false
        } catch (_: EOFException) {
            return false
        }
    }

    /** @return null once paired. */
    private suspend fun pair(
        host: String,
        port: Int,
        askCode: suspend () -> String?,
    ): TvConnectResult? = connect(host, port).use { socket ->
        val input = socket.inputStream
        fun send(content: ProtoWriter.() -> Unit) = socket.write(
            proto {
                varint(1, 2)
                varint(2, STATUS_OK)
                content()
            }
        )
        fun accepted(): Boolean = ProtoReader(input.readDelimited()).varint(2) == STATUS_OK

        send {
            message(10) {
                string(1, "atvremote")
                string(2, "Kodo TV")
            }
        }
        if (!accepted()) return TvConnectResult.DENIED
        send {
            message(20) {
                message(1) {
                    varint(1, HEXADECIMAL)
                    varint(2, CODE_LENGTH)
                }
                varint(3, ROLE_INPUT)
            }
        }
        if (!accepted()) return TvConnectResult.DENIED
        send {
            message(30) {
                message(1) {
                    varint(1, HEXADECIMAL)
                    varint(2, CODE_LENGTH)
                }
                varint(2, ROLE_INPUT)
            }
        }
        if (!accepted()) return TvConnectResult.DENIED

        val code = askCode() ?: return TvConnectResult.DENIED
        val secret = pairingSecret(
            client = clientCertificate().publicKey as RSAPublicKey,
            server = socket.session.peerCertificates.first().publicKey as RSAPublicKey,
            code = code,
        ) ?: return TvConnectResult.WRONG_CODE
        send { message(40) { bytes(1, secret) } }
        if (accepted()) null else TvConnectResult.WRONG_CODE
    }

    private fun connect(host: String, port: Int): SSLSocket {
        clientCertificate()
        val context = SSLContext.getInstance("TLS")
        context.init(arrayOf(ClientKeyManager), arrayOf(Certs.TrustAll), null)
        val plain = Socket()
        try {
            plain.connect(InetSocketAddress(host, port), 5_000)
            val socket = context.socketFactory.createSocket(plain, host, port, true) as SSLSocket
            socket.soTimeout = 15_000
            socket.startHandshake()
            return socket
        } catch (exception: IOException) {
            plain.close()
            throw exception
        }
    }

    private object ClientKeyManager : X509ExtendedKeyManager() {
        override fun chooseClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String = KEY_ALIAS

        override fun getCertificateChain(alias: String?): Array<X509Certificate> =
            arrayOf(clientCertificate())

        override fun getPrivateKey(alias: String?): PrivateKey =
            keyStore().getKey(KEY_ALIAS, null) as PrivateKey

        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) =
            arrayOf(KEY_ALIAS)

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = null
        override fun chooseServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ) = null
    }

    private companion object {
        const val REMOTE_PORT = 6466
        const val PAIRING_PORT = 6467
        const val KEY_ALIAS = "kodo-tv-remote"
        const val MAX_HANDSHAKE_MESSAGES = 12
        const val CONFIGURE = 1
        const val SET_ACTIVE = 2
        const val PING = 8
        const val PONG = 9
        const val APP_LINK = 90
        const val STATUS_OK = 200L
        const val HEXADECIMAL = 3L
        const val CODE_LENGTH = 6L
        const val ROLE_INPUT = 1L

        // ping | key | power | volume | app link
        const val FEATURES = 1L or 2L or 32L or 64L or 512L

        fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

        @Synchronized
        fun clientCertificate(): X509Certificate {
            (keyStore().getCertificate(KEY_ALIAS) as? X509Certificate)?.let { return it }
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").run {
                initialize(
                    KeyGenParameterSpec
                        .Builder(
                            KEY_ALIAS,
                            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_DECRYPT,
                        )
                        .setKeySize(2048)
                        .setCertificateSubject(X500Principal("CN=Kodo TV"))
                        .setDigests(
                            KeyProperties.DIGEST_NONE,
                            KeyProperties.DIGEST_SHA256,
                            KeyProperties.DIGEST_SHA384,
                            KeyProperties.DIGEST_SHA512,
                        )
                        .setSignaturePaddings(
                            KeyProperties.SIGNATURE_PADDING_RSA_PKCS1,
                            KeyProperties.SIGNATURE_PADDING_RSA_PSS,
                        )
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build()
                )
                generateKeyPair()
            }
            return keyStore().getCertificate(KEY_ALIAS) as X509Certificate
        }
    }
}

/**
 * The first byte of the code is a checksum of the rest combined with both certificates, so a typo is
 * caught here and null is returned.
 */
internal fun pairingSecret(
    client: RSAPublicKey,
    server: RSAPublicKey,
    code: String,
): ByteArray? {
    val bytes = code.trim().takeIf { it.length == 6 }
        ?.chunked(2)
        ?.map { it.toIntOrNull(16)?.toByte() ?: return null }
        ?: return null
    val hash = MessageDigest.getInstance("SHA-256").run {
        update(client.modulus.unsigned())
        update(client.publicExponent.unsigned())
        update(server.modulus.unsigned())
        update(server.publicExponent.unsigned())
        update(bytes[1])
        update(bytes[2])
        digest()
    }
    return hash.takeIf { it[0] == bytes[0] }
}

private fun BigInteger.unsigned(): ByteArray = toByteArray().let { bytes ->
    if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
}

private fun SSLSocket.write(message: ByteArray) {
    val framed = ByteArrayOutputStream().apply {
        writeVarint(message.size.toLong())
        write(message)
    }
    outputStream.write(framed.toByteArray())
    outputStream.flush()
}

private fun InputStream.readDelimited(): ByteArray {
    var size = 0
    var shift = 0
    while (true) {
        val next = read()
        if (next < 0) throw EOFException()
        size = size or ((next and 0x7f) shl shift)
        if (next < 0x80) break
        shift += 7
        if (shift > 21) throw IOException("Unexpected message size")
    }
    val bytes = ByteArray(size)
    var read = 0
    while (read < size) {
        val count = read(bytes, read, size - read)
        if (count < 0) throw EOFException()
        read += count
    }
    return bytes
}

// The handful of messages above do not justify a protobuf toolchain in this module.

private fun ByteArrayOutputStream.writeVarint(value: Long) {
    var rest = value
    while (rest and 0x7fL.inv() != 0L) {
        write(((rest and 0x7f) or 0x80).toInt())
        rest = rest ushr 7
    }
    write(rest.toInt())
}

internal class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun varint(field: Int, value: Long) {
        out.writeVarint((field shl 3).toLong())
        out.writeVarint(value)
    }

    fun bytes(field: Int, value: ByteArray) {
        out.writeVarint(((field shl 3) or 2).toLong())
        out.writeVarint(value.size.toLong())
        out.write(value)
    }

    fun string(field: Int, value: String) = bytes(field, value.toByteArray())
    fun message(field: Int, content: ProtoWriter.() -> Unit) = bytes(field, proto(content))
    fun toByteArray(): ByteArray = out.toByteArray()
}

internal fun proto(content: ProtoWriter.() -> Unit): ByteArray =
    ProtoWriter().apply(content).toByteArray()

internal class ProtoReader(data: ByteArray) {
    private val varints = mutableMapOf<Int, Long>()
    private val blocks = mutableMapOf<Int, ByteArray>()

    init {
        var position = 0
        fun next(): Long {
            var value = 0L
            var shift = 0
            while (position < data.size && shift < 64) {
                val byte = data[position++].toLong()
                value = value or ((byte and 0x7f) shl shift)
                if (byte and 0x80 == 0L) return value
                shift += 7
            }
            throw IOException("Truncated message")
        }
        while (position < data.size) {
            val key = next().toInt()
            when (key and 7) {
                0 -> varints[key ushr 3] = next()
                1 -> position += 8
                2 -> {
                    val size = next().toInt()
                    if (size < 0 || size > data.size - position) throw IOException("Truncated message")
                    blocks[key ushr 3] = data.copyOfRange(position, position + size)
                    position += size
                }

                5 -> position += 4
                else -> throw IOException("Unexpected wire type")
            }
        }
    }

    operator fun contains(field: Int): Boolean = field in blocks
    fun varint(field: Int): Long = varints[field] ?: 0L
    fun bytes(field: Int): ByteArray = blocks[field] ?: ByteArray(0)
}
