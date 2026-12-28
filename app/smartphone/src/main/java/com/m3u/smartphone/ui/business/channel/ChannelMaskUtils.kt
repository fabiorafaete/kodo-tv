package com.m3u.smartphone.ui.business.channel

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import com.m3u.i18n.R.string
import kotlin.time.Duration

internal object ChannelMaskUtils {
    @Composable
    fun playbackExceptionDisplayText(e: PlaybackException?): String = when (e) {
        null -> ""
        else -> stringResource(string.feat_channel_playback_error, e.errorCode)
    }

    @Composable
    fun playStateDisplayText(@Player.State state: Int): String = when (state) {
        Player.STATE_IDLE -> string.feat_channel_playback_state_idle
        Player.STATE_BUFFERING -> string.feat_channel_playback_state_buffering
        Player.STATE_READY -> null
        Player.STATE_ENDED -> string.feat_channel_playback_state_ended
        else -> null
    }
        ?.let { stringResource(it) }
        .orEmpty()

    @Composable
    fun timeunitDisplayTest(duration: Duration): String =
        duration.toComponents { hours, minutes, seconds, _ ->
            buildString {
                if (hours > 0) append("$hours:")
                append("${minutes.fixClockUnit}:")
                append(seconds.fixClockUnit)
            }
        }

    val IsAutoRotatingEnabled: State<Boolean>
        @Composable get() {
            val context = LocalContext.current
            val contentResolver = context.contentResolver
            val initialValue = try {
                Settings.System.getInt(
                    contentResolver,
                    Settings.System.ACCELEROMETER_ROTATION
                ) == 1
            } catch (_: Settings.SettingNotFoundException) {
                false
            }
            return produceState(initialValue) {
                val uri = Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION)
                val handler = Handler(Looper.getMainLooper())
                val observer = object : ContentObserver(handler) {
                    override fun onChange(selfChange: Boolean) {
                        super.onChange(selfChange)
                        value = try {
                            Settings.System.getInt(
                                contentResolver,
                                Settings.System.ACCELEROMETER_ROTATION
                            ) == 1
                        } catch (_: Settings.SettingNotFoundException) {
                            false
                        }
                    }
                }
                contentResolver.registerContentObserver(
                    uri,
                    true,
                    observer
                )
                awaitDispose {
                    contentResolver.unregisterContentObserver(observer)
                }
            }
        }

    private val Int.fixClockUnit: String
        get() = if (this < 10) "0$this"
        else this.toString()
}
