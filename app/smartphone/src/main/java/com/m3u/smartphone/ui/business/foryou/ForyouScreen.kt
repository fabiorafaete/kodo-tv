package com.m3u.smartphone.ui.business.foryou

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.m3u.business.foryou.ForyouViewModel
import com.m3u.business.foryou.Home
import com.m3u.business.foryou.HomeRow
import com.m3u.business.foryou.Recommend
import com.m3u.business.foryou.Servers
import com.m3u.business.foryou.Subject
import com.m3u.business.foryou.Topic
import com.m3u.business.foryou.categoryLabel
import com.m3u.core.foundation.util.basic.title
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Playlist
import com.m3u.data.database.model.Programme
import com.m3u.data.database.model.isSeries
import com.m3u.data.repository.playlist.PlaylistServer
import com.m3u.data.service.MediaCommand
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.business.foryou.components.ChannelRow
import com.m3u.smartphone.ui.business.foryou.components.HeadlineBackground
import com.m3u.smartphone.ui.business.foryou.components.HomeList
import com.m3u.smartphone.ui.business.foryou.components.ServerPicker
import com.m3u.smartphone.ui.business.foryou.components.TopicBar
import com.m3u.smartphone.ui.business.foryou.components.recommend.RecommendGallery
import com.m3u.smartphone.ui.business.foryou.components.title
import com.m3u.smartphone.ui.common.helper.Action
import com.m3u.smartphone.ui.common.helper.LocalHelper
import com.m3u.smartphone.ui.common.title.FilmSheet
import com.m3u.smartphone.ui.common.title.TitleViewModel
import com.m3u.smartphone.ui.common.title.detailsOf
import com.m3u.smartphone.ui.common.helper.Metadata
import com.m3u.smartphone.ui.common.title.isFavourite
import com.m3u.smartphone.ui.material.components.EpisodesBottomSheet
import com.m3u.smartphone.ui.material.model.LocalSpacing
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

