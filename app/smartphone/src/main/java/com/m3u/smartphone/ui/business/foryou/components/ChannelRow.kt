package com.m3u.smartphone.ui.business.foryou.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChildCare
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.SportsSoccer
import androidx.compose.material.icons.rounded.TheaterComedy
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.m3u.business.foryou.HomeRow
import com.m3u.business.foryou.Subject
import com.m3u.business.foryou.Topic
import com.m3u.core.foundation.components.AbsoluteSmoothCornerShape
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Programme
import com.m3u.i18n.R.string
import com.m3u.smartphone.TimeUtils.formatEOrSh
import com.m3u.smartphone.ui.material.components.PosterTitle
import com.m3u.smartphone.ui.material.model.LocalSpacing
import kotlinx.coroutines.delay
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

private val POSTER_WIDTH = 120.dp
private val LIVE_WIDTH = 248.dp

/** Of a [LinearProgressIndicator]. */
private val PROGRESS_HEIGHT = 4.dp
private val TOPIC_NAME = 72.dp
private const val MIN_TOPICS_IN_A_ROW = 2

/** Straight to a kind of content or to a subject. Only what the playlists have is here. */
@Composable
internal fun TopicBar(
    topics: List<Topic>,
    onClick: (Topic) -> Unit,
    modifier: Modifier = Modifier
) {
    val spacing = LocalSpacing.current
    // Wraps instead of scrolling, so no subject is out of sight.
    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .padding(horizontal = spacing.medium)
    ) {
        // Fewer in a narrow screen or with big letters, or the names would be cut.
        val narrowest = TOPIC_NAME * LocalDensity.current.fontScale + spacing.small * 3
        val inARow = ((maxWidth + spacing.small) / (narrowest + spacing.small)).toInt()
            .coerceIn(MIN_TOPICS_IN_A_ROW, topics.size.coerceAtLeast(MIN_TOPICS_IN_A_ROW))
        FlowRow(
            maxItemsInEachRow = inARow,
            horizontalArrangement = Arrangement.spacedBy(spacing.small),
            verticalArrangement = Arrangement.spacedBy(spacing.small),
        ) {
            topics.forEach { topic ->
                FilledTonalButton(
                    onClick = { onClick(topic) },
                    shape = AbsoluteSmoothCornerShape(spacing.medium, 65),
                    contentPadding = PaddingValues(spacing.small),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 64.dp)
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(imageVector = topic.icon, contentDescription = null)
                        Text(
                            text = topic.label(),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

private val Topic.icon: ImageVector
    get() = when (this) {
        is Topic.Section -> when (kind) {
            HomeRow.Kind.MOVIES -> Icons.Rounded.Movie
            HomeRow.Kind.SERIES -> Icons.Rounded.VideoLibrary
            else -> Icons.Rounded.LiveTv
        }

        is Topic.About -> when (subject) {
            Subject.SPORTS -> Icons.Rounded.SportsSoccer
            Subject.KIDS -> Icons.Rounded.ChildCare
            Subject.SOAP_OPERAS -> Icons.Rounded.TheaterComedy
        }
    }

@Composable
private fun Topic.label(): String = when (this) {
    is Topic.Section -> stringResource(
        when (kind) {
            HomeRow.Kind.MOVIES -> string.feat_foryou_topic_movies
            HomeRow.Kind.SERIES -> string.feat_foryou_topic_series
            HomeRow.Kind.MIXED -> string.feat_foryou_topic_channels
            else -> string.feat_foryou_topic_live
        }
    )

    is Topic.About -> subject.label()
}

@Composable
internal fun Subject.label(): String = stringResource(
    when (this) {
        Subject.SPORTS -> string.feat_foryou_topic_sports
        Subject.KIDS -> string.feat_foryou_topic_kids
        Subject.SOAP_OPERAS -> string.feat_foryou_topic_soap_operas
    }
)

/** Says "on now" only when it can tell what is on. */
@Composable
internal fun HomeRow.title(programmes: Map<Int, Programme>): String = subject?.label() ?: when (kind) {
    HomeRow.Kind.LIVE -> stringResource(
        if (channels.any { it.id in programmes }) string.feat_foryou_row_on_now
        else string.feat_foryou_row_live
    )

    HomeRow.Kind.MOVIES -> stringResource(
        if (isReleases) string.feat_foryou_row_new_movies else string.feat_foryou_row_movies
    )

    HomeRow.Kind.SERIES -> stringResource(
        if (isReleases) string.feat_foryou_row_new_series else string.feat_foryou_row_series
    )

    HomeRow.Kind.MIXED -> playlist.title.ifBlank { stringResource(string.feat_foryou_topic_channels) }
}

@Composable
internal fun RowTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier.semantics { heading() }
    )
}

@Composable
internal fun ChannelRow(
    title: String,
    subtitle: String?,
    row: HomeRow,
    programmes: Map<Int, Programme>,
    onClick: (Channel) -> Unit,
    onSeeAll: () -> Unit,
    modifier: Modifier = Modifier
) {
    val spacing = LocalSpacing.current
    val seeAllOf = stringResource(string.feat_foryou_see_all_of, title)
    val hasPosters = row.kind == HomeRow.Kind.MOVIES || row.kind == HomeRow.Kind.SERIES
    val hasProgrammes = row.channels.any { it.id in programmes }
    Column(modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = spacing.medium, end = spacing.small)
        ) {
            Column(Modifier.weight(1f)) {
                RowTitle(title)
                if (!subtitle.isNullOrEmpty()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            TextButton(
                onClick = onSeeAll,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(
                    text = stringResource(string.feat_foryou_see_all),
                    modifier = Modifier.clearAndSetSemantics { contentDescription = seeAllOf }
                )
            }
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = spacing.medium),
            horizontalArrangement = Arrangement.spacedBy(spacing.small)
        ) {
            items(row.channels, key = Channel::id) { channel ->
                if (hasPosters) {
                    PosterCard(channel = channel, onClick = { onClick(channel) })
                } else {
                    LiveCard(
                        channel = channel,
                        programme = programmes[channel.id],
                        hasProgrammes = hasProgrammes,
                        onClick = { onClick(channel) }
                    )
                }
            }
        }
    }
}

@Composable
private fun PosterCard(channel: Channel, onClick: () -> Unit) {
    val context = LocalContext.current
    val spacing = LocalSpacing.current
    val name = channel.title.trim()
    OutlinedCard(
        onClick = onClick,
        colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainer),
        shape = AbsoluteSmoothCornerShape(spacing.medium, 65),
        // On the card itself: the title is at its bottom, and screen readers are not given
        // what is out of the screen, which left a card cut by the edge without a name.
        modifier = Modifier
            .width(POSTER_WIDTH)
            .semantics { contentDescription = name }
    ) {
        Box {
            AsyncImage(
                model = remember(channel.cover) {
                    ImageRequest.Builder(context)
                        .data(channel.cover)
                        .size(360, 540)
                        .crossfade(true)
                        .build()
                },
                // The title below already says it.
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(2 / 3f)
            )
            PosterTitle(name, Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun LiveCard(
    channel: Channel,
    programme: Programme?,
    /** Some channel of the row has a programme, so all keep the same height. */
    hasProgrammes: Boolean,
    onClick: () -> Unit
) {
    val spacing = LocalSpacing.current
    val locale = LocalConfiguration.current.locales[0]
    val name = channel.title.trim()
    val end = remember(programme?.end, locale) {
        programme?.let {
            Instant.fromEpochMilliseconds(it.end)
                .toLocalDateTime(TimeZone.currentSystemDefault())
                .formatEOrSh(twelveHourClock = false, locale = locale)
        }
    }
    // One sentence for screen readers, instead of loose pieces.
    val spoken = if (programme == null || end == null) name
    else stringResource(string.feat_foryou_on_now_until, name, programme.title, end)
    OutlinedCard(
        onClick = onClick,
        colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainer),
        shape = AbsoluteSmoothCornerShape(spacing.medium, 65),
        // Wider with big letters, up to what a small phone shows.
        modifier = Modifier.width(LIVE_WIDTH * LocalDensity.current.fontScale.coerceIn(1f, 1.15f))
    ) {
        Column(Modifier.clearAndSetSemantics { contentDescription = spoken }) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(spacing.small),
                modifier = Modifier.padding(spacing.small)
            ) {
                AsyncImage(
                    model = channel.cover,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.size(56.dp)
                )
                Box(
                    contentAlignment = Alignment.CenterStart,
                    modifier = Modifier.weight(1f)
                ) {
                    // Keeps the height of the others, with the name in the middle.
                    if (hasProgrammes && programme == null) {
                        LiveCardText(name = "", programme = "", until = "")
                    }
                    LiveCardText(
                        name = name,
                        programme = programme?.title,
                        until = end?.let { stringResource(string.feat_foryou_until, it) }
                    )
                }
            }
            if (programme != null) {
                val progress = programme.progress()
                LinearProgressIndicator(
                    progress = { progress },
                    drawStopIndicator = {},
                    modifier = Modifier.fillMaxWidth()
                )
            } else if (hasProgrammes) {
                Spacer(Modifier.height(PROGRESS_HEIGHT))
            }
        }
    }
}

/** Without a programme, only the name. */
@Composable
private fun LiveCardText(name: String, programme: String?, until: String?) {
    Column {
        Text(
            text = name,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (programme != null) {
            Text(
                text = programme,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = until.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun Programme.progress(): Float {
    val now by produceState(Clock.System.now().toEpochMilliseconds(), this) {
        while (true) {
            value = Clock.System.now().toEpochMilliseconds()
            delay(1.minutes)
        }
    }
    val length = (end - start).coerceAtLeast(1L)
    return ((now - start).toFloat() / length).coerceIn(0f, 1f)
}
