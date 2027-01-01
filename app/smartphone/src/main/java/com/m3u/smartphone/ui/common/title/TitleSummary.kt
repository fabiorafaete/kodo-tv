package com.m3u.smartphone.ui.common.title

import android.icu.text.MeasureFormat
import android.icu.text.NumberFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.m3u.core.foundation.components.AbsoluteSmoothCornerShape
import com.m3u.data.database.model.Channel
import com.m3u.data.repository.title.TitleDetails
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.material.components.spokenTime
import com.m3u.smartphone.ui.material.model.LocalSpacing

private const val PLOT_LINES = 4

/** The cover beside the name and the facts, which come a moment later without moving anything. */
@Composable
internal fun TitleHeader(
    title: Channel,
    details: TitleDetails?,
    modifier: Modifier = Modifier
) {
    val spacing = LocalSpacing.current
    // A phone lying down: what comes below needs the room.
    val isLow = LocalConfiguration.current.screenHeightDp < 480
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing.medium),
        modifier = modifier.fillMaxWidth()
    ) {
        if (!title.cover.isNullOrBlank()) {
            AsyncImage(
                model = title.cover,
                // The name beside it already says it.
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .width(if (isLow) 72.dp else 112.dp)
                    .aspectRatio(2 / 3f)
                    .clip(AbsoluteSmoothCornerShape(spacing.medium, 65))
            )
        }
        Column(
            verticalArrangement = Arrangement.spacedBy(spacing.small),
            modifier = Modifier.weight(1f)
        ) {
            Text(
                text = title.title.trim(),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { heading() }
            )
            if (details != null) TitleFacts(details)
        }
    }
}

@Composable
private fun TitleFacts(details: TitleDetails) {
    val locale = LocalConfiguration.current.locales[0]
    val rating = details.rating?.let { rating ->
        val format = remember(locale) {
            NumberFormat.getInstance(locale).apply { maximumFractionDigits = 1 }
        }
        stringResource(string.ui_title_rating, format.format(rating)).unbroken()
    }
    val shown = listOfNotNull(
        details.year?.toString(),
        details.duration?.let { spokenTime(it, MeasureFormat.FormatWidth.SHORT).unbroken() },
        rating,
    )
    val spoken = listOfNotNull(
        details.year?.toString(),
        details.duration?.let { spokenTime(it) },
        rating,
    )
    if (shown.isNotEmpty()) {
        Text(
            text = shown.joinToString(" • "),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.clearAndSetSemantics { contentDescription = spoken.joinToString() }
        )
    }
    details.genre?.let { genre ->
        Text(
            text = genre,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Keeps a fact in one line when the facts take more than one. */
private fun String.unbroken(): String = replace(' ', '\u00A0')

/** The summary itself, short until someone asks for all of it. */
@Composable
internal fun TitlePlot(
    title: Channel,
    details: TitleDetails?,
    modifier: Modifier = Modifier
) {
    details ?: return
    val spacing = LocalSpacing.current
    var expanded by rememberSaveable(title.url) { mutableStateOf(false) }
    var isCut by remember(title.url) { mutableStateOf(false) }
    Column(
        verticalArrangement = Arrangement.spacedBy(spacing.small),
        modifier = modifier.fillMaxWidth()
    ) {
        val plot = details.plot
        if (plot == null) {
            Text(
                text = stringResource(string.ui_title_no_plot),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(
                text = plot,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = if (expanded) Int.MAX_VALUE else PLOT_LINES,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { if (!expanded) isCut = it.hasVisualOverflow },
            )
            if (isCut) {
                TextButton(
                    onClick = { expanded = !expanded },
                    // In line with the text above it.
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = spacing.small),
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(
                        stringResource(
                            if (expanded) string.ui_title_read_less else string.ui_title_read_more
                        )
                    )
                }
            }
        }
        details.cast?.let { Credit(stringResource(string.ui_title_cast, it)) }
        details.director?.let { Credit(stringResource(string.ui_title_director, it)) }
    }
}

@Composable
private fun Credit(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
    )
}
