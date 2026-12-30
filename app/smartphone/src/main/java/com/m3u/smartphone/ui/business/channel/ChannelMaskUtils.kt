package com.m3u.smartphone.ui.business.channel

import android.database.ContentObserver
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
import com.m3u.data.service.ERROR_CODE_KEEPS_ENDING
import com.m3u.data.service.ERROR_CODE_PHONE_ONLY
import com.m3u.data.service.ERROR_CODE_TV_NOT_FETCHED
import com.m3u.data.service.ERROR_CODE_TV_NOT_PLAYED
import com.m3u.data.service.ERROR_CODE_TV_UNAVAILABLE
import com.m3u.i18n.R.string
import kotlin.time.Duration

internal object ChannelMaskUtils {
    @Composable
    fun playbackExceptionDisplayText(e: PlaybackException?): String = when (e) {
        null -> ""
        else -> stringResource(playbackExceptionMessage(e), e.errorCode)
    }

    @StringRes
    fun playbackExceptionMessage(e: PlaybackException): Int = when (e.errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
            string.feat_channel_playback_error_network

        ERROR_CODE_KEEPS_ENDING -> string.feat_channel_playback_error_off_air
        ERROR_CODE_TV_UNAVAILABLE -> string.feat_channel_tv_unavailable
        ERROR_CODE_TV_NOT_PLAYED -> string.feat_channel_tv_not_played
        ERROR_CODE_TV_NOT_FETCHED -> string.feat_channel_tv_not_fetched
        ERROR_CODE_PHONE_ONLY -> string.feat_channel_tv_phone_only

        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> {
            val status = (e.cause as? InvalidResponseCodeException)?.responseCode
            if (status == HTTP_BAD_GATEWAY) {
                string.feat_channel_playback_error_silent
            } else {
                string.feat_channel_playback_error_refused
            }
        }

        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ->
            string.feat_channel_playback_error_format

        else -> string.feat_channel_playback_error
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

    /** "1 hour, 28 minutes" in the language of the app; the seconds only when there is nothing else. */
    @Composable
    fun spokenTime(duration: Duration): String {
        val locale = LocalConfiguration.current.locales[0]
        val format = remember(locale) { MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.WIDE) }
        return duration.coerceAtLeast(Duration.ZERO).toComponents { hours, minutes, seconds, _ ->
            val parts = listOfNotNull(
                Measure(hours, MeasureUnit.HOUR).takeIf { hours > 0 },
                Measure(minutes, MeasureUnit.MINUTE).takeIf { minutes > 0 },
            ).ifEmpty { listOf(Measure(seconds, MeasureUnit.SECOND)) }
            format.formatMeasures(*parts.toTypedArray())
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

    /** What the local server says when the provider did not answer or sent nothing. */
    private const val HTTP_BAD_GATEWAY = 502

    private val Int.fixClockUnit: String
        get() = if (this < 10) "0$this"
        else this.toString()
}
