package com.m3u.smartphone.ui.business.channel

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.PowerManager
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Player
import com.m3u.business.channel.ChannelViewModel
import com.m3u.core.foundation.Contracts
import com.m3u.data.database.model.isSeries
import com.m3u.data.repository.channel.ChannelRepository
import com.m3u.data.repository.playlist.PlaylistRepository
import com.m3u.data.service.MediaCommand
import com.m3u.data.tv.cast.TvCast
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.common.helper.Helper
import com.m3u.smartphone.ui.common.internal.Toolkit
import com.m3u.smartphone.ui.common.tv.sendVolumeButtonsTo
import com.m3u.smartphone.ui.material.components.Background
import com.m3u.smartphone.ui.material.model.LocalHazeState
import dagger.hilt.android.AndroidEntryPoint
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlinx.coroutines.flow.distinctUntilChanged

@AndroidEntryPoint
class PlayerActivity : ComponentActivity() {
    private val viewModel: ChannelViewModel by viewModels()

    private val helper: Helper = Helper(this)

    private val mirror by lazy { MirrorScreen(this, onLost = ::pauseWithoutMirror) }

    companion object {
        private val inPictureInPicture = mutableSetOf<PlayerActivity>()

        /** Whether any player is in a floating window; one may be closing while another opens. */
        val isInPipMode: Boolean get() = inPictureInPicture.isNotEmpty()
    }

    @Inject
    lateinit var tvCast: TvCast

    @Inject
    lateinit var channelRepository: ChannelRepository

    @Inject
    lateinit var playlistRepository: PlaylistRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        sendVolumeButtonsTo(tvCast)
        handleIntent(intent)
        setContent {
            Toolkit(
                helper = helper,
                alwaysUseDarkTheme = true
            ) {
                val hazeState = remember { HazeState() }
                CompositionLocalProvider(LocalHazeState provides hazeState) {
                    Background(
                        color = Color.Black
                    ) {
                        ChannelRoute(
                            viewModel = viewModel,
                            isMirrored = mirror.isShowing,
                            onLeaveMirror = mirror::leave
                        )
                    }
                }
            }
        }
        lifecycleScope.launch {
            combine(viewModel.playerState, viewModel.tv, ::Pair)
                .collect { (state, tv) -> mirror.update(state, isOnTv = tv != null) }
        }
        lifecycleScope.launch {
            combine(viewModel.playerState, viewModel.tv) { state, tv ->
                // Paused, ended or casting: let the phone lock as usual.
                tv == null && (state.isPlaying || state.playState == Player.STATE_BUFFERING)
            }
                .distinctUntilChanged()
                .collect(::keepScreenOn)
        }
        lifecycleScope.launch {
            // It may lock while the video is open, or a shortcut may ask for what is locked.
            combine(channelRepository.contentRule, viewModel.channel, ::Pair).first { (rule, channel) ->
                channel != null && !rule.allows(channel)
            }
            Toast.makeText(this@PlayerActivity, string.feat_parental_blocked, Toast.LENGTH_LONG).show()
            viewModel.destroy()
            finish()
        }
        addOnPictureInPictureModeChangedListener {
            if (it.isInPictureInPictureMode) inPictureInPicture += this else inPictureInPicture -= this
            if (!it.isInPictureInPictureMode && lifecycle.currentState !in arrayOf(
                    Lifecycle.State.RESUMED,
                    Lifecycle.State.STARTED
                )
            ) {
                viewModel.destroy()
            }
        }
    }

    /**
     * On the window, not on a view: a view that already asks for it when it joins the window is not
     * heard, which happens when the video starts loading before the screen is ready.
     */
    private fun keepScreenOn(isWatching: Boolean) {
        if (isWatching) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun playFromShortcuts(channelId: Int) {
        lifecycleScope.launch {
            val channel = channelRepository.get(channelId) ?: return@launch
            val playlist = playlistRepository.get(channel.playlistUrl)
            when {
                // series can not be played from shortcuts
                playlist?.isSeries == true -> {}
                else -> {
                    helper.play(MediaCommand.Common(channel.id))
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        val shortcutChannelId = intent
            .getIntExtra(Contracts.PLAYER_SHORTCUT_CHANNEL_ID, -1)
            .takeIf { it != -1 }
        val recently =
            intent.getBooleanExtra(Contracts.PLAYER_SHORTCUT_CHANNEL_RECENTLY, false)

        shortcutChannelId?.let { playFromShortcuts(it) }
        if (recently) {
            lifecycleScope.launch {
                val channel = channelRepository.getPlayedRecently() ?: return@launch
                playFromShortcuts(channel.id)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        helper.applyConfiguration()
    }

    override fun onStart() {
        super.onStart()
        mirror.start()
    }

    override fun onStop() {
        super.onStop()
        if (!isMirroringWithScreenOff()) mirror.stop()
    }

    override fun onResume() {
        super.onResume()
        viewModel.onScreenVisible(true)
    }

    override fun onPause() {
        super.onPause()
        if (!isInPictureInPictureMode && !isMirroringWithScreenOff()) {
            viewModel.onScreenVisible(false)
        }
    }

    /** Whoever mirrors the phone on a TV and turns its screen off still wants to listen. */
    private fun isMirroringWithScreenOff(): Boolean =
        !getSystemService(PowerManager::class.java).isInteractive && mirror.isConnected

    /** The mirroring ended behind a dark screen: the sound must not move to the phone. */
    private fun pauseWithoutMirror() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !isInPictureInPictureMode) {
            viewModel.onScreenVisible(false)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        inPictureInPicture -= this
        mirror.stop()
        // Plugging in a keyboard, for instance, recreates the screen: the video must go on.
        if (!isChangingConfigurations) viewModel.destroy()
    }
}
