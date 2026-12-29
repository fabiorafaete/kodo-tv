package com.m3u.data.service.internal.spare

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.jdtech.mpv.MPVLib
import kotlin.concurrent.thread

/**
 * libmpv seen as any other player, so that the controls, the mirroring and the watch history work on
 * it as they do on the main one. Everything here runs on the main thread, except what the engine tells.
 *
 * @param reason why the main player gave up; told again when this one cannot open the stream either.
 * @param asksForFocus false only in tests: Android refuses the sound to an app without a screen.
 */
@OptIn(UnstableApi::class)
internal class SparePlayer(
    context: Context,
    private val url: String,
    userAgent: String?,
    startMs: Long,
    playWhenReady: Boolean,
    private val reason: PlaybackException,
    asksForFocus: Boolean = true,
) : SimpleBasePlayer(Looper.getMainLooper()), MPVLib.EventObserver, SurfaceHolder.Callback {
    private val handler = Handler(Looper.getMainLooper())
    private val hold = PlaybackHold(
        context = context,
        handler = handler,
        asksForFocus = asksForFocus,
        onInterrupted = { changePlaying(false) },
        onResumed = { changePlaying(true) },
    )
    private val engine: MPVLib = checkNotNull(MPVLib.create(context)) { "The spare engine did not start" }

    @Volatile
    private var positionMs = startMs
    private var wantsToPlay = playWhenReady
    private var isLoaded = false
    private var isWaiting = true
    private var hasEnded = false
    private var isStopped = false
    private var isReleased = false
    private var hasNewFrame = false
    private var failure: PlaybackException? = null
    private var durationMs = 0L
    private var isSeekable = false
    private var isPartlySeekable = false
    private var width = 0
    private var height = 0
    private var speed = 1f
    private var tracks = Tracks.EMPTY
    private var selection = TrackSelectionParameters.DEFAULT
    private var holder: SurfaceHolder? = null
    private var surface: Surface? = null

    init {
        OPTIONS.forEach { (name, value) -> engine.setOptionString(name, value) }
        if (!userAgent.isNullOrEmpty()) engine.setOptionString("user-agent", userAgent)
        engine.init()
        engine.addObserver(this)
        engine.observeProperty("time-pos", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        engine.observeProperty("duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        engine.observeProperty("seekable", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        engine.observeProperty("partially-seekable", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        engine.observeProperty("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        engine.observeProperty("dwidth", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        engine.observeProperty("dheight", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        engine.observeProperty("track-list/count", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        engine.observeProperty("aid", MPVLib.MpvFormat.MPV_FORMAT_STRING)
        engine.observeProperty("sid", MPVLib.MpvFormat.MPV_FORMAT_STRING)
        load()
    }

    private val isLive: Boolean get() = isLoaded && (!isSeekable || isPartlySeekable || durationMs <= 0L)

    override fun getState(): State {
        val hasLength = isLoaded && !isLive
        val item = MediaItemData.Builder(url)
            .setMediaItem(MediaItem.Builder().setMediaId(url).build())
            .setTracks(tracks)
            .setDurationUs(if (hasLength) Util.msToUs(durationMs) else C.TIME_UNSET)
            .setIsSeekable(hasLength)
            .setIsDynamic(isLive)
            .setLiveConfiguration(MediaItem.LiveConfiguration.UNSET.takeIf { isLive })
            .build()
        val state = State.Builder()
            .setAvailableCommands(COMMANDS)
            .setPlaylist(listOf(item))
            .setCurrentMediaItemIndex(0)
            .setPlaybackState(
                when {
                    failure != null || isStopped -> Player.STATE_IDLE
                    hasEnded -> Player.STATE_ENDED
                    !isLoaded || isWaiting -> Player.STATE_BUFFERING
                    else -> Player.STATE_READY
                }
            )
            .setPlayerError(failure)
            .setPlayWhenReady(wantsToPlay, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackParameters(PlaybackParameters(speed))
            .setTrackSelectionParameters(selection)
            .setVideoSize(if (width > 0 && height > 0) VideoSize(width, height) else VideoSize.UNKNOWN)
            .setNewlyRenderedFirstFrame(hasNewFrame)
            .setSeekBackIncrementMs(SEEK_STEP_MILLIS)
            .setSeekForwardIncrementMs(SEEK_STEP_MILLIS)
            .setContentPositionMs {
                if (hasLength) positionMs.coerceIn(0L, durationMs) else positionMs.coerceAtLeast(0L)
            }
            .build()
        hasNewFrame = false
        return state
    }

    // What the controls ask for

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        wantsToPlay = playWhenReady
        applyPlaying()
        return Futures.immediateVoidFuture()
    }

    /** Asked for on every resume; only a stream that is not open has anything to prepare. */
    override fun handlePrepare(): ListenableFuture<*> {
        if (failure != null || isStopped) load()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: @Player.Command Int,
    ): ListenableFuture<*> {
        this.positionMs = if (positionMs == C.TIME_UNSET) 0L else positionMs
        when {
            failure != null || isStopped -> Unit
            hasEnded || !isLoaded -> load()
            !isLive -> {
                isWaiting = true
                engine.command(arrayOf("seek", seconds(this.positionMs), "absolute"))
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        speed = playbackParameters.speed
        engine.setPropertyDouble("speed", speed.toDouble())
        return Futures.immediateVoidFuture()
    }

    override fun handleSetTrackSelectionParameters(
        trackSelectionParameters: TrackSelectionParameters,
    ): ListenableFuture<*> {
        selection = trackSelectionParameters
        listOf(C.TRACK_TYPE_AUDIO to "aid", C.TRACK_TYPE_TEXT to "sid").forEach { (type, property) ->
            val chosen = trackSelectionParameters.overrides.values
                .firstOrNull { it.type == type && it.trackIndices.isNotEmpty() }
            engine.setPropertyString(
                property,
                when {
                    type in trackSelectionParameters.disabledTrackTypes -> "no"
                    chosen != null -> chosen.mediaTrackGroup.getFormat(0).id ?: "auto"
                    else -> "auto"
                },
            )
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        isStopped = true
        isLoaded = false
        hold.release()
        engine.command(arrayOf("stop"))
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        isReleased = true
        hold.release()
        forgetHolder()
        detach()
        engine.removeObserver(this)
        handler.removeCallbacksAndMessages(null)
        // Closing a connection may take a while; the screen does not wait for it.
        thread(name = "spare-engine-release") { engine.destroy() }
        return Futures.immediateVoidFuture()
    }

    private fun load() {
        failure = null
        hasEnded = false
        isStopped = false
        isLoaded = false
        isWaiting = true
        applyPlaying()
        engine.setPropertyString("start", if (positionMs > 0L) seconds(positionMs) else "none")
        engine.command(arrayOf("loadfile", url, "replace"))
    }

    private fun changePlaying(isPlaying: Boolean) {
        if (isReleased) return
        wantsToPlay = isPlaying
        applyPlaying()
        invalidateState()
    }

    private fun applyPlaying() {
        if (wantsToPlay) wantsToPlay = hold.hold() else hold.pause()
        engine.setPropertyBoolean("pause", !wantsToPlay)
    }

    // The picture

    override fun handleSetVideoOutput(videoOutput: Any): ListenableFuture<*> {
        forgetHolder()
        when (videoOutput) {
            is SurfaceHolder -> follow(videoOutput)
            is SurfaceView -> follow(videoOutput.holder)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleClearVideoOutput(videoOutput: Any?): ListenableFuture<*> {
        val current = holder
        val isAnother = when (videoOutput) {
            is SurfaceView -> videoOutput.holder !== current
            is SurfaceHolder -> videoOutput !== current
            else -> false
        }
        if (!isAnother) {
            forgetHolder()
            detach()
        }
        return Futures.immediateVoidFuture()
    }

    private fun follow(holder: SurfaceHolder) {
        this.holder = holder
        holder.addCallback(this)
        val frame = holder.surfaceFrame
        if (holder.surface?.isValid == true && !frame.isEmpty) {
            attach(holder.surface, frame.width(), frame.height())
        } else {
            detach()
        }
    }

    private fun forgetHolder() {
        holder?.removeCallback(this)
        holder = null
    }

    /** Its size comes next, in [surfaceChanged]. */
    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) =
        attach(holder.surface, width, height)

    override fun surfaceDestroyed(holder: SurfaceHolder) = detach()

    /** Without the size, the engine cannot open the screen and gives up the picture for good. */
    private fun attach(surface: Surface, width: Int, height: Int) {
        engine.setPropertyString("android-surface-size", "${width}x$height")
        if (this.surface === surface) return
        detach()
        this.surface = surface
        engine.attachSurface(surface)
        engine.setPropertyString("force-window", "yes")
        engine.setPropertyString("vo", "gpu")
        // A screen opened later, such as the TV's while mirroring, waits for a first picture of its own.
        if (isLoaded) showFrame()
    }

    private fun detach() {
        if (surface == null) return
        surface = null
        engine.setPropertyString("vo", "null")
        engine.setPropertyString("force-window", "no")
        engine.detachSurface()
    }

    private fun showFrame() {
        handler.post {
            if (isReleased) return@post
            hasNewFrame = true
            invalidateState()
        }
    }

    // What the engine tells, from a thread of its own

    private fun update(change: () -> Unit) {
        handler.post {
            if (isReleased) return@post
            change()
            invalidateState()
        }
    }

    override fun event(eventId: Int) {
        when (eventId) {
            MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> update {
                isLoaded = true
                readTracks()
            }

            MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> update {
                isWaiting = false
                hasNewFrame = true
            }
        }
    }

    override fun eventEndFile(reason: Int, error: Int) {
        when (reason) {
            MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_EOF -> update {
                hasEnded = true
                hold.pause()
            }

            MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_ERROR -> update {
                hold.pause()
                // What was playing and dropped is a matter of the network, and may be tried again.
                failure = if (isLoaded) {
                    PlaybackException(
                        "The spare engine lost the stream ($error)",
                        null,
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    )
                } else {
                    this.reason
                }
                isLoaded = false
            }
        }
    }

    override fun eventProperty(property: String, value: Double) {
        when (property) {
            "time-pos" -> positionMs = (value * 1000).toLong()
            "duration" -> update { durationMs = (value * 1000).toLong() }
        }
    }

    override fun eventProperty(property: String, value: Boolean) = update {
        when (property) {
            "seekable" -> isSeekable = value
            "partially-seekable" -> isPartlySeekable = value
            "paused-for-cache" -> isWaiting = value
        }
    }

    override fun eventProperty(property: String, value: Long) = update {
        when (property) {
            "dwidth" -> width = value.toInt()
            "dheight" -> height = value.toInt()
            "track-list/count" -> readTracks()
        }
    }

    override fun eventProperty(property: String, value: String) = update { readTracks() }

    private fun readTracks() {
        val count = engine.getPropertyInt("track-list/count") ?: 0
        tracks = Tracks(
            (0 until count).mapNotNull { index ->
                val id = engine.getPropertyInt("track-list/$index/id") ?: return@mapNotNull null
                val mimeType = when (engine.getPropertyString("track-list/$index/type")) {
                    "video" -> MimeTypes.VIDEO_UNKNOWN
                    "audio" -> MimeTypes.AUDIO_UNKNOWN
                    "sub" -> MimeTypes.TEXT_UNKNOWN
                    else -> return@mapNotNull null
                }
                val format = Format.Builder()
                    .setId("$id")
                    .setSampleMimeType(mimeType)
                    .setLanguage(engine.getPropertyString("track-list/$index/lang"))
                    .setLabel(engine.getPropertyString("track-list/$index/title"))
                    .setCodecs(engine.getPropertyString("track-list/$index/codec"))
                    .build()
                Tracks.Group(
                    TrackGroup("$mimeType:$id", format),
                    false,
                    intArrayOf(C.FORMAT_HANDLED),
                    booleanArrayOf(engine.getPropertyBoolean("track-list/$index/selected") == true),
                )
            }
        )
    }

    private fun seconds(millis: Long): String = "${millis / 1000}.${"${millis % 1000}".padStart(3, '0')}"

    private companion object {
        const val SEEK_STEP_MILLIS = 10_000L

        val OPTIONS = listOf(
            "config" to "no",
            "load-scripts" to "no",
            "ytdl" to "no",
            "input-default-bindings" to "no",
            "save-position-on-quit" to "no",
            "idle" to "yes",
            "force-window" to "no",
            // Until there is a screen: without one, the engine would give up the picture for good.
            "vo" to "null",
            "gpu-context" to "android",
            "opengl-es" to "yes",
            // Copying is slower than drawing straight from the chip, but works with every one of them.
            "hwdec" to "mediacodec-copy",
            "ao" to "audiotrack,opensles",
            // The screen already has the shape of the video.
            "keepaspect" to "no",
            "network-timeout" to "15",
            "cache" to "yes",
            "demuxer-max-bytes" to "32MiB",
            "demuxer-max-back-bytes" to "16MiB",
            "sub-fonts-dir" to "/system/fonts",
            "sub-font" to "Roboto",
        )

        val COMMANDS: Player.Commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_PREPARE,
                Player.COMMAND_STOP,
                Player.COMMAND_RELEASE,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
                Player.COMMAND_SEEK_BACK,
                Player.COMMAND_SEEK_FORWARD,
                Player.COMMAND_SET_SPEED_AND_PITCH,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_TRACKS,
                Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS,
                Player.COMMAND_SET_VIDEO_SURFACE,
            )
            .build()
    }
}
