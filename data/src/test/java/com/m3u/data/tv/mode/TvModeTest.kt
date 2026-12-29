package com.m3u.data.tv.mode

import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Playlist
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TvModeTest {
    private fun description(maker: String, model: String, name: String) =
        "<root><device><deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>" +
            "<friendlyName>$name</friendlyName><manufacturer>$maker</manufacturer>" +
            "<modelName>$model</modelName></device></root>"

    @Test
    fun `recognises brands`() {
        fun kind(maker: String, model: String) =
            describeTv(description(maker, model, "Sala"), "10.0.0.2")?.kind
        assertEquals(TvKind.SAMSUNG, kind("Samsung Electronics", "UN50AU7700"))
        assertEquals(TvKind.LG, kind("LG Electronics", "LG Smart TV"))
        assertEquals(TvKind.MEDIA_SOURCE, kind("Hisense", "VIDAA"))
        assertNull(describeTv("<deviceType>InternetGatewayDevice</deviceType>", "10.0.0.1"))
    }

    @Test
    fun `keeps one entry per TV with its best way in`() {
        val generic = TvDevice("TCL", "10.0.0.2", TvKind.MEDIA_SOURCE)
        val google = TvDevice("Sala", "10.0.0.2", TvKind.GOOGLE_TV)
        assertEquals(listOf(google), emptyList<TvDevice>().plusTv(generic).plusTv(google))
        assertEquals(listOf(google), emptyList<TvDevice>().plusTv(google).plusTv(generic))
    }

    @Test
    fun `protocol messages survive a round trip`() {
        val message = ProtoReader(
            proto {
                varint(2, 200)
                message(90) { string(1, "http://10.0.0.3:8080/482913") }
            }
        )
        assertEquals(200L, message.varint(2))
        assertTrue(90 in message)
        val address = ProtoReader(message.bytes(90)).bytes(1).decodeToString()
        assertEquals("http://10.0.0.3:8080/482913", address)
        assertContentEquals(byteArrayOf(0x10, 0xC8.toByte(), 0x01), proto { varint(2, 200) })
    }

    @Test
    fun `pairing code is checked before it is sent`() {
        fun key() = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
            .generateKeyPair().public as RSAPublicKey
        val client = key()
        val server = key()
        fun hex(value: BigInteger) = value.toByteArray().dropWhile { it == 0.toByte() }
        val hash = MessageDigest.getInstance("SHA-256").digest(
            (hex(client.modulus) + hex(client.publicExponent) + hex(server.modulus) +
                hex(server.publicExponent) + listOf(0x12.toByte(), 0xAB.toByte())).toByteArray()
        )
        val check = "%02X".format(hash[0])
        assertContentEquals(hash, assertNotNull(pairingSecret(client, server, check + "12AB")))
        val wrong = "%02X".format(hash[0].toInt() xor 1 and 0xff)
        assertNull(pairingSecret(client, server, wrong + "12AB"))
        assertNull(pairingSecret(client, server, "12"))
    }

    @Test
    fun `exports only what a TV can play`() {
        val playlist = Playlist(title = "Lista", url = "http://lista", userAgent = "Padrao")
        val channel = Channel(
            url = "http://servidor/1.m3u8|user-agent=Meu",
            category = "Not\ticias",
            title = "Canal",
            playlistUrl = "http://lista",
            id = 7,
        )
        assertEquals(
            "I\tlive\tc7\t0\t0\tNot icias\tCanal\t\thttp://servidor/1.m3u8\tMeu",
            tvLibraryLine(channel, playlist, 0L),
        )
        val movie = tvLibraryLine(channel.copy(url = "https://servidor/f.MKV?x=1"), playlist, 5L)
        assertTrue(assertNotNull(movie).startsWith("I\tmovie\tc7\t0\t5\t"))
        assertNull(tvLibraryLine(channel.copy(url = "rtmp://servidor/1"), playlist, 0L))
        assertNull(
            tvLibraryLine(channel, playlist.copy(hiddenCategories = listOf("Not\ticias")), 0L)
        )
    }

    @Test
    fun `dark accents become readable`() {
        assertEquals(0xFFFFFF, readableAccent(0xFFFFFFFF.toInt()))
        val accent = readableAccent(0xFF000040.toInt())
        assertTrue((accent shr 8 and 0xff) > 100)
    }

    @Test
    fun `types the address the way a Samsung TV reads it`() {
        assertEquals(
            """{"method":"ms.remote.control","params":{"Cmd":"aHR0cDovLzEwLjAuMC4zOjg3NjUvNDgyOTEz",""" +
                """"DataOfCmd":"base64","TypeOfRemote":"SendInputString"}}""",
            samsungText("http://10.0.0.3:8765/482913"),
        )
        assertTrue("SendInputEnd" in samsungTextEnd())
    }
}
