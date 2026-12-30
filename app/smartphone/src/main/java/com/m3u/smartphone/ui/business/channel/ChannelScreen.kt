package com.m3u.smartphone.ui.business.channel

import android.Manifest
import android.content.Intent
import android.graphics.Rect
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.takeOrElse
import androidx.compose.ui.util.fastRoundToInt
import androidx.core.net.toUri
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.collectAsLazyPagingItems
import com.google.accompanist.permissions.rememberPermissionState
import androidx.media3.common.Player.STATE_BUFFERING
import androidx.media3.common.Player.STATE_ENDED
import com.m3u.business.channel.ChannelViewModel
import com.m3u.business.channel.PlayerState
import com.m3u.core.foundation.architecture.preferences.PreferencesKeys
import com.m3u.core.foundation.architecture.preferences.preferenceOf
import com.m3u.core.foundation.util.basic.isNotEmpty
import com.m3u.core.foundation.util.basic.title
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Playlist
import com.m3u.data.database.model.Programme
import com.m3u.data.service.Neighbours
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.business.channel.components.FormatsBottomSheet
import com.m3u.smartphone.ui.business.channel.components.Paddings
import com.m3u.smartphone.ui.business.channel.components.MaskGestureValuePanel
import com.m3u.smartphone.ui.business.channel.components.PlayerPanel
import com.m3u.smartphone.ui.common.helper.LocalHelper
import com.m3u.smartphone.ui.common.tv.TvSheet
import com.m3u.smartphone.ui.common.helper.OnPipModeChanged
import com.m3u.smartphone.ui.material.components.Player
import com.m3u.smartphone.ui.material.components.PullPanelLayout
import com.m3u.smartphone.ui.material.components.PullPanelLayoutDefaults
import com.m3u.smartphone.ui.material.components.isExpanded
import com.m3u.smartphone.ui.material.components.mask.MaskInterceptor
import com.m3u.smartphone.ui.material.components.mask.MaskState
import com.m3u.smartphone.ui.material.components.mask.rememberMaskState
import com.m3u.smartphone.ui.material.components.rememberPlayerState
import com.m3u.smartphone.ui.material.components.rememberPullPanelLayoutState
import com.m3u.smartphone.ui.material.ktx.checkPermissionOrRationale
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlin.time.Duration.Companion.seconds