@Composable
fun ForyouRoute(
    navigateToPlaylist: (Playlist) -> Unit,
    navigateToCategory: (Playlist, category: String?) -> Unit,
    navigateToSubject: (Subject) -> Unit,
    navigateToChannel: () -> Unit,
    navigateToSettingPlaylistManagement: () -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    viewModel: ForyouViewModel = hiltViewModel(),
    titles: TitleViewModel = hiltViewModel()
) {
    val helper = LocalHelper.current
    val coroutineScope = rememberCoroutineScope()

    val title = stringResource(string.ui_title_foryou)
    val addContentDescription = stringResource(string.ui_action_add)

    val playlists by viewModel.playlists.collectAsStateWithLifecycle()
    val servers by viewModel.servers.collectAsStateWithLifecycle()
    val home by viewModel.home.collectAsStateWithLifecycle()
    val programmes by viewModel.programmes.collectAsStateWithLifecycle()
    val specs by viewModel.specs.collectAsStateWithLifecycle()
    val episodes by viewModel.episodes.collectAsStateWithLifecycle()

    val series: Channel? by viewModel.series.collectAsStateWithLifecycle()
    val subscribingPlaylistUrls by viewModel.subscribingPlaylistUrls.collectAsStateWithLifecycle()

    LifecycleResumeEffect(title) {
        Metadata.title = AnnotatedString(title.title())
        Metadata.color = Color.Unspecified
        Metadata.contentColor = Color.Unspecified
        Metadata.actions = listOf(
            Action(
                icon = Icons.Rounded.Add,
                contentDescription = addContentDescription,
                onClick = navigateToSettingPlaylistManagement
            )
        )
        onPauseOrDispose {
            Metadata.actions = emptyList()
            Metadata.headlineUrl = ""
        }
    }

    Box(modifier) {
        ForyouScreen(
            playlists = playlists,
            servers = servers,
            onChooseServer = viewModel::choose,
            subscribingPlaylistUrls = subscribingPlaylistUrls,
            specs = specs,
            home = home,
            programmes = programmes,
            contentPadding = contentPadding,
            navigateToPlaylist = navigateToPlaylist,
            navigateToCategory = navigateToCategory,
            navigateToSubject = navigateToSubject,
            onAddPlaylist = navigateToSettingPlaylistManagement,
            onPlayChannel = { channel ->
                coroutineScope.launch {
                    val playlist = viewModel.getPlaylist(channel.playlistUrl)
                    when {
                        playlist?.isSeries == true -> {
                            val episode = viewModel.getCurrentEpisode(channel)
                            if (episode != null) {
                                helper.play(MediaCommand.XtreamEpisode(channel.id, episode))
                                navigateToChannel()
                            } else {
                                viewModel.series.value = channel
                            }
                        }

                        else -> {
                            helper.play(MediaCommand.Common(channel.id))
                            navigateToChannel()
                        }
                    }
                }
            },
            onOpenTitle = { row, channel ->
                when (row.kind) {
                    HomeRow.Kind.SERIES -> viewModel.series.value = channel
                    HomeRow.Kind.MOVIES -> titles.open(channel)
                    else -> coroutineScope.launch {
                        helper.play(MediaCommand.Common(channel.id))
                        navigateToChannel()
                    }
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        EpisodesBottomSheet(
            series = series,
            episodes = episodes,
            onEpisodeClick = { episode ->
                coroutineScope.launch {
                    series?.let { channel ->
                        val input = MediaCommand.XtreamEpisode(
                            channelId = channel.id,
                            episode = episode
                        )
                        helper.play(input)
                        navigateToChannel()
                    }
                }
            },
            readProgress = viewModel::getEpisodeProgress,
            onRefresh = { series?.let { viewModel.seriesReplay.value += 1 } },
            onDismissRequest = { viewModel.series.value = null },
            details = titles.detailsOf(series),
            isFavourite = titles.isFavourite(series),
            onFavourite = { series?.let(titles::favourite) },
        )
        FilmSheet(
            viewModel = titles,
            onPlay = { film, fromTheStart ->
                coroutineScope.launch {
                    helper.play(MediaCommand.Common(film.id), fromTheStart)
                    navigateToChannel()
                }
            }
        )
    }
}

@Composable
private fun ForyouScreen(
    playlists: Map<Playlist, Int>,
    servers: Servers,
    onChooseServer: (PlaylistServer) -> Unit,
    subscribingPlaylistUrls: List<String>,
    specs: List<Recommend.Spec>,
    home: Home?,
    programmes: Map<Int, Programme>,
    contentPadding: PaddingValues,
    navigateToPlaylist: (Playlist) -> Unit,
    navigateToCategory: (Playlist, category: String?) -> Unit,
    navigateToSubject: (Subject) -> Unit,
    onAddPlaylist: () -> Unit,
    onPlayChannel: (Channel) -> Unit,
    onOpenTitle: (HomeRow, Channel) -> Unit,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val spacing = LocalSpacing.current

    var headlineSpec: Recommend.Spec? by remember { mutableStateOf(null) }

    LaunchedEffect(headlineSpec) {
        val spec = headlineSpec
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(400.milliseconds)
            Metadata.headlineUrl = when (spec) {
                is Recommend.UnseenSpec -> spec.channel.cover.orEmpty()
                is Recommend.DiscoverSpec -> ""
                is Recommend.NewRelease -> ""
                else -> ""
            }
        }
    }

    Box(modifier) {
        HeadlineBackground()
        HomeList(
            contentPadding = contentPadding,
            modifier = Modifier.fillMaxSize()
        ) {
            // Always there, so what arrives later grows below the top instead of above it, out of sight.
            item(key = "top") {
                Column(
                    verticalArrangement = Arrangement.spacedBy(spacing.medium),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 1.dp)
                ) {
                    if (home?.isEmpty == true) {
                        Button(
                            onClick = onAddPlaylist,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = spacing.medium)
                                .heightIn(min = 56.dp)
                        ) {
                            Text(stringResource(string.feat_foryou_prompt_add_playlist).title())
                        }
                    }
                    ServerPicker(
                        servers = servers,
                        counts = playlists,
                        onChoose = onChooseServer,
                        onManage = onAddPlaylist,
                        modifier = Modifier.padding(horizontal = spacing.medium)
                    )
                    if (servers.current?.playlists.orEmpty().any { it.url in subscribingPlaylistUrls }) {
                        UpdatingNotice(Modifier.padding(horizontal = spacing.medium))
                    }
                    if (!home?.topics.isNullOrEmpty()) {
                        TopicBar(
                            topics = home.topics,
                            onClick = { topic ->
                                when (topic) {
                                    is Topic.Section -> navigateToCategory(topic.playlist, null)
                                    is Topic.About -> navigateToSubject(topic.subject)
                                }
                            }
                        )
                    }
                    if (specs.isNotEmpty()) {
                        RecommendGallery(
                            specs = specs,
                            navigateToPlaylist = navigateToPlaylist,
                            onPlayChannel = onPlayChannel,
                            onSpecChanged = { spec -> headlineSpec = spec },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
            val rows = home?.rows.orEmpty()
            items(
                items = rows,
                key = { row -> "row:${row.kind}:${row.subject}:${row.playlist.url}" }
            ) { row ->
                ChannelRow(
                    title = row.title(programmes),
                    // The title already says that they are releases.
                    subtitle = row.category?.takeUnless { row.isReleases }?.categoryLabel(),
                    row = row,
                    programmes = programmes,
                    onClick = { channel -> onOpenTitle(row, channel) },
                    onSeeAll = {
                        when (val subject = row.subject) {
                            null -> navigateToCategory(row.playlist, row.category)
                            else -> navigateToSubject(subject)
                        }
                    },
                )
            }
        }
    }
}

/** The channels of a playlist that is arriving show up little by little. */
@Composable
private fun UpdatingNotice(modifier: Modifier = Modifier) {
    Column(
        verticalArrangement = Arrangement.spacedBy(LocalSpacing.current.small),
        modifier = modifier.fillMaxWidth()
    ) {
        Text(
            text = stringResource(string.feat_foryou_server_updating),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        )
        LinearProgressIndicator(
            Modifier
                .fillMaxWidth()
                .clearAndSetSemantics { }
        )
    }
}
