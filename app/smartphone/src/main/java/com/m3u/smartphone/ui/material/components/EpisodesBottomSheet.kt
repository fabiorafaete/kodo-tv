package com.m3u.smartphone.ui.material.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.m3u.core.foundation.wrapper.Resource
import com.m3u.data.database.model.Channel
import com.m3u.data.parser.xtream.XtreamEpisodeInfo
import androidx.compose.material3.IconButton
import com.m3u.core.foundation.components.CircularProgressIndicator
import com.m3u.data.parser.xtream.firstSeason
import com.m3u.data.parser.xtream.seasons
import com.m3u.data.repository.title.TitleDetails
import com.m3u.data.service.WatchProgress
import com.m3u.smartphone.ui.common.title.FavouriteButton
import com.m3u.smartphone.ui.common.title.TitleHeader
import com.m3u.smartphone.ui.common.title.TitlePlot
import com.m3u.smartphone.ui.material.model.LocalSpacing
import com.m3u.core.foundation.components.AbsoluteSmoothCornerShape
import com.m3u.i18n.R.string
import androidx.compose.ui.res.stringResource

@Composable
fun EpisodesBottomSheet(
    series: Channel?,
    episodes: Resource<List<XtreamEpisodeInfo>>,
    readProgress: suspend (Channel, List<XtreamEpisodeInfo>) -> Map<String, WatchProgress>,
    onRefresh: () -> Unit,
    onEpisodeClick: (XtreamEpisodeInfo) -> Unit,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    details: TitleDetails? = null,
    isFavourite: Boolean = false,
    onFavourite: () -> Unit = {},
) {
    val spacing = LocalSpacing.current
    val sheetState = rememberModalBottomSheetState()
    val currentOnRefresh by rememberUpdatedState(onRefresh)

    val visible = series != null
    val loading = episodes == Resource.Loading

    LaunchedEffect(series) { currentOnRefresh() }

    val currentReadProgress by rememberUpdatedState(readProgress)
    val lifecycleOwner = LocalLifecycleOwner.current
    val watched by produceState(emptyMap<String, WatchProgress>(), series, episodes, lifecycleOwner) {
        val all = (episodes as? Resource.Success)?.data
        if (series == null || all == null) {
            value = emptyMap()
            return@produceState
        }
        // Again on the way back from the player.
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            value = currentReadProgress(series, all)
        }
    }

    val available = (episodes as? Resource.Success)?.data.orEmpty()
    val seasons = remember(available) { available.seasons() }
    var chosenSeason by rememberSaveable(series?.url) { mutableStateOf<Int?>(null) }
    val season = chosenSeason?.takeIf { it in seasons } ?: seasons.firstSeason()
    val shown = remember(available, season) {
        if (season == null) available else available.filter { it.season == season }
    }
    val listState = rememberSaveable(series?.url, saver = LazyListState.Saver) { LazyListState() }

    LaunchedEffect(episodes is Resource.Success) {
        if (loading) sheetState.partialExpand()
        else sheetState.expand()
    }

    BottomSheet(
        sheetState = sheetState,
        visible = visible,
        blurBody = true,
        header = {
            series?.let {
                TitleHeader(
                    title = it,
                    details = details,
                    modifier = Modifier.weight(1f)
                )
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.minimumInteractiveComponentSize()
            ) {
                when (episodes) {
                    Resource.Loading -> {
                        CircularProgressIndicator()
                    }

                    else -> {
                        IconButton(
                            onClick = onRefresh
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = stringResource(string.ui_action_refresh_episodes),
                            )
                        }
                    }
                }
            }
        },
        body = {
            HorizontalDivider()
            when (episodes) {
                is Resource.Failure -> {
                    Text(
                        text = stringResource(string.ui_episodes_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    )
                }

                else -> {}
            }
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(spacing.small)
            ) {
                if (loading) {
                    stickyHeader {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                item { Spacer(modifier = Modifier.height(spacing.small)) }
                if (series != null) {
                    item(key = "favourite") {
                        FavouriteButton(
                            isFavourite = isFavourite,
                            onClick = onFavourite,
                            modifier = Modifier.padding(horizontal = spacing.medium)
                        )
                    }
                }
                if (series != null && details != null) {
                    item(key = "plot") {
                        TitlePlot(
                            title = series,
                            details = details,
                            modifier = Modifier.padding(horizontal = spacing.medium)
                        )
                    }
                }
                if (season != null) {
                    item(key = "seasons") {
                        SeasonMenu(
                            seasons = seasons,
                            selected = season,
                            onSelect = { chosenSeason = it },
                            modifier = Modifier.padding(start = spacing.medium)
                        )
                    }
                }
                when (episodes) {
                    is Resource.Success -> {
                        items(shown) { episode ->
                            XtreamEpisodeItem(
                                episode = episode,
                                progress = watched[episode.id],
                                onClick = { onEpisodeClick(episode) },
                                modifier = Modifier.padding(horizontal = spacing.medium)
                            )
                        }
                    }

                    else -> {}
                }
            }
        },
        onDismissRequest = onDismissRequest,
        modifier = modifier
    )
}

@Composable
private fun SeasonMenu(
    seasons: List<Int>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        OutlinedButton(
            onClick = { expanded = true },
            modifier = Modifier.semantics { role = Role.DropdownList }
        ) {
            Text(seasonName(selected))
            Icon(imageVector = Icons.Rounded.ArrowDropDown, contentDescription = null)
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            seasons.forEach { season ->
                val isSelected = season == selected
                DropdownMenuItem(
                    text = { Text(seasonName(season)) },
                    trailingIcon = if (isSelected) {
                        { Icon(imageVector = Icons.Rounded.Check, contentDescription = null) }
                    } else {
                        null
                    },
                    onClick = {
                        expanded = false
                        onSelect(season)
                    },
                    modifier = Modifier.semantics { this.selected = isSelected }
                )
            }
        }
    }
}

@Composable
private fun seasonName(season: Int): String =
    if (season == 0) stringResource(string.ui_season_extras)
    else stringResource(string.ui_season, season)

@Composable
private fun XtreamEpisodeItem(
    episode: XtreamEpisodeInfo,
    progress: WatchProgress?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val spacing = LocalSpacing.current
    OutlinedCard(
        shape = AbsoluteSmoothCornerShape(spacing.medium, 65),
        modifier = modifier
    ) {
        ListItem(
            trailingContent = {
                Box(
                    modifier = Modifier
                        .clip(AbsoluteSmoothCornerShape(spacing.medium, 65))
                        .background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        color = MaterialTheme.colorScheme.onPrimary,
                        text = episode.episodeNum.toString(),
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(
                            start = spacing.small,
                            end = spacing.small,
                            bottom = 2.dp,
                        ),
                        softWrap = false,
                        textAlign = TextAlign.Center
                    )
                }
            },
            headlineContent = {
                Text(
                    text = episode.title.orEmpty(),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            supportingContent = progress?.let {
                {
                    Column(verticalArrangement = Arrangement.spacedBy(spacing.extraSmall)) {
                        WatchedText(it)
                        WatchedBar(it, Modifier.fillMaxWidth())
                    }
                }
            },
            modifier = Modifier.clickable(onClickLabel = stringResource(string.ui_action_watch_episode)) { onClick() }
        )
    }
}