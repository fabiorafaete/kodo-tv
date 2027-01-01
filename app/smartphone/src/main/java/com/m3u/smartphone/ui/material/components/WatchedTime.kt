package com.m3u.smartphone.ui.material.components

import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import com.m3u.data.service.WatchProgress
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.business.channel.ChannelMaskUtils
import com.m3u.smartphone.ui.business.channel.PlaybackProgress
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private val WatchProgress.isMeasured: Boolean get() = finished || duration > 0L

@Composable
internal fun WatchedText(
    progress: WatchProgress,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
) {
    val position = progress.position.coerceAtLeast(0L).milliseconds
    val percent = PlaybackProgress.wholePercent(progress.position, progress.duration)
    val shown = when {
        progress.finished -> stringResource(string.ui_watched)
        progress.duration > 0L -> stringResource(
            string.ui_watched_time,
            ChannelMaskUtils.timeunitDisplayTest(position),
            ChannelMaskUtils.timeunitDisplayTest(progress.duration.milliseconds),
            percent
        )

        else -> ChannelMaskUtils.timeunitDisplayTest(position)
    }
    val spoken = spokenProgress(progress)
    Text(
        text = shown,
        style = style,
        maxLines = 1,
        modifier = modifier.clearAndSetSemantics { contentDescription = spoken }
    )
}

/** What [WatchedText] says to screen readers. */
@Composable
internal fun spokenProgress(progress: WatchProgress): String {
    val position = progress.position.coerceAtLeast(0L).milliseconds
    return when {
        progress.finished -> stringResource(string.ui_watched)
        progress.duration > 0L -> stringResource(
            string.feat_channel_cd_progress_state,
            spokenTime(position),
            spokenTime(progress.duration.milliseconds),
            PlaybackProgress.wholePercent(progress.position, progress.duration)
        )

        else -> spokenTime(position)
    }
}

/** Only for the eyes: [WatchedText] says the same. Nothing while the duration is not known. */
@Composable
internal fun WatchedBar(progress: WatchProgress, modifier: Modifier = Modifier) {
    if (!progress.isMeasured) return
    val fraction = if (progress.finished) 1f
    else PlaybackProgress.percent(progress.position.toFloat(), progress.duration) / 100f
    LinearProgressIndicator(
        progress = { fraction },
        drawStopIndicator = {},
        modifier = modifier.clearAndSetSemantics {}
    )
}

/** "1 hour, 28 minutes" in the language of the app; the seconds only when there is nothing else. */
@Composable
internal fun spokenTime(
    duration: Duration,
    width: MeasureFormat.FormatWidth = MeasureFormat.FormatWidth.WIDE,
): String {
    val locale = LocalConfiguration.current.locales[0]
    val format = remember(locale, width) { MeasureFormat.getInstance(locale, width) }
    return duration.coerceAtLeast(Duration.ZERO).toComponents { hours, minutes, seconds, _ ->
        val parts = listOfNotNull(
            Measure(hours, MeasureUnit.HOUR).takeIf { hours > 0 },
            Measure(minutes, MeasureUnit.MINUTE).takeIf { minutes > 0 },
        ).ifEmpty { listOf(Measure(seconds, MeasureUnit.SECOND)) }
        format.formatMeasures(*parts.toTypedArray())
    }
}
