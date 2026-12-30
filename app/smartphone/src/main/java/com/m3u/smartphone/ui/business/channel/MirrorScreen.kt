package com.m3u.smartphone.ui.business.channel

import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.m3u.business.channel.PlayerState

/**
 * While Android mirrors the phone on a TV, gives the TV the video alone instead of a copy of the
 * phone's screen, so that the phone can go dark without taking the picture away.
 */
internal class MirrorScreen(
    private val activity: Activity,
    private val onLost: () -> Unit,
) : DisplayManager.DisplayListener {
    private val displayManager by lazy { activity.getSystemService(DisplayManager::class.java) }
    private var presentation: VideoPresentation? = null
    private var state = PlayerState()
    private var isStarted = false

    /** The person asked for the video back on the phone; valid until the TV is disconnected. */
    private var isRefused = false

    var isShowing by mutableStateOf(false)
        private set

    val isConnected: Boolean get() = display() != null

    fun start() {
        if (!isStarted) {
            isStarted = true
            displayManager.registerDisplayListener(this, Handler(Looper.getMainLooper()))
        }
        refresh()
    }

    fun stop() {
        if (!isStarted) return
        isStarted = false
        displayManager.unregisterDisplayListener(this)
        hide()
    }

    /** @param isOnTv a TV plays the video by itself, so there is no picture to mirror. */
    fun update(state: PlayerState, isOnTv: Boolean) {
        this.state = if (isOnTv) PlayerState() else state
        if (isOnTv) hide()
        refresh()
        presentation?.render(this.state)
    }

    fun leave() {
        isRefused = true
        hide()
    }

    override fun onDisplayAdded(displayId: Int) = refresh()

    override fun onDisplayChanged(displayId: Int) = Unit

    override fun onDisplayRemoved(displayId: Int) {
        val wasShowing = presentation?.display?.displayId == displayId
        if (wasShowing) hide()
        if (!isConnected) isRefused = false
        refresh()
        if (wasShowing && !isShowing) onLost()
    }

    private fun display(): Display? = displayManager
        .getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
        .firstOrNull { it.displayId != activity.window.decorView.display?.displayId }

    private fun refresh() {
        if (!isStarted || isRefused || presentation != null || state.player == null) return
        val display = display() ?: return
        val shown = VideoPresentation(activity, display)
        try {
            shown.show()
        } catch (_: WindowManager.InvalidDisplayException) {
            return // Disconnected in the meantime.
        }
        presentation = shown
        shown.render(state)
        isShowing = true
        MirrorPlaybackService.start(activity)
    }

    private fun hide() {
        val shown = presentation ?: return
        presentation = null
        shown.release()
        shown.dismiss()
        isShowing = false
        MirrorPlaybackService.stop(activity)
    }
}

/** Plain views: this window has no activity behind it to host Compose. */
@OptIn(UnstableApi::class)
private class VideoPresentation(context: Context, display: Display) : Presentation(context, display) {
    private val playerView = PlayerView(this.context).apply { useController = false }
    private val loading = ProgressBar(this.context, null, android.R.attr.progressBarStyleHorizontal).apply {
        isIndeterminate = true
        indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
        visibility = View.GONE
    }
    private val message = TextView(this.context).apply {
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        gravity = Gravity.CENTER
        visibility = View.GONE
    }
    private val showLoading = Runnable { loading.visibility = View.VISIBLE }
    private var isLoading = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val width = resources.displayMetrics.widthPixels
        val match = FrameLayout.LayoutParams.MATCH_PARENT
        val wrap = FrameLayout.LayoutParams.WRAP_CONTENT
        setContentView(
            FrameLayout(context).apply {
                setBackgroundColor(Color.BLACK)
                addView(playerView, FrameLayout.LayoutParams(match, match))
                addView(loading, FrameLayout.LayoutParams(width / 3, wrap, Gravity.CENTER))
                addView(message, FrameLayout.LayoutParams(width * 2 / 3, wrap, Gravity.CENTER))
            }
        )
    }

    fun render(state: PlayerState) {
        // Between two videos the last picture stays; behind an error it would pass for what is on.
        playerView.setKeepContentOnPlayerReset(state.playerError == null)
        playerView.player = state.player
        val error = state.playerError
        message.text = error?.let {
            context.getString(ChannelMaskUtils.playbackExceptionMessage(it), it.errorCode)
        }
        message.visibility = if (error == null) View.GONE else View.VISIBLE
        val loads = error == null && state.playState == Player.STATE_BUFFERING
        if (loads == isLoading) return
        isLoading = loads
        loading.removeCallbacks(showLoading)
        if (loads) loading.postDelayed(showLoading, LOADING_DELAY_MILLIS) else loading.visibility = View.GONE
    }

    fun release() {
        loading.removeCallbacks(showLoading)
        playerView.player = null
    }
}

/** Shorter pauses are over before anyone could notice them. */
internal const val LOADING_DELAY_MILLIS = 700L