@Composable
fun ChannelRoute(
    modifier: Modifier = Modifier,
    viewModel: ChannelViewModel = hiltViewModel(),
    isMirrored: Boolean = false,
    onLeaveMirror: () -> Unit = {},
) {
    val openInExternalPlayerString = stringResource(string.feat_channel_open_in_external_app)

    val helper = LocalHelper.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val windowInfo = LocalWindowInfo.current

    val zappingMode by preferenceOf(PreferencesKeys.ZAPPING_MODE)

    val requestIgnoreBatteryOptimizations =
        rememberPermissionState(Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)

    val playerState: PlayerState by viewModel.playerState.collectAsStateWithLifecycle()
    val channel by viewModel.channel.collectAsStateWithLifecycle()
    val neighbours by viewModel.neighbours.collectAsStateWithLifecycle()
    val tv by viewModel.tv.collectAsStateWithLifecycle()
    val playlist by viewModel.playlist.collectAsStateWithLifecycle()

    val tracks by viewModel.tracks.collectAsStateWithLifecycle(emptyMap())
    val selectedFormats by viewModel.currentTracks.collectAsStateWithLifecycle(emptyMap())

    val volume by viewModel.volume.collectAsStateWithLifecycle()
    val isSeriesPlaylist by viewModel.isSeriesPlaylist.collectAsStateWithLifecycle(false)
    val isProgrammeSupported by viewModel.isProgrammeSupported.collectAsStateWithLifecycle(
        initialValue = false
    )
    val supportsDirectSharing = channel?.url?.let { url -> url != Channel.URL_DYNAMIC } == true

    val channels = viewModel.pagingChannels.collectAsLazyPagingItems()
    val programmes = viewModel.programmes.collectAsLazyPagingItems()
    val programmeNow by viewModel.programmeNow.collectAsStateWithLifecycle()
    val programmeRange by viewModel.programmeRange.collectAsStateWithLifecycle()

    val programmeReminderIds by viewModel.programmeReminderIds.collectAsStateWithLifecycle()

    var speed by remember { mutableFloatStateOf(1f) }
    var isPipMode by remember { mutableStateOf(false) }
    var isAutoZappingMode by remember { mutableStateOf(true) }
    var choosing by remember { mutableStateOf(false) }
    var choosingTv by rememberSaveable { mutableStateOf(false) }

    val useVertical = PullPanelLayoutDefaults.UseVertical

    val maskState = rememberMaskState()
    val pullPanelLayoutState = rememberPullPanelLayoutState()

    val isPanelExpanded = pullPanelLayoutState.isExpanded
    val fraction = pullPanelLayoutState.fraction

    val createRecordFileLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { uri ->
            uri ?: return@rememberLauncherForActivityResult
            viewModel.recordVideo(uri)
        }

    LifecycleResumeEffect(Unit) {
        with(helper) {
            isSystemBarUseDarkMode = true
            onPipModeChanged = OnPipModeChanged { info ->
                isPipMode = info.isInPictureInPictureMode
                if (!isPipMode) {
                    maskState.wake()
                    isAutoZappingMode = false
                }
            }
        }
        onPauseOrDispose { }
    }

    LaunchedEffect(zappingMode, playerState.videoSize) {
        val videoSize = playerState.videoSize
        if (isAutoZappingMode && zappingMode && !isPipMode && tv == null) {
            maskState.sleep()
            val rect = if (videoSize.isNotEmpty) videoSize
            else Rect(0, 0, 1920, 1080)
            helper.enterPipMode(rect)
        }
    }

    val isBarVisible by remember {
        derivedStateOf {
            if (pullPanelLayoutState.isExpanded) true
            else maskState.visible
        }
    }

    LaunchedEffect(Unit) {
        snapshotFlow { isBarVisible }
            .onEach { isBarVisible ->
                helper.statusBarVisibility = isBarVisible
                helper.navigationBarVisibility = isBarVisible
            }
            .launchIn(this)

        snapshotFlow { maskState.visible }
            .onEach { viewModel.onMaskStateChanged(it) }
            .launchIn(this)

        snapshotFlow { pullPanelLayoutState.fraction }
            .drop(1)
            .onEach { maskState.sleep() }
            .launchIn(this)
    }

    LaunchedEffect(isPipMode) {
        val interceptor: MaskInterceptor? = if (isPipMode) { _ -> false } else null
        maskState.intercept(interceptor)
    }

    var currentPaddings: Paddings by remember { mutableStateOf(Paddings()) }
    val onPaddingsChanged = { paddings: Paddings -> currentPaddings = paddings }
    val topPadding by animateDpAsState(
        currentPaddings.top.takeOrElse { 0.dp }.takeIf { isPanelExpanded } ?: 0.dp
    )
    val bottomPadding by animateDpAsState(
        currentPaddings.bottom.takeOrElse { 0.dp }.takeIf { isPanelExpanded } ?: 0.dp
    )

    val aspectRatio = with(density) {
        val source = playerState.videoSize
        val scaledSourceWidth = source.width()
        val scaledSourceHeight = source.height()
        val sourceAspectRatio = (scaledSourceWidth * 1f / scaledSourceHeight)
        if (sourceAspectRatio.isNaN()) {
            PullPanelLayoutDefaults.AspectRatio
        } else {
            val destWidth = windowInfo.containerSize.width.toDp()
            val destHeight = destWidth / sourceAspectRatio
            (destWidth * 1f / (destHeight + topPadding + bottomPadding))
        }
    }
    val onAlignment = { size: IntSize, space: IntSize ->
        val centerX = (space.width - size.width).toFloat() / 2f
        val centerY = (space.height - size.height).toFloat() / 2f
        val x = centerX
        val y = centerY - (centerY - with(density) { topPadding.toPx() }) * fraction
        IntOffset(x.fastRoundToInt(), y.fastRoundToInt())
    }

    PullPanelLayout(
        state = pullPanelLayoutState,
        aspectRatio = aspectRatio,
        useVertical = useVertical,
        panel = {
            PlayerPanel(
                title = channel?.title.orEmpty(),
                playlistTitle = playlist?.title.orEmpty(),
                channelId = channel?.id ?: -1,
                isPanelExpanded = isPanelExpanded,
                isChannelsSupported = !isSeriesPlaylist,
                isProgrammeSupported = isProgrammeSupported,
                useVertical = useVertical,
                channels = channels,
                programmes = programmes,
                programmeRange = programmeRange,
                programmeReminderIds = programmeReminderIds,
                onRemindProgramme = {
                    requestIgnoreBatteryOptimizations.checkPermissionOrRationale {
                        viewModel.onRemindProgramme(it)
                    }
                },
                onCancelRemindProgramme = viewModel::onCancelRemindProgramme,
                onRequestClosed = { pullPanelLayoutState.collapse() }
            )
        },
        content = {
            ChannelPlayer(
                isSeriesPlaylist = isSeriesPlaylist,
                openTvs = {
                    choosingTv = true
                    maskState.sleep()
                    pullPanelLayoutState.collapse()
                },
                openChooseFormat = {
                    choosing = true
                    pullPanelLayoutState.collapse()
                },
                openOrClosePanel = {
                    if (isPanelExpanded) {
                        pullPanelLayoutState.collapse()
                    } else {
                        pullPanelLayoutState.expand()
                    }
                },
                onFavorite = viewModel::onFavorite,
                maskState = maskState,
                playerState = playerState,
                isMirrored = isMirrored,
                onLeaveMirror = onLeaveMirror,
                playlist = playlist,
                tvName = tv?.device?.name,
                programmeNow = programmeNow,
                onDisconnectTv = viewModel::disconnectTv,
                neighbours = neighbours,
                channel = channel,
                hasTrack = tracks.isNotEmpty(),
                isPanelExpanded = isPanelExpanded,
                volume = volume,
                onVolume = viewModel::onVolume,
                speed = speed,
                onSpeedUpdated = {
                    viewModel.onSpeedUpdated(it)
                    speed = it
                },
                cwPosition = viewModel.cwPosition,
                onResetPlayback = viewModel::onResetPlayback,
                onPreviousChannelClick = viewModel::getPreviousChannel,
                onNextChannelClick = viewModel::getNextChannel,
                onEnterPipMode = {
                    helper.enterPipMode(playerState.videoSize)
                    maskState.unlockAll()
                    pullPanelLayoutState.collapse()
                },
                onPaddingsChanged = onPaddingsChanged,
                onAlignment = onAlignment
            )
        },
        modifier = modifier
    )

    if (choosingTv) {
        TvSheet(
            onDismissRequest = { choosingTv = false },
            onOpenInAnotherApp = channel?.url?.takeIf { supportsDirectSharing }?.let { url ->
                {
                    context.startActivity(
                        Intent.createChooser(
                            Intent(Intent.ACTION_VIEW).setDataAndType(url.toUri(), "video/*"),
                            openInExternalPlayerString.title(),
                        )
                    )
                }
            },
        )
    }

    FormatsBottomSheet(
        visible = choosing,
        tracks = tracks,
        selectedTracks = selectedFormats,
        maskState = maskState,
        onDismiss = { choosing = false },
        onChooseTrack = { track ->
            viewModel.chooseTrack(track)
        },
        onClearTrack = { type ->
            viewModel.clearTrack(type)
        }
    )
}

