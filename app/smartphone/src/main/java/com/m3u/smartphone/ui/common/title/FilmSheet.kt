package com.m3u.smartphone.ui.common.title

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.m3u.data.database.model.Channel
import com.m3u.data.repository.title.TitleDetails
import com.m3u.data.service.WatchProgress
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.material.components.WatchedBar
import com.m3u.smartphone.ui.material.components.WatchedText
import com.m3u.smartphone.ui.material.model.LocalSpacing
import kotlinx.coroutines.flow.emptyFlow

/** What is known about a film or a series, null until the server tells. */
@Composable
internal fun TitleViewModel.detailsOf(title: Channel?): TitleDetails? {
    val details by remember(this, title?.url) {
        title?.let(::observeDetails) ?: emptyFlow()
    }.collectAsStateWithLifecycle(null)
    return details
}

/** Says what the film is about before it plays. */
@Composable
internal fun FilmSheet(
    viewModel: TitleViewModel,
    onPlay: (film: Channel, fromTheStart: Boolean) -> Unit,
) {
    val film by viewModel.film.collectAsStateWithLifecycle()
    val isUnavailable by viewModel.isUnavailable.collectAsStateWithLifecycle()
    val details = viewModel.detailsOf(film)
    val lifecycleOwner = LocalLifecycleOwner.current
    val progress by produceState<WatchProgress?>(null, film?.url, lifecycleOwner) {
        val current = film ?: run {
            value = null
            return@produceState
        }
        // Again on the way back from the player.
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            value = viewModel.getProgress(current)
        }
    }
    film?.let { current ->
        ModalBottomSheet(
            onDismissRequest = viewModel::close,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            FilmSummary(
                film = current,
                details = details,
                isUnavailable = isUnavailable,
                progress = progress,
                onPlay = { fromTheStart -> onPlay(current, fromTheStart) },
                onFavourite = { viewModel.favourite(current) },
            )
        }
    }
}

@Composable
internal fun FilmSummary(
    film: Channel,
    details: TitleDetails?,
    isUnavailable: Boolean,
    progress: WatchProgress?,
    onPlay: (fromTheStart: Boolean) -> Unit,
    onFavourite: () -> Unit,
    modifier: Modifier = Modifier
) {
    val spacing = LocalSpacing.current
    val started = progress?.takeIf { !it.finished && it.position > 0L }
    Column(
        verticalArrangement = Arrangement.spacedBy(spacing.medium),
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = spacing.medium)
            .padding(bottom = spacing.medium)
            .navigationBarsPadding()
    ) {
        TitleHeader(title = film, details = details)
        if (progress != null) {
            Column(verticalArrangement = Arrangement.spacedBy(spacing.extraSmall)) {
                WatchedText(progress, style = MaterialTheme.typography.bodyMedium)
                WatchedBar(progress, Modifier.fillMaxWidth())
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(spacing.small)) {
            Button(
                onClick = { onPlay(false) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
            ) {
                ButtonContent(
                    icon = Icons.Rounded.PlayArrow,
                    text = stringResource(
                        if (started != null) string.ui_action_go_on_watching else string.ui_action_play
                    )
                )
            }
            if (started != null) {
                OutlinedButton(
                    onClick = { onPlay(true) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                ) {
                    Text(stringResource(string.ui_action_play_from_the_start))
                }
            }
            FavouriteButton(isFavourite = film.favourite, onClick = onFavourite)
        }
        when {
            details != null -> TitlePlot(title = film, details = details)
            isUnavailable -> TitlePlot(title = film, details = TitleDetails())
            else -> LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}

/** Whether a series is a favourite, which its episodes sheet does not follow by itself. */
@Composable
internal fun TitleViewModel.isFavourite(title: Channel?): Boolean {
    val current by remember(this, title?.id) {
        title?.id?.let(::observeTitle) ?: emptyFlow()
    }.collectAsStateWithLifecycle(title)
    return current?.favourite == true
}

@Composable
internal fun FavouriteButton(
    isFavourite: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
    ) {
        ButtonContent(
            icon = if (isFavourite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
            text = stringResource(
                if (isFavourite) string.ui_action_remove_favourite
                else string.ui_action_add_favourite
            )
        )
    }
}

@Composable
private fun ButtonContent(icon: ImageVector, text: String) {
    Icon(
        imageVector = icon,
        contentDescription = null,
        modifier = Modifier
            .padding(end = ButtonDefaults.IconSpacing)
            .size(ButtonDefaults.IconSize)
    )
    Text(text)
}
