package com.m3u.smartphone.ui.common

import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import com.m3u.data.database.model.Programme
import com.m3u.i18n.R.string
import com.m3u.smartphone.TimeUtils.formatEOrSh
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/** What is on a channel now: short on the screen, a whole sentence for screen readers. */
@Composable
internal fun ProgrammeNow(
    programme: Programme,
    modifier: Modifier = Modifier,
    color: Color = LocalContentColor.current.copy(0.56f),
    timeColor: Color = MaterialTheme.colorScheme.secondary,
) {
    val start = Instant.fromEpochMilliseconds(programme.start)
        .toLocalDateTime(TimeZone.currentSystemDefault())
        .formatEOrSh(twelveHourClock = false, locale = LocalConfiguration.current.locales[0])
    val spoken = stringResource(string.ui_programme_now, programme.title, start)
    Text(
        text = buildAnnotatedString {
            withStyle(SpanStyle(color = timeColor, fontWeight = FontWeight.SemiBold)) {
                append("[$start] ")
            }
            append(programme.title)
        },
        style = MaterialTheme.typography.bodySmall,
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.clearAndSetSemantics { contentDescription = spoken },
    )
}
