package com.m3u.smartphone.ui.business.foryou

import com.m3u.business.foryou.categoryLabel
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Column
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.m3u.business.foryou.HomeRow
import com.m3u.business.foryou.SubjectNavigation
import com.m3u.business.foryou.SubjectViewModel
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Playlist
import com.m3u.data.service.MediaCommand
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.business.foryou.components.ChannelRow
import com.m3u.smartphone.ui.business.foryou.components.label
import com.m3u.smartphone.ui.business.foryou.components.title
import com.m3u.smartphone.ui.business.foryou.components.MatchList
import com.m3u.smartphone.ui.common.helper.LocalHelper
import com.m3u.smartphone.ui.common.title.FilmSheet
import com.m3u.smartphone.ui.common.title.TitleViewModel
import com.m3u.smartphone.ui.common.title.detailsOf
import com.m3u.smartphone.ui.common.helper.Metadata
import com.m3u.smartphone.ui.common.title.isFavourite
import com.m3u.smartphone.ui.material.components.EpisodesBottomSheet
import com.m3u.smartphone.ui.material.components.ScreenHeader
import com.m3u.smartphone.ui.material.ktx.plus
import com.m3u.smartphone.ui.material.model.LocalSpacing
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

fun NavGraphBuilder.subjectScreen(
    navigateToCategory: (Playlist, category: String?) -> Unit,
    navigateToChannel: () -> Unit,
    onBack: () -> Unit,
    contentPadding: PaddingValues,
) {
    composable(
        route = SubjectNavigation.SUBJECT_ROUTE,
        arguments = listOf(
            navArgument(SubjectNavigation.TYPE_SUBJECT) { type = NavType.StringType }
        ),
        enterTransition = { slideInVertically { it } },
        exitTransition = { fadeOut() },
        popEnterTransition = { fadeIn() },
        popExitTransition = { slideOutVertically { it } }
    ) {
        SubjectRoute(
            navigateToCategory = navigateToCategory,
            navigateToChannel = navigateToChannel,
            onBack = onBack,
            contentPadding = contentPadding,
        )
    }
}

@Composable
private fun SubjectRoute(
    navigateToCategory: (Playlist, category: String?) -> Unit,
    navigateToChannel: () -> Unit,
    onBack: () -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    viewModel: SubjectViewModel = hiltViewModel(),
    titles: TitleViewModel = hiltViewModel(),
) {
    val helper = LocalHelper.current
    val spacing = LocalSpacing.current
    val coroutineScope = rememberCoroutineScope()

    val rows by viewModel.rows.collectAsStateWithLifecycle()
    val series by viewModel.series.collectAsStateWithLifecycle()
    val episodes by viewModel.episodes.collectAsStateWithLifecycle()

    val matches by viewModel.matches.collectAsStateWithLifecycle()
    val reminded by viewModel.reminded.collectAsStateWithLifecycle()

    val title = viewModel.subject.label()
    val colorScheme = MaterialTheme.colorScheme
    LifecycleResumeEffect(title, colorScheme) {
        Metadata.title = AnnotatedString(title)
        Metadata.color = colorScheme.secondaryContainer
        Metadata.contentColor = colorScheme.onSecondaryContainer
        Metadata.actions = emptyList()
        onPauseOrDispose {}
    }

    fun play(command: MediaCommand, fromTheStart: Boolean = false) {
        coroutineScope.launch {
            helper.play(command, fromTheStart)
            navigateToChannel()
        }
    }

    Column(modifier.fillMaxSize()) {
        ScreenHeader(title, onBack)
        LazyColumn(
            contentPadding = PaddingValues(vertical = spacing.medium) + contentPadding,
            verticalArrangement = Arrangement.spacedBy(spacing.medium),
            modifier = Modifier.fillMaxSize()
        ) {
            // Always there, so the matches, which arrive later, appear in sight.
            item(key = "matches") {
                Column(Modifier.heightIn(min = 1.dp)) {
                    if (matches.isNotEmpty()) {
                        MatchList(
                            matches = matches,
                            reminded = reminded,
                            onWatch = { match -> play(MediaCommand.Common(match.channel.id)) },
                            onRemind = viewModel::remind,
                            onForget = viewModel::forget,
                        )
                    }
                }
            }
            if (rows?.isEmpty() == true) {
                item {
                    Text(
                        text = stringResource(string.feat_foryou_subject_empty),
                        modifier = Modifier.padding(spacing.medium)
                    )
                }
            }
            items(rows.orEmpty(), key = { row -> "${row.playlist.url} ${row.category}" }) { row ->
                // Asked only for the rows on the screen.
                val programmes by remember(viewModel, row) {
                    if (row.kind == HomeRow.Kind.LIVE || row.kind == HomeRow.Kind.MIXED) {
                        viewModel.observeProgrammes(row)
                    } else {
                        emptyFlow()
                    }
                }.collectAsStateWithLifecycle(emptyMap())
                ChannelRow(
                    title = row.category.orEmpty().categoryLabel(),
                    subtitle = row.title(programmes),
                    row = row,
                    programmes = programmes,
                    onClick = { channel: Channel ->
                        when (row.kind) {
                            HomeRow.Kind.SERIES -> viewModel.series.value = channel
                            HomeRow.Kind.MOVIES -> titles.open(channel)
                            else -> play(MediaCommand.Common(channel.id))
                        }
                    },
                    onSeeAll = { navigateToCategory(row.playlist, row.category) },
                )
            }
        }
    }

    EpisodesBottomSheet(
        series = series,
        episodes = episodes,
        onEpisodeClick = { episode ->
            series?.let { play(MediaCommand.XtreamEpisode(channelId = it.id, episode = episode)) }
        },
        readProgress = viewModel::getEpisodeProgress,
        onRefresh = { viewModel.seriesReplay.value += 1 },
        onDismissRequest = { viewModel.series.value = null },
        details = titles.detailsOf(series),
        isFavourite = titles.isFavourite(series),
        onFavourite = { series?.let(titles::favourite) },
    )
    FilmSheet(
        viewModel = titles,
        onPlay = { film, fromTheStart -> play(MediaCommand.Common(film.id), fromTheStart) }
    )
}
