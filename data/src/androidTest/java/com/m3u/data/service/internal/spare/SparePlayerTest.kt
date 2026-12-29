package com.m3u.data.service.internal.spare

import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.SurfaceHolder
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.m3u.data.service.internal.Codecs
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/** A place to draw that nobody sees, so that the phone may stay locked. */
private class FakeScreen(private val width: Int, private val height: Int) : SurfaceHolder {
    private val texture = SurfaceTexture(false).apply { setDefaultBufferSize(width, height) }
    private val surface = Surface(texture)

    fun release() {
        surface.release()
        texture.release()
    }

    override fun getSurface(): Surface = surface
    override fun getSurfaceFrame(): Rect = Rect(0, 0, width, height)
    override fun isCreating(): Boolean = false
    override fun addCallback(callback: SurfaceHolder.Callback) = Unit
    override fun removeCallback(callback: SurfaceHolder.Callback) = Unit
    override fun setFixedSize(width: Int, height: Int) = Unit
    override fun setSizeFromLayout() = Unit
    override fun setFormat(format: Int) = Unit
    override fun setKeepScreenOn(screenOn: Boolean) = Unit
    override fun lockCanvas(): Canvas? = null
    override fun lockCanvas(dirty: Rect?): Canvas? = null
    override fun unlockCanvasAndPost(canvas: Canvas) = Unit
    @Deprecated("Deprecated in Java")
    override fun setType(type: Int) = Unit
}

/** Plays, over HTTP, a silent WMV: a format the main player does not know. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class SparePlayerTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val video = instrumentation.context.assets.open("spare-engine.wmv").use { it.readBytes() }
    private val userAgents = CopyOnWriteArrayList<String?>()
    private val server = MockWebServer()
    private val reason = PlaybackException("main", null, PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)
    private val screen = FakeScreen(320, 180)
    private var player: Player? = null

    @Volatile
    private var hasFrame = false

    @Before
    fun start() {
        assumeTrue(SpareEnginePolicy.isInstalled)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                userAgents += request.headers["User-Agent"]
                if (request.url.encodedPath != "/video") return MockResponse(code = 404)
                val from = request.headers["Range"]?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull()
                val body = Buffer().write(video, from ?: 0, video.size - (from ?: 0))
                val response = MockResponse.Builder().setHeader("Accept-Ranges", "bytes").body(body)
                if (from != null) {
                    response.code(206).setHeader("Content-Range", "bytes $from-${video.size - 1}/${video.size}")
                }
                return response.build()
            }
        }
        server.start()
    }

    @After
    fun stop() {
        onMain { player?.release() }
        screen.release()
        server.close()
    }

    @Test
    fun theMainPlayerGivesUpOnIt() {
        onMain {
            player = ExoPlayer.Builder(context, Codecs.createRenderersFactory(context)).build().apply {
                setMediaItem(MediaItem.fromUri(server.url("/video").toString()))
                prepare()
            }
        }
        waitFor("an error") { it.playerError != null }
        assertTrue(SpareEnginePolicy.canHelpWith(onMain { player!!.playerError!!.errorCode }))
    }

    @Test
    fun playsPausesSeeksAndEnds() {
        // The decoders of the main player, already loaded, must not get in the way.
        assertTrue(FfmpegLibrary.isAvailable())
        open("/video")
        waitFor("the picture") { it.playbackState == Player.STATE_READY && it.currentPosition > 500 && hasFrame }
        onMain {
            assertEquals(320, player!!.videoSize.width)
            assertEquals(180, player!!.videoSize.height)
            assertEquals(6_000.0, player!!.duration.toDouble(), 300.0)
            assertEquals(2, player!!.currentTracks.groups.size)
            player!!.pause()
        }
        assertEquals(listOf("kodo-test"), userAgents.distinct())

        Thread.sleep(300)
        val paused = onMain { player!!.currentPosition }
        Thread.sleep(700)
        assertEquals(paused.toDouble(), onMain { player!!.currentPosition }.toDouble(), 100.0)

        onMain {
            player!!.seekTo(4_000)
            player!!.play()
        }
        waitFor("the new place") { it.playbackState == Player.STATE_READY && it.currentPosition > 4_200 }
        waitFor("the end") { it.playbackState == Player.STATE_ENDED }
    }

    @Test
    fun startsFromWhereTheMainPlayerStopped() {
        open("/video", startMs = 3_000)
        waitFor("the picture") { it.playbackState == Player.STATE_READY && hasFrame }
        assertTrue(onMain { player!!.currentPosition } >= 2_500)
    }

    @Test
    fun keepsPlayingWhenTheScreenChanges() {
        open("/video")
        waitFor("the picture") { it.currentPosition > 500 && hasFrame }
        val other = FakeScreen(640, 360)
        hasFrame = false
        onMain { player!!.setVideoSurfaceHolder(other) }
        waitFor("the picture on the other screen") { hasFrame && it.isPlaying && it.currentPosition > 1_500 }
        onMain { player!!.clearVideoSurface() }
        other.release()
        val before = onMain { player!!.currentPosition }
        waitFor("the sound alone") { it.currentPosition > before + 500 }
    }

    @Test
    fun repeatsTheFirstReasonWhenItCannotOpenEither() {
        open("/missing")
        waitFor("an error") { it.playerError != null }
        assertSame(reason, onMain { player!!.playerError })
    }

    private fun open(path: String, startMs: Long = 0L) = onMain {
        player = SparePlayer(context, server.url(path).toString(), "kodo-test", startMs, true, reason, asksForFocus = false).apply {
            addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    hasFrame = true
                }
            })
            setVideoSurfaceHolder(screen)
        }
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun waitFor(what: String, isTrue: (Player) -> Boolean) {
        val limit = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < limit) {
            if (onMain { isTrue(player!!) }) return
            Thread.sleep(50)
        }
        val seen = onMain { "${player!!.playbackState} at ${player!!.currentPosition}, ${player!!.playerError}" }
        throw AssertionError("Waited in vain for $what: $seen")
    }
}
