package com.m3u.data.parser.xtream

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class XtreamAccountLinkTest {
    @Test
    fun `reads the account of a panel link`() {
        assertEquals(
            XtreamInput("http://tv.example.com", "user", "p&ss"),
            "http://tv.example.com/get.php?username=user&password=p%26ss&type=m3u_plus&output=mpegts"
                .toXtreamAccountOrNull(),
        )
        assertEquals(
            "https://tv.example.com:8443",
            " https://tv.example.com:8443/get.php?username=u&password=p ".toXtreamAccountOrNull()?.basicUrl,
        )
    }

    @Test
    fun `leaves other links alone`() {
        listOf(
            "http://tv.example.com/list.m3u?username=u&password=p",
            "http://tv.example.com/get.php?username=u",
            "http://tv.example.com/get.php?username=&password=p",
            "content://files/list.m3u",
            "",
        ).forEach { assertNull(it.toXtreamAccountOrNull(), it) }
    }

    @Test
    fun `keeps only the server of an address`() {
        assertEquals("http://tv.example.com", "http://tv.example.com:80/".toXtreamServer())
        assertEquals("http://tv.example.com:8080", "http://tv.example.com:8080/get.php?username=u".toXtreamServer())
        assertEquals("not an address", "not an address".toXtreamServer())
    }

    @Test
    fun `an https link has a plain http version`() {
        assertEquals("http://h.example/get.php?a=1", "https://h.example/get.php?a=1".toPlainHttpOrNull())
        assertNull("http://h.example/get.php".toPlainHttpOrNull())
    }
}
