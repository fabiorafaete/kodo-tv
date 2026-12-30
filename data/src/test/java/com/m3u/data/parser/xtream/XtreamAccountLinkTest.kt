package com.m3u.data.parser.xtream

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
    fun `reads the address the app copies for an account`() {
        val copied = XtreamInput.encodeToPlaylistUrl(XtreamInput("http://tv.example.com:8080", "user", "p&ss", "live"))
        assertEquals(XtreamInput("http://tv.example.com:8080", "user", "p&ss"), copied.toXtreamAccountOrNull())
        assertTrue(copied.isXtreamApiLink())
        assertFalse("http://tv.example.com/get.php?username=u&password=p".isXtreamApiLink())
        assertFalse("content://files/list.m3u".isXtreamApiLink())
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

    private fun accountOf(vararg urls: String) = XtreamAccountFinder().apply { urls.forEach(::see) }.account

    @Test
    fun `finds the account of a playlist written by a panel`() {
        assertEquals(
            XtreamInput("http://tv.example.com:8080", "user", "p@ss"),
            accountOf(
                "http://tv.example.com:8080/user/p%40ss/293",
                "http://tv.example.com:8080/live/user/p%40ss/294.ts",
                "http://tv.example.com:8080/movie/user/p%40ss/456639.mp4",
                "http://tv.example.com:8080/series/user/p%40ss/456638.mkv",
            ),
        )
        assertEquals("http://h.example", accountOf("http://h.example:80/series/u/p/1.mp4")?.basicUrl)
    }

    @Test
    fun `other playlists have no account`() {
        val film = "http://h.example/movie/u/p/1.mp4"
        assertNull(accountOf())
        assertNull(accountOf("http://h.example/u/p/1", "http://h.example/u/p/2"), "nothing to tell apart")
        assertNull(accountOf(film, "http://other.example/movie/u/p/1.mp4"), "two servers")
        assertNull(accountOf(film, "http://h.example/movie/other/p/1.mp4"), "two accounts")
        assertNull(accountOf("https://cdn.example/news/index.m3u8", film), "a list put together by hand")
        assertNull(accountOf(film, "http://h.example/movie/u/p/extra/1.mp4"))
        assertNull(accountOf("rtmp://h.example/movie/u/p/1"))
    }

    @Test
    fun `an https link has a plain http version`() {
        assertEquals("http://h.example/get.php?a=1", "https://h.example/get.php?a=1".toPlainHttpOrNull())
        assertNull("http://h.example/get.php".toPlainHttpOrNull())
    }
}
