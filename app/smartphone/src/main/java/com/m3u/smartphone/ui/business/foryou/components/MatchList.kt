package com.m3u.smartphone.ui.business.foryou.components

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.m3u.business.foryou.Match
import com.m3u.core.foundation.components.AbsoluteSmoothCornerShape
import com.m3u.data.reminder.Reminder
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.common.reminder.rememberReminderPermission
import com.m3u.smartphone.ui.material.model.LocalSpacing
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Date
import kotlin.time.Clock

private const val FIRST_MATCHES = 4

/** What is on or still to come. Short at first, so the channels below stay within reach. */
@Composable
internal fun MatchList(
    matches: List<Match>,
    /** The keys of those with a reminder. */
    reminded: Set<String>,
    onWatch: (Match) -> Unit,
    onRemind: (Match) -> Unit,
    onForget: (Match) -> Unit,
    modifier: Modifier = Modifier
) {
    val spacing = LocalSpacing.current
    var isExpanded by rememberSaveable { mutableStateOf(false) }
    val withPermission = rememberReminderPermission()
    // The list changes every minute at most, and so does what is on.
    val now = remember(matches) { Clock.System.now().toEpochMilliseconds() }
    Column(
        verticalArrangement = Arrangement.spacedBy(spacing.small),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = spacing.medium)
    ) {
        RowTitle(stringResource(string.feat_foryou_matches))
        matches.take(if (isExpanded) Int.MAX_VALUE else FIRST_MATCHES).forEach { match ->
            MatchCard(
                match = match,
                isOn = match.isOn(now),
                hasReminder = match.key in reminded,
                onWatch = { onWatch(match) },
                onRemind = { withPermission { onRemind(match) } },
                onForget = { onForget(match) },
            )
        }
        if (matches.size > FIRST_MATCHES) {
            TextButton(
                onClick = { isExpanded = !isExpanded },
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(
                    if (isExpanded) stringResource(string.feat_foryou_matches_fewer)
                    else stringResource(string.feat_foryou_matches_more, matches.size - FIRST_MATCHES)
                )
            }
        }
    }
}

@Composable
private fun MatchCard(
    match: Match,
    isOn: Boolean,
    hasReminder: Boolean,
    onWatch: () -> Unit,
    onRemind: () -> Unit,
    onForget: () -> Unit,
) {
    val spacing = LocalSpacing.current
    val time = if (isOn) stringResource(string.feat_foryou_match_on_now) else match.startText()
    val channel = match.channel.title.trim()
    // A channel named after its match would say it twice.
    val channelShown = channel.takeUnless { match.title.isNotEmpty() && it.startsWith(match.title) }
    val spoken = listOfNotNull(match.title, time, channelShown).joinToString()
    OutlinedCard(
        colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainer),
        shape = AbsoluteSmoothCornerShape(spacing.medium, 65),
        modifier = Modifier.fillMaxWidth()
    ) {
        BoxWithConstraints(Modifier.padding(spacing.medium)) {
            // Beside the names, more matches fit; with big letters there is no room for both.
            val isBeside = maxWidth >= BESIDE_WIDTH * LocalDensity.current.fontScale
            Column(verticalArrangement = Arrangement.spacedBy(spacing.small)) {
                if (isBeside) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(spacing.small)
                    ) {
                        MatchText(match, time, channelShown, spoken, Modifier.weight(1f))
                        MatchButton(match, isOn, hasReminder, onWatch, onRemind, onForget)
                    }
                } else {
                    MatchText(match, time, channelShown, spoken)
                    MatchButton(match, isOn, hasReminder, onWatch, onRemind, onForget)
                }
                if (hasReminder && !isOn) ReminderNotice(match)
            }
        }
    }
}

@Composable
private fun MatchText(
    match: Match,
    time: String,
    channel: String?,
    spoken: String,
    modifier: Modifier = Modifier
) {
    Column(modifier.clearAndSetSemantics { contentDescription = spoken }) {
        Text(
            text = time,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = match.title,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (channel != null) {
            Text(
                text = channel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** One button whatever it does, so screen readers stay on it when it changes. */
@Composable
private fun MatchButton(
    match: Match,
    isOn: Boolean,
    hasReminder: Boolean,
    onWatch: () -> Unit,
    onRemind: () -> Unit,
    onForget: () -> Unit,
) {
    val text = stringResource(
        when {
            isOn -> string.ui_action_play
            hasReminder -> string.feat_foryou_match_reminded
            else -> string.feat_foryou_match_remind
        }
    )
    val action = if (hasReminder && !isOn) stringResource(string.feat_foryou_match_forget) else text
    Button(
        onClick = when {
            isOn -> onWatch
            hasReminder -> onForget
            else -> onRemind
        },
        colors = if (isOn || hasReminder) ButtonDefaults.buttonColors()
        else ButtonDefaults.filledTonalButtonColors(),
        contentPadding = PaddingValues(horizontal = LocalSpacing.current.medium),
        modifier = Modifier.heightIn(min = 48.dp)
    ) {
        Icon(
            imageVector = when {
                isOn -> Icons.Rounded.PlayArrow
                hasReminder -> Icons.Rounded.NotificationsActive
                else -> Icons.Outlined.Notifications
            },
            contentDescription = null,
            modifier = Modifier
                .padding(end = ButtonDefaults.IconSpacing)
                .size(ButtonDefaults.IconSize)
        )
        Text(
            text = text,
            maxLines = 1,
            modifier = Modifier.clearAndSetSemantics {
                contentDescription = "$action: ${match.title}"
            }
        )
    }
}

@Composable
private fun ReminderNotice(match: Match) {
    val hasTimeToSpare = remember(match) {
        match.start - Clock.System.now().toEpochMilliseconds() > Reminder.LEAD.inWholeMilliseconds
    }
    Text(
        text = stringResource(
            if (hasTimeToSpare) string.feat_foryou_match_reminder_set
            else string.feat_foryou_match_reminder_set_at_start
        ),
        style = MaterialTheme.typography.bodySmall,
        // Says that it worked, without moving anybody from the button.
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    )
}

private val BESIDE_WIDTH = 280.dp

/** "Today, 16:00", "Tomorrow, 21:30" or "Saturday, January 3, 16:00". */
@Composable
private fun Match.startText(): String {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val time = remember(start, locale) {
        android.text.format.DateFormat.getTimeFormat(context).format(Date(start))
    }
    val zone = ZoneId.systemDefault()
    val date = Instant.ofEpochMilli(start).atZone(zone).toLocalDate()
    val day = when (ChronoUnit.DAYS.between(LocalDate.now(zone), date)) {
        0L -> stringResource(string.feat_foryou_today)
        1L -> stringResource(string.feat_foryou_tomorrow)
        else -> remember(start, locale) {
            DateUtils.formatDateTime(
                context,
                start,
                DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_NO_YEAR
            ).replaceFirstChar { it.titlecase(locale) }
        }
    }
    return "$day, $time"
}