@Composable
private fun ChannelPlayer(
    maskState: MaskState,
    playerState: PlayerState,
    isMirrored: Boolean,
    onLeaveMirror: () -> Unit,
    playlist: Playlist?,
    channel: Channel?,
    tvName: String?,
    programmeNow: Programme?,
    onDisconnectTv: () -> Unit,
    neighbours: Neighbours,
    isSeriesPlaylist: Boolean,
    hasTrack: Boolean,
    isPanelExpanded: Boolean,
    volume: Float,
    speed: Float,
    cwPosition: Long,
    onResetPlayback: () -> Unit,
    onFavorite: () -> Unit,
    openTvs: () -> Unit,
    openChooseFormat: () -> Unit,
    openOrClosePanel: () -> Unit,
    onVolume: (Float) -> Unit,
    onPreviousChannelClick: () -> Unit,
    onNextChannelClick: () -> Unit,
    onEnterPipMode: () -> Unit,
    onSpeedUpdated: (Float) -> Unit,
    onPaddingsChanged: (Paddings) -> Unit,
    onAlignment: (size: IntSize, space: IntSize) -> IntOffset,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val windowInfo = LocalWindowInfo.current

    val title = channel?.title ?: "--"
    val cover = channel?.cover.orEmpty()
    val playlistTitle = playlist?.title ?: "--"
    val favourite = channel?.favourite ?: false
    var isSpeedingUp by remember { mutableStateOf(false) }

    val clipMode by preferenceOf(PreferencesKeys.CLIP_MODE)

    val useVertical = with(windowInfo.containerSize) { width < height }

    LaunchedEffect(cwPosition) {
        if (cwPosition != -1L) {
            maskState.wake(6.seconds)
        }
    }
    Box(modifier) {
        val state = rememberPlayerState(
            // A player draws on one screen only: while mirroring, that is the TV.
            player = playerState.player.takeUnless { isMirrored || tvName != null },
            clipMode = clipMode,
            // Paused, ended or casting: let the phone lock as usual.
            keepScreenOn = tvName == null &&
                (playerState.isPlaying || playerState.playState == STATE_BUFFERING),
        )
        Player(
            state = state,
            // Behind an error, or with the picture on the TV, it would pass for what is on.
            keepsLastPicture = !isMirrored && tvName == null && playerState.playerError == null,
            modifier = Modifier
                .fillMaxWidth()
                .align { size: IntSize, space: IntSize, _ ->
                    onAlignment(size, space)
                }
        )
        PlaybackLoadingBar(
            state = playerState,
            modifier = Modifier.align(Alignment.Center)
        )
        ChannelMask(
            neighbours = neighbours,
            title = title,
            playlistTitle = playlistTitle,
            playerState = playerState,
            volume = volume,
            maskState = maskState,
            favourite = favourite,
            isSeriesPlaylist = isSeriesPlaylist,
            useVertical = useVertical,
            hasTrack = hasTrack,
            cwPosition = cwPosition,
            onResetPlayback = onResetPlayback,
            isPanelExpanded = isPanelExpanded,
            onFavorite = onFavorite,
            openTvs = openTvs,
            openChooseFormat = openChooseFormat,
            openOrClosePanel = openOrClosePanel,
            onVolume = onVolume,
            onEnterPipMode = onEnterPipMode,
            onPreviousChannelClick = onPreviousChannelClick,
            onNextChannelClick = onNextChannelClick,
            onSpeedUpdated = onSpeedUpdated,
            onSpeedStart = { isSpeedingUp = true },
            onSpeedEnd = { isSpeedingUp = false },
            onPaddingsChanged = onPaddingsChanged
        )

        if (tvName != null && !isPanelExpanded) {
            TvControls(
                tvName = tvName,
                programme = programmeNow,
                onDisconnect = onDisconnectTv,
                modifier = Modifier.align(Alignment.TopCenter)
            )
        } else if (isMirrored && !isPanelExpanded) {
            MirrorControls(
                useVertical = useVertical,
                onLeaveMirror = onLeaveMirror,
                modifier = Modifier.align(Alignment.TopCenter)
            )
        }

        if (isSpeedingUp) {
            MaskGestureValuePanel(
                value = "${"%.1f".format(speed)}x",
                icon = Icons.Rounded.Speed,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        val hasStopped = tvName != null ||
            playerState.playerError != null || playerState.playState == STATE_ENDED
        LaunchedEffect(hasStopped) {
            // The controls stay until something plays here again: a black screen explains nothing.
            if (hasStopped) {
                maskState.lock(STOPPED_LOCK)
            } else {
                maskState.unlock(STOPPED_LOCK)
            }
        }
    }
}

private const val STOPPED_LOCK = "stopped"
