package com.m3u.data.service.internal

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.datasource.rtmp.RtmpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.MediaExtractorCompat
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.TrackSelector
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
import androidx.media3.muxer.FragmentedMp4Muxer
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.session.MediaSession
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.InAppFragmentedMp4Muxer
import androidx.media3.transformer.InAppMp4Muxer
import androidx.media3.transformer.TransformationRequest
import androidx.media3.transformer.Transformer
import com.m3u.core.foundation.architecture.Publisher
import com.m3u.core.foundation.architecture.preferences.PreferencesKeys
import com.m3u.core.foundation.architecture.preferences.ReconnectMode
import com.m3u.core.foundation.architecture.preferences.Settings
import com.m3u.core.foundation.architecture.preferences.get
import com.m3u.data.SSLs
import com.m3u.data.api.OkhttpClient
import com.m3u.data.api.ProviderOkhttpClient
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Playlist
import com.m3u.data.database.model.copyXtreamEpisode
import com.m3u.data.database.model.type
import com.m3u.data.parser.xtream.XtreamEpisodeInfo
import com.m3u.data.database.model.copyXtreamSeries
import com.m3u.data.repository.channel.ChannelRepository
import com.m3u.data.repository.playlist.PlaylistRepository
import com.m3u.data.repository.providerAccountIdOrNull
import com.m3u.data.repository.provider.ProviderOperationException
import com.m3u.data.repository.provider.ProviderPlaybackCloseReason
import com.m3u.data.repository.provider.ProviderPlaybackSession
import com.m3u.data.repository.provider.SubscriptionProviderRepository
import com.m3u.data.service.ERROR_CODE_KEEPS_ENDING
import com.m3u.data.service.MediaCommand
import com.m3u.data.service.PlayerManager
import com.m3u.data.service.WatchProgress
import com.m3u.data.service.internal.spare.SpareEnginePolicy
import com.m3u.data.service.internal.spare.SparePlayer
import com.m3u.data.database.model.DataSource as PlaylistSource
import com.m3u.data.service.ERROR_CODE_PHONE_ONLY
import com.m3u.data.service.ERROR_CODE_TV_NOT_FETCHED
import com.m3u.data.service.ERROR_CODE_TV_NOT_PLAYED
import com.m3u.data.service.ERROR_CODE_TV_UNAVAILABLE
import com.m3u.data.service.Neighbours
import com.m3u.data.tv.cast.TvCast
import com.m3u.data.tv.cast.TvEvent
import com.m3u.data.tv.cast.TvPlayer
import com.m3u.data.tv.cast.TvVideo
import dagger.hilt.android.qualifiers.ApplicationContext
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds

class PlayerManagerImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    @OkhttpClient(false) private val okHttpClient: OkHttpClient,
    @param:ProviderOkhttpClient private val providerOkHttpClient: OkHttpClient,
    private val playlistRepository: PlaylistRepository,
    private val channelRepository: ChannelRepository,
    private val subscriptionProviderRepository: SubscriptionProviderRepository,
    private val cache: Cache,
    private val settings: Settings,
    private val tvCast: TvCast,
    publisher: Publisher,
) : PlayerManager, MediaSession.Callback {
    private val timber = Timber.tag("PlayerManagerImpl")
    private val mainCoroutineScope = CoroutineScope(Dispatchers.Main)
    private val ioCoroutineScope = CoroutineScope(Dispatchers.IO)

    private val channelPreferenceProvider = ChannelPreferenceProvider(
        directory = context.cacheDir.resolve("channel-preferences"),
        appVersion = publisher.versionCode
    )

    private val currentEpisodes = CurrentEpisodeStore(context)

    private val continueWatchingCondition = ContinueWatchingCondition.getInstance<Player>()

    override val player = MutableStateFlow<Player?>(null)
    override val size = MutableStateFlow(Rect())

    private val mediaCommand = MutableStateFlow<MediaCommand?>(null)
    private val playbackLifecycleMutex = Mutex()
    private val providerSessionState = ProviderPlaybackSessionState()
    private val providerSessionCloseQueue = ProviderSessionCloseQueue(ioCoroutineScope)
    private val playerLifecycleLock = Any()
    private var activePlayerListener: Player.Listener? = null
    private var activePlayerGeneration: Long? = null
    private var activeRequestHeaders: Map<String, String> = emptyMap()
    private var activeProviderPlayback = false
    private var activeProviderPlaybackAllowsCrossOrigin = false

    override val playlist: StateFlow<Playlist?> = mediaCommand.flatMapLatest { command ->
        when (command) {
            is MediaCommand.Common -> {
                val channel = channelRepository.get(command.channelId)
                channel?.let { playlistRepository.observe(it.playlistUrl) } ?: flow { }
            }

            is MediaCommand.XtreamEpisode -> {
                val channel = channelRepository.get(command.channelId)
                channel?.let {
                    playlistRepository
                        .observe(it.playlistUrl)
                        .map { prev -> prev?.copyXtreamSeries(channel) }
                } ?: flowOf(null)
            }

            null -> flowOf(null)
        }
    }
        .stateIn(
            scope = ioCoroutineScope,
            initialValue = null,
            started = SharingStarted.WhileSubscribed(5_000L)
        )

    override val channel: StateFlow<Channel?> = mediaCommand
        .onEach { timber.d("received media command: $it") }
        .flatMapLatest { command ->
            when (command) {
                is MediaCommand.Common -> channelRepository.observe(command.channelId)
                is MediaCommand.XtreamEpisode -> channelRepository
                    .observe(command.channelId)
                    .map { it?.copyXtreamEpisode(command.episode) }

                else -> flowOf(null)
            }
        }
        .stateIn(
            scope = ioCoroutineScope,
            initialValue = null,
            started = SharingStarted.WhileSubscribed(5_000L)
        )

    override val playbackState = MutableStateFlow<@Player.State Int>(Player.STATE_IDLE)
    override val playbackException = MutableStateFlow<PlaybackException?>(null)
    override val isPlaying = MutableStateFlow(false)
    override val isReconnecting = MutableStateFlow(false)
    private val episodes = EpisodeLists(playlistRepository::readEpisodesOrThrow)

    override val neighbours: StateFlow<Neighbours> = mediaCommand
        .flatMapLatest { command ->
            flow {
                emit(Neighbours())
                if (command != null) emit(neighboursOf(command))
            }
                .catch { timber.w(it, "neighbours unavailable") }
        }
        .stateIn(
            scope = ioCoroutineScope,
            initialValue = Neighbours(),
            started = SharingStarted.WhileSubscribed(5_000L)
        )

    /** What the TV shows, and what its remote's "next" leads to. */
    private var onTv: TvItem? = null
    private var nextOnTv: TvItem? = null
    private var isScreenVisible = false
    private val liveReconnectPolicy = LiveReconnectPolicy()
    private val quickEndingPolicy = QuickEndingPolicy()
    private var readyGeneration: Long? = null
    override val tracksGroups = MutableStateFlow<List<Tracks.Group>>(emptyList())

    private val playbackPosition = MutableStateFlow(-1L)
    private val playbackStateEvent = MutableStateFlow(
        PlaybackStateEvent(
            generation = 0L,
            state = Player.STATE_IDLE,
        )
    )

    init {
        mainCoroutineScope.launch {
            playbackStateEvent.collectLatest { event ->
                if (!providerSessionState.isCurrent(event.generation)) return@collectLatest
                timber.d("onPlaybackStateChanged: ${event.state}")
                when (event.state) {
                    Player.STATE_IDLE -> onPlaybackIdle()
                    Player.STATE_BUFFERING -> onPlaybackBuffering()
                    Player.STATE_READY -> onPlaybackReady(event.generation)
                    Player.STATE_ENDED -> onPlaybackEnded(event.generation)
                }
            }
        }
        mainCoroutineScope.launch {
            combine(player, isPlaying) { current, playing -> current.takeIf { playing } }
                .collectLatest { playing ->
                    playbackPosition.value = player.value?.currentPosition ?: -1L
                    while (playing != null) {
                        delay(1.seconds)
                        playbackPosition.value = playing.currentPosition
                    }
                }
        }
        mainCoroutineScope.launch {
            tvCast.session.drop(1).collect { changeScreen(isTv = it != null) }
        }
        mainCoroutineScope.launch {
            // Asking for episodes takes a while, and must not hold what the TV says next.
            tvCast.events.collect { event ->
                launch {
                    try {
                        onTvEvent(event)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        timber.w(e, "could not answer the TV")
                    }
                }
            }
        }
    }

    override suspend fun play(
        command: MediaCommand,
        applyContinueWatching: Boolean
    ) {
        quickEndingPolicy.reset()
        val generation = providerSessionState.beginGeneration()
        playbackStateEvent.value = PlaybackStateEvent(
            generation = generation.value,
            state = Player.STATE_IDLE,
        )
        closeProviderSessionAsync(
            session = generation.detachedSession,
            reason = ProviderPlaybackCloseReason.CHANNEL_CHANGED,
        )
        playbackLifecycleMutex.withLock {
            startPlayback(
                generation = generation.value,
                command = command,
                applyContinueWatching = applyContinueWatching,
            )
        }
    }

    private suspend fun startPlayback(
        generation: Long,
        command: MediaCommand,
        applyContinueWatching: Boolean,
    ) {
        timber.d("play")
        if (!providerSessionState.isCurrent(generation)) return
        releasePlayer()
        val commandAccepted = providerSessionState.runIfCurrent(generation) {
            mediaCommand.value = command
        }
        if (!commandAccepted) return
        val channel = when (command) {
            is MediaCommand.Common -> channelRepository.get(command.channelId)
            is MediaCommand.XtreamEpisode -> channelRepository
                .get(command.channelId)
                ?.copyXtreamEpisode(command.episode)
        }
        if (!providerSessionState.isCurrent(generation)) return
        // The screens do not offer it, but a shortcut or an open summary still can. The player's
        // screen, which sees what was asked for, tells why it does not play.
        if (channel != null && !channelRepository.contentRule.first().allows(channel)) return
        if (channel != null && tvCast.session.value != null) {
            playOnTv(generation, command, channel)
            return
        }
        if (channel != null) {
            channel.playlistUrl.providerAccountIdOrNull()?.let { accountId ->
                providerSessionCloseQueue.awaitDrained(accountId)
                if (!providerSessionState.isCurrent(generation)) return
            }
            val providerSource = subscriptionProviderRepository.resolvePlayback(channel.id)
            if (!providerSessionState.isCurrent(generation)) {
                closeProviderSessionAsync(
                    session = providerSource?.session,
                    reason = ProviderPlaybackCloseReason.CHANNEL_CHANGED,
                )
                return
            }
            val channelUrl = providerSource?.url
                ?: channel.url.takeUnless { url -> url == Channel.URL_DYNAMIC }
                ?: throw ProviderOperationException("Dynamic playback reference was not found")
            val attachment = providerSessionState.attach(
                generation = generation,
                session = providerSource?.session,
            )
            closeProviderSessionAsync(
                session = attachment.sessionToClose,
                reason = ProviderPlaybackCloseReason.CHANNEL_CHANGED,
            )
            if (!attachment.accepted) return
            val sourceAccepted = providerSessionState.runIfCurrent(generation) {
                activeRequestHeaders = providerSource?.headers.orEmpty()
                activeProviderPlayback = providerSource != null
                activeProviderPlaybackAllowsCrossOrigin =
                    providerSource?.allowCrossOriginRequests == true
            }
            if (!sourceAccepted) return
            try {
                val channelPreference = getChannelPreference(channelUrl)
                if (!providerSessionState.isCurrent(generation)) return
                val licenseType = channel.licenseType.orEmpty()
                val licenseKey = channel.licenseKey.orEmpty()

                ioCoroutineScope.launch {
                    runCatching { channelRepository.reportPlayed(channel.id) }
                }

                val playlist = playlistRepository.get(channel.playlistUrl)
                if (!providerSessionState.isCurrent(generation)) return
                val userAgent = getUserAgent(channelUrl, playlist)

                val chainAccepted = providerSessionState.runIfCurrent(generation) {
                    this.chain = channelPreference?.mineType
                        ?.let { MimetypeChain.Remembered(channelUrl, it) }
                        ?: MimetypeChain.Unspecified(channelUrl)
                }
                if (!chainAccepted) return

                timber.d("init mimetype chain: ${chain::class.simpleName}")

                if (channelUrl in onlyInSpareEngine) {
                    withContext(Dispatchers.Main) {
                        playInSpareEngine(
                            generation = generation,
                            url = channelUrl,
                            userAgent = userAgent,
                            startMs = 0L,
                            reason = PlaybackException(
                                "The main player cannot decode it",
                                null,
                                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                            ),
                        )
                    }
                    val sparePlayer = playerForGeneration(generation)
                    if (applyContinueWatching && sparePlayer != null) {
                        restoreContinueWatching(sparePlayer, channelUrl)
                    } else {
                        cwPosition.emit(-1L)
                    }
                    return
                }

                tryPlay(
                    generation = generation,
                    url = channelUrl,
                    userAgent = userAgent,
                    requestHeaders = activeRequestHeaders,
                    licenseType = licenseType,
                    licenseKey = licenseKey,
                    applyContinueWatching = applyContinueWatching
                )
            } catch (exception: Exception) {
                val failedSession = providerSessionState.detach(generation)
                withContext(NonCancellable) {
                    closeProviderSession(
                        session = failedSession,
                        reason = ProviderPlaybackCloseReason.PLAYBACK_FAILED,
                    )
                }
                if (providerSessionState.isCurrent(generation)) {
                    releasePlayer()
                }
                throw exception
            }
        }
    }

    private var extractor: MediaExtractorCompat? = null
    private suspend fun tryPlay(
        generation: Long,
        url: String = chain.url,
        userAgent: String? = getUserAgent(chain.url, playlist.value),
        requestHeaders: Map<String, String> = activeRequestHeaders,
        providerPlayback: Boolean = activeProviderPlayback,
        providerPlaybackAllowsCrossOrigin: Boolean = activeProviderPlaybackAllowsCrossOrigin,
        licenseType: String = channel.value?.licenseType.orEmpty(),
        licenseKey: String = channel.value?.licenseKey.orEmpty(),
        applyContinueWatching: Boolean
    ) {
        if (!providerSessionState.isCurrent(generation)) return
        val rtmp: Boolean = Url(url).protocol.name == "rtmp"

        val mimeType = when (val chain = chain) {
            is MimetypeChain.Remembered -> chain.mimeType
            is MimetypeChain.Trying -> chain.mimetype
            is MimetypeChain.Unspecified -> {
                val nextAccepted = providerSessionState.runIfCurrent(generation) {
                    this.chain = chain.next()
                }
                if (!nextAccepted) return
                return tryPlay(
                    generation = generation,
                    url = url,
                    userAgent = userAgent,
                    requestHeaders = requestHeaders,
                    providerPlayback = providerPlayback,
                    providerPlaybackAllowsCrossOrigin = providerPlaybackAllowsCrossOrigin,
                    licenseType = licenseType,
                    licenseKey = licenseKey,
                    applyContinueWatching = applyContinueWatching,
                )
            }

            is MimetypeChain.Unsupported -> throw UnsupportedOperationException()
        }

        timber.d("tryPlay, mimetype: $mimeType, rtmp: $rtmp")
        val dataSourceFactory = if (rtmp) {
            RtmpDataSource.Factory()
        } else {
            createHttpDataSourceFactory(
                url = url,
                userAgent = userAgent,
                requestHeaders = requestHeaders,
                providerPlayback = providerPlayback,
                providerPlaybackAllowsCrossOrigin = providerPlaybackAllowsCrossOrigin,
            )
        }
        val extractorsFactory = DefaultExtractorsFactory()
            .setTsExtractorFlags(
                FLAG_ALLOW_NON_IDR_KEYFRAMES or FLAG_DETECT_ACCESS_UNITS
            )
            .setConstantBitrateSeekingEnabled(true)
            .setConstantBitrateSeekingAlwaysEnabled(true)
        val mediaExtractor = MediaExtractorCompat(extractorsFactory, dataSourceFactory)
        val mediaSourceFactory = when (mimeType) {
            MimeTypes.APPLICATION_M3U8 -> HlsMediaSource.Factory(dataSourceFactory)
                .setAllowChunklessPreparation(false)
                .setExtractorFactory(DefaultHlsExtractorFactory())

            MimeTypes.APPLICATION_SS -> ProgressiveMediaSource.Factory(
                dataSourceFactory,
                extractorsFactory
            )

            MimeTypes.APPLICATION_RTSP -> RtspMediaSource.Factory()
                .setDebugLoggingEnabled(true)
                .setForceUseRtpTcp(true)
                .setSocketFactory(SSLs.TLSTrustAll.socketFactory)

            else -> DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
        }
        timber.d("media-source-factory: ${mediaSourceFactory::class.qualifiedName}")
        if (licenseType.isNotEmpty()) {
            val drmCallback = when {
                (licenseType in arrayOf(
                    Channel.LICENSE_TYPE_CLEAR_KEY,
                    Channel.LICENSE_TYPE_CLEAR_KEY_2
                )) && !licenseKey.startsWith("http") -> LocalMediaDrmCallback(licenseKey.toByteArray())

                else -> HttpMediaDrmCallback(
                    licenseKey,
                    dataSourceFactory
                )
            }
            val uuid = when (licenseType) {
                Channel.LICENSE_TYPE_CLEAR_KEY, Channel.LICENSE_TYPE_CLEAR_KEY_2 -> C.CLEARKEY_UUID
                Channel.LICENSE_TYPE_WIDEVINE -> C.WIDEVINE_UUID
                Channel.LICENSE_TYPE_PLAY_READY -> C.PLAYREADY_UUID
                else -> C.UUID_NIL
            }
            if (uuid != C.UUID_NIL && FrameworkMediaDrm.isCryptoSchemeSupported(uuid)) {
                val drmSessionManager = DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(uuid, FrameworkMediaDrm.DEFAULT_PROVIDER)
                    .setMultiSession(
                        licenseType !in arrayOf(
                            Channel.LICENSE_TYPE_CLEAR_KEY,
                            Channel.LICENSE_TYPE_CLEAR_KEY_2
                        )
                    )
                    .build(drmCallback)
                mediaSourceFactory.setDrmSessionManagerProvider { drmSessionManager }
            }
        }
        val playbackUrl = if (
            !activeProviderPlayback &&
            requestHeaders.isEmpty() &&
            (url.startsWith("http://") || url.startsWith("https://"))
        ) {
            withContext(Dispatchers.IO) {
                runCatching {
                    com.m3u.data.nativebridge.SmartIptvNative.ensureServerStarted()
                    com.m3u.data.nativebridge.SmartIptvNative.getProxyUrl(url)
                }.getOrDefault(url)
            }
        } else {
            url
        }
        val mediaItem = MediaItem.Builder()
            .setUri(playbackUrl)
            .apply {
                if (url.contains(".m3u8", ignoreCase = true)) {
                    setMimeType(MimeTypes.APPLICATION_M3U8)
                }
            }
            .build()
        if (playbackUrl != url) {
            mediaSourceFactory.setLoadErrorHandlingPolicy(PatientLoadErrorPolicy())
        }
        val mediaSource: MediaSource = mediaSourceFactory.createMediaSource(mediaItem)
        val preparedPlayer = preparePlayer(
            generation = generation,
            mediaSourceFactory = mediaSourceFactory,
            mediaSource = mediaSource,
            mediaExtractor = mediaExtractor,
        ) ?: return
        mainCoroutineScope.launch {
            if (!providerSessionState.isCurrent(generation)) return@launch
            if (applyContinueWatching) {
                restoreContinueWatching(preparedPlayer, url)
            } else {
                cwPosition.emit(-1L)
            }
        }
    }

    override suspend fun replay() {
        quickEndingPolicy.reset()
        val prev = mediaCommand.value
        val generation = providerSessionState.beginGeneration()
        replay(
            generation = generation,
            command = prev,
        )
    }

    private suspend fun replay(
        generation: ProviderPlaybackGeneration,
        command: MediaCommand?,
    ) {
        playbackStateEvent.value = PlaybackStateEvent(
            generation = generation.value,
            state = Player.STATE_IDLE,
        )
        closeProviderSessionAsync(
            session = generation.detachedSession,
            reason = ProviderPlaybackCloseReason.STOPPED,
        )
        playbackLifecycleMutex.withLock {
            if (command == null) {
                if (providerSessionState.isCurrent(generation.value)) {
                    releasePlayer()
                }
            } else {
                startPlayback(
                    generation = generation.value,
                    command = command,
                    applyContinueWatching = false,
                )
            }
        }
    }

    /** The TV was connected, disconnected or changed: what was playing goes on there from the same place. */
    private suspend fun changeScreen(isTv: Boolean) {
        val command = mediaCommand.value ?: return
        val current = player.value
        val channelUrl = chain.url
        if (current != null && channelUrl.isNotEmpty() && continueWatchingCondition.isStoringSupported(current)) {
            storeProgress(channelUrl, current.currentPosition, current.duration)
        }
        if (mediaCommand.value != command) return
        if (isTv || isScreenVisible) {
            runCatching { play(command) }
                .onFailure { timber.w(it, "could not go on after changing screens") }
        } else {
            releaseFromPhone()
        }
    }

    private suspend fun playOnTv(generation: Long, command: MediaCommand, channel: Channel) {
        val item = tvItemOf(command, channel)
        if (item == null) {
            providerSessionState.runIfCurrent(generation) {
                playbackException.value = PlaybackException("Only for the phone", null, ERROR_CODE_PHONE_ONLY)
            }
            return
        }
        withContext(Dispatchers.Main) {
            providerSessionState.runIfCurrent(generation) {
                tvCast.load(item.video)
                followTv(generation, item)
            }
        }
        cwPosition.emit(-1L)
        ioCoroutineScope.launch { runCatching { channelRepository.reportPlayed(channel.id) } }
    }

    /** @return null when only this phone can open the channel. */
    private suspend fun tvItemOf(command: MediaCommand, channel: Channel): TvItem? {
        val isOnlyForPhone = !channel.url.startsWith("http", ignoreCase = true) ||
            !channel.licenseType.isNullOrEmpty() ||
            channel.playlistUrl.providerAccountIdOrNull() != null
        if (isOnlyForPhone) return null
        val playlist = playlistRepository.get(channel.playlistUrl)
        val isLive = playlist?.source == PlaylistSource.Xtream && playlist.type == PlaylistSource.Xtream.TYPE_LIVE
        val id = when (command) {
            is MediaCommand.Common -> "${command.channelId}"
            is MediaCommand.XtreamEpisode -> "${command.channelId}/${command.episode.id}"
        }
        return TvItem(
            command = command,
            channelUrl = channel.url,
            video = TvVideo(
                id = id,
                title = channel.title,
                url = channel.url.substringBefore('|'),
                userAgent = getUserAgent(channel.url, playlist),
                live = isLive,
                resumeMs = if (isLive) 0L else getCwPosition(channel.url).coerceAtLeast(0L),
                goesOn = command is MediaCommand.XtreamEpisode,
            ),
        )
    }

    private suspend fun tvItemOf(command: MediaCommand): TvItem? {
        val channel = channelRepository.get(command.channelId) ?: return null
        if (!channelRepository.contentRule.first().allows(channel)) return null
        return tvItemOf(
            command = command,
            channel = when (command) {
                is MediaCommand.Common -> channel
                is MediaCommand.XtreamEpisode -> channel.copyXtreamEpisode(command.episode)
            },
        )
    }

    private fun followTv(generation: Long, item: TvItem) {
        synchronized(playerLifecycleLock) {
            val listener = createPlayerListener(generation)
            val tvPlayer = TvPlayer(tvCast, item.video, mainCoroutineScope)
            tvPlayer.addListener(listener)
            chain = MimetypeChain.Remembered(item.channelUrl, "")
            onTv = item
            nextOnTv = null
            activePlayerListener = listener
            activePlayerGeneration = generation
            player.value = tvPlayer
            handlePlaybackStateChanged(generation, tvPlayer.playbackState)
            handleIsPlayingChanged(generation, tvPlayer.isPlaying)
        }
    }

    private suspend fun onTvEvent(event: TvEvent) {
        val item = onTv ?: return
        when (event.kind) {
            TvEvent.WANTS_NEXT -> if (event.id == item.video.id) {
                // Without an answer the TV asks again later.
                val neighbours = runCatching { neighboursOf(item.command) }.getOrNull() ?: return
                val next = neighbours.next?.let { tvItemOf(it) }
                if (onTv !== item) return
                nextOnTv = next
                tvCast.setNext(item.video.id, next?.video)
            }

            TvEvent.WANTS_PREVIOUS -> if (event.id == item.video.id) {
                val previous = runCatching { neighboursOf(item.command) }.getOrNull()?.previous ?: return
                if (onTv === item) play(previous)
            }

            TvEvent.MOVED -> playbackLifecycleMutex.withLock {
                val next = nextOnTv?.takeIf { it.video.id == event.to } ?: return
                val generation = activePlayerGeneration ?: return
                if (onTv?.video?.id != event.from) return
                // A choice made on the phone meanwhile wins.
                val moved = providerSessionState.beginGenerationIfCurrent(generation) ?: return
                releasePlayer()
                mediaCommand.value = next.command
                followTv(moved.value, next)
                ioCoroutineScope.launch {
                    runCatching { channelRepository.reportPlayed(next.command.channelId) }
                    if (event.ended) finish(item)
                }
            }

            TvEvent.ENDED -> if (event.id == item.video.id) (player.value as? TvPlayer)?.end()

            TvEvent.TROUBLE -> playbackException.value = PlaybackException(
                event.message,
                null,
                when (event.message) {
                    "not_played" -> ERROR_CODE_TV_NOT_PLAYED
                    "not_fetched" -> ERROR_CODE_TV_NOT_FETCHED
                    else -> ERROR_CODE_TV_UNAVAILABLE
                },
            )
        }
    }

    private suspend fun finish(item: TvItem) {
        val preference = getChannelPreference(item.channelUrl) ?: ChannelPreference()
        addChannelPreference(item.channelUrl, preference.copy(cwPosition = -1L, finished = true))
        storeEpisodeProgress(item.command, finished = true)
    }

    /** What follows the episode that has just ended here, also from one season to another. */
    private suspend fun nextAfterEpisode(command: MediaCommand?): MediaCommand? {
        val ended = player.value ?: return null
        if (command !is MediaCommand.XtreamEpisode || !isEpisodeOver(ended.currentPosition, ended.duration)) {
            return null
        }
        return runCatching { neighboursOf(command) }
            .onFailure { timber.w(it, "could not go on") }
            .getOrNull()
            ?.next
    }

    /** After an episode comes the next one. The TV waits on the last picture meanwhile. */
    private suspend fun goOnAfter(item: TvItem) {
        val next = if (item.command is MediaCommand.XtreamEpisode) {
            runCatching { neighboursOf(item.command) }.getOrNull()?.next
        } else {
            null
        }
        if (next != null && onTv === item) play(next)
        finish(item)
    }

    private suspend fun neighboursOf(command: MediaCommand): Neighbours {
        val channel = channelRepository.get(command.channelId) ?: return Neighbours()
        return when (command) {
            is MediaCommand.Common -> channelRepository
                .observeAdjacentChannels(channel.id, channel.playlistUrl, channel.category)
                .first()
                .let { adjacent ->
                    Neighbours(
                        previous = adjacent.prevId?.let { MediaCommand.Common(it) },
                        next = adjacent.nextId?.let { MediaCommand.Common(it) },
                    )
                }

            is MediaCommand.XtreamEpisode -> {
                val around = episodes.around(channel, command.episode)
                Neighbours(
                    previous = around.first?.let { MediaCommand.XtreamEpisode(channel.id, it) },
                    next = around.second?.let { MediaCommand.XtreamEpisode(channel.id, it) },
                )
            }
        }
    }

    override fun onScreenVisible(isVisible: Boolean) {
        isScreenVisible = isVisible
        if (tvCast.session.value == null) pauseOrContinue(isVisible)
    }

    override fun release() {
        isScreenVisible = false
        if (tvCast.session.value == null) releaseFromPhone()
    }

    private fun releaseFromPhone() {
        timber.d("release")
        val generation = providerSessionState.beginGeneration()
        playbackStateEvent.value = PlaybackStateEvent(
            generation = generation.value,
            state = Player.STATE_IDLE,
        )
        closeProviderSessionAsync(
            session = generation.detachedSession,
            reason = ProviderPlaybackCloseReason.STOPPED,
        )
        releasePlayer()
    }

    private fun releasePlayer() {
        synchronized(playerLifecycleLock) {
            extractor = null
            activeRequestHeaders = emptyMap()
            activeProviderPlayback = false
            activeProviderPlaybackAllowsCrossOrigin = false
            mediaCommand.value = null
            size.value = Rect()
            playbackState.value = Player.STATE_IDLE
            isPlaying.value = false
            isReconnecting.value = false
            playbackException.value = null
            tracksGroups.value = emptyList()
            chain = MimetypeChain.Unsupported("")
            player.value?.let { activePlayer ->
                activePlayerListener?.let(activePlayer::removeListener)
                activePlayer.stop()
                activePlayer.release()
            }
            activePlayerListener = null
            activePlayerGeneration = null
            onTv = null
            nextOnTv = null
            player.value = null
        }
    }

    override fun clearCache() {
        cache.keys.forEach {
            cache.getCachedSpans(it).forEach { span ->
                cache.removeSpan(span)
            }
        }
    }

    override fun chooseTrack(group: TrackGroup, index: Int) {
        val currentPlayer = player.value ?: return
        val type = group.type
        val override = TrackSelectionOverride(group, index)
        currentPlayer.trackSelectionParameters = currentPlayer.trackSelectionParameters
            .buildUpon()
            .setOverrideForType(override)
            .setTrackTypeDisabled(type, false)
            .build()
    }

    override fun clearTrack(type: @C.TrackType Int) {
        val currentPlayer = player.value ?: return
        val builder = currentPlayer.trackSelectionParameters
            .buildUpon()
            .clearOverridesOfType(type)
        if (type == C.TRACK_TYPE_TEXT) {
            builder.setTrackTypeDisabled(type, true)
        } else {
            builder.setTrackTypeDisabled(type, false)
        }
        currentPlayer.trackSelectionParameters = builder.build()
    }

    override val cacheSpace: Flow<Long> = flow {
        while (true) {
            emit(cache.cacheSpace)
            delay(1.seconds)
        }
    }
        .flowOn(Dispatchers.IO)

    override suspend fun reloadThumbnail(channelUrl: String): Uri? {
        val channelPreference = getChannelPreference(channelUrl)
        return channelPreference?.thumbnail
    }

    private val thumbnailDir by lazy {
        context.cacheDir.resolve("thumbnails").apply {
            if (!exists()) {
                mkdirs()
            }
        }
    }

    override suspend fun syncThumbnail(channelUrl: String): Uri? = withContext(Dispatchers.IO) {
        val thumbnail = Codecs.getThumbnail(context, channelUrl.toUri()) ?: return@withContext null
        val filename = UUID.randomUUID().toString() + ".jpeg"
        val file = File(thumbnailDir, filename)
        while (!file.createNewFile()) {
            ensureActive()
            file.delete()
        }
        FileOutputStream(file).use {
            thumbnail.compress(Bitmap.CompressFormat.JPEG, 50, it)
        }
        val uri = file.toUri()
        addChannelPreference(
            channelUrl,
            getChannelPreference(channelUrl)?.copy(
                thumbnail = uri
            ) ?: ChannelPreference(thumbnail = uri)
        )
        uri
    }

    private fun createPlayer(
        mediaSourceFactory: MediaSource.Factory,
        listener: Player.Listener,
    ): ExoPlayer {
        val loadControl = SteadyLoadControl()
        return ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(mediaSourceFactory)
            .setRenderersFactory(renderersFactory)
            .setTrackSelector(createTrackSelector())
            .setSeekParameters(SeekParameters(SEEK_TOLERANCE_US, SEEK_TOLERANCE_US))
            .setSeekBackIncrementMs(10_000L)
            .setSeekForwardIncrementMs(10_000L)
            .setHandleAudioBecomingNoisy(true)
            // Only held while playing, for whoever goes on with the phone's screen off.
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        .apply {
            val attributes = AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build()
            setAudioAttributes(attributes, true)
            playWhenReady = true
            addListener(listener)
        }
    }

    private fun preparePlayer(
        generation: Long,
        mediaSourceFactory: MediaSource.Factory,
        mediaSource: MediaSource,
        mediaExtractor: MediaExtractorCompat,
    ): Player? {
        var result: Player? = null
        providerSessionState.runIfCurrent(generation) {
            synchronized(playerLifecycleLock) {
                val preparedPlayer = player.value as? ExoPlayer ?: run {
                    val listener = createPlayerListener(generation)
                    createPlayer(
                        mediaSourceFactory = mediaSourceFactory,
                        listener = listener,
                    ).also { createdPlayer ->
                        timber.d("player instance updated")
                        activePlayerListener = listener
                        activePlayerGeneration = generation
                        player.value = createdPlayer
                    }
                }
                if (activePlayerGeneration == generation) {
                    extractor = mediaExtractor
                    preparedPlayer.setMediaSource(mediaSource)
                    preparedPlayer.prepare()
                    result = preparedPlayer
                }
            }
        }
        return result
    }

    /** Known in this run of the app to fail in the main player, which is not made to try again. */
    private val onlyInSpareEngine = ConcurrentHashMap.newKeySet<String>()

    /** @return whether the spare engine takes over what the main player could not play. */
    private fun turnToSpareEngine(generation: Long, reason: PlaybackException): Boolean {
        val current = playerForGeneration(generation) as? ExoPlayer ?: return false
        val url = chain.url
        val isEligible = SpareEnginePolicy.isInstalled && SpareEnginePolicy.canOpen(
            url = url,
            isProtected = !channel.value?.licenseType.isNullOrEmpty(),
            isFromProvider = activeProviderPlayback,
        )
        if (!isEligible) return false
        val isLive = current.isCurrentMediaItemLive || current.duration == C.TIME_UNSET
        val startMs = if (isLive) 0L else current.currentPosition
        val userAgent = getUserAgent(url, playlist.value)
        timber.w("turning to the spare engine: ${reason.errorCodeName}")
        isReconnecting.value = true
        mainCoroutineScope.launch { playInSpareEngine(generation, url, userAgent, startMs, reason) }
        return true
    }

    private fun playInSpareEngine(
        generation: Long,
        url: String,
        userAgent: String?,
        startMs: Long,
        reason: PlaybackException,
    ) {
        providerSessionState.runIfCurrent(generation) {
            synchronized(playerLifecycleLock) {
                if (player.value is SparePlayer) return@runIfCurrent
                // Many accounts allow a single connection: the main player lets go of its own first.
                val previous = player.value
                val playWhenReady = previous?.playWhenReady ?: true
                previous?.let {
                    activePlayerListener?.let(it::removeListener)
                    it.stop()
                    it.release()
                }
                extractor = null
                player.value = null
                tracksGroups.value = emptyList()
                val sparePlayer = try {
                    SparePlayer(
                        context = context,
                        url = url.substringBefore('|'),
                        userAgent = userAgent,
                        startMs = startMs,
                        playWhenReady = playWhenReady,
                        reason = reason,
                    )
                } catch (error: LinkageError) {
                    timber.e(error, "the spare engine is not usable")
                    null
                } catch (error: IllegalStateException) {
                    timber.e(error, "the spare engine is not usable")
                    null
                }
                isReconnecting.value = false
                if (sparePlayer == null) {
                    onlyInSpareEngine -= url
                    playbackState.value = Player.STATE_IDLE
                    playbackException.value = reason
                    return@runIfCurrent
                }
                onlyInSpareEngine += url
                chain = MimetypeChain.Remembered(url, "")
                val listener = createPlayerListener(generation)
                sparePlayer.addListener(listener)
                activePlayerListener = listener
                activePlayerGeneration = generation
                playbackException.value = null
                player.value = sparePlayer
                handlePlaybackStateChanged(generation, sparePlayer.playbackState)
            }
        }
    }

    private fun createPlayerListener(generation: Long): Player.Listener =
        object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                handleVideoSizeChanged(generation, videoSize)
            }

            override fun onPlaybackStateChanged(state: Int) {
                handlePlaybackStateChanged(generation, state)
            }

            override fun onPlayerErrorChanged(exception: PlaybackException?) {
                handlePlayerErrorChanged(generation, exception)
            }

            override fun onTracksChanged(tracks: Tracks) {
                handleTracksChanged(generation, tracks)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                handleIsPlayingChanged(generation, isPlaying)
            }
        }

    private val renderersFactory: RenderersFactory by lazy {
        Codecs.createRenderersFactory(context)
    }

    private fun createTrackSelector(): TrackSelector {
        return DefaultTrackSelector(context).apply {
            setParameters(
                buildUponParameters()
                    // The quality follows the connection; forcing the highest one made it stall.
                    .setForceHighestSupportedBitrate(false)
            )
        }
    }

    private fun createHttpDataSourceFactory(
        url: String,
        userAgent: String?,
        requestHeaders: Map<String, String>,
        providerPlayback: Boolean,
        providerPlaybackAllowsCrossOrigin: Boolean,
    ): DataSource.Factory {
        val client = if (providerPlayback) {
            providerOkHttpClient.withProviderPlaybackHeaders(
                entryUrl = url,
                headers = requestHeaders,
                allowCrossOriginRequests = providerPlaybackAllowsCrossOrigin,
            )
        } else {
            okHttpClient
        }
        val upstream = OkHttpDataSource.Factory(client)
            .setUserAgent(userAgent)
        if (!providerPlayback) {
            upstream.setDefaultRequestProperties(requestHeaders)
        }
//        return if (cache) {
//            CacheDataSource.Factory()
//                .setUpstreamDataSourceFactory(upstream)
//                .setCache(cache)
//                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
//        }
        return upstream
    }

    private fun handleVideoSizeChanged(
        generation: Long,
        videoSize: VideoSize,
    ) {
        providerSessionState.runIfCurrent(generation) {
            timber.d("onVideoSizeChanged, [${videoSize.toRect()}]")
            size.value = videoSize.toRect()
        }
    }

    private fun handlePlaybackStateChanged(
        generation: Long,
        state: Int,
    ) {
        providerSessionState.runIfCurrent(generation) {
            if (state == Player.STATE_READY) {
                readyGeneration = generation
                quickEndingPolicy.onReady(generation)
                isReconnecting.value = false
            }
            // The player goes idle between tries; to the person it is still loading.
            playbackState.value = if (state == Player.STATE_IDLE && isReconnecting.value) {
                Player.STATE_BUFFERING
            } else {
                state
            }
            if (state == Player.STATE_ENDED) {
                closeProviderSessionAsync(
                    session = providerSessionState.detach(generation),
                    reason = ProviderPlaybackCloseReason.ENDED,
                )
            }
            playbackStateEvent.value = PlaybackStateEvent(
                generation = generation,
                state = state,
            )
        }
    }

    private fun handlePlayerErrorChanged(
        generation: Long,
        exception: PlaybackException?,
    ) {
        providerSessionState.runIfCurrent(generation) {
            if (exception != null && reconnect(generation, exception)) return@runIfCurrent
            if (exception != null && player.value is SparePlayer) {
                // Neither could play it; the next time starts over with the main one.
                onlyInSpareEngine -= chain.url
                playbackException.value = exception
                return@runIfCurrent
            }
            when (val errorCode = exception?.errorCode) {
                PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> {
                    timber.w("onPlayerErrorChanged, ERROR_CODE_BEHIND_LIVE_WINDOW, trying to replay")
                    playerForGeneration(generation)?.let {
                        it.seekToDefaultPosition()
                        it.prepare()
                    }
                }

                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED -> {
                    timber.w(
                        "onPlayerErrorChanged, ${PlaybackException.getErrorCodeName(errorCode)}"
                    )
                    when (val chain = chain) {
                        is MimetypeChain.Remembered -> {
                            ioCoroutineScope.launch {
                                val channelPreference = getChannelPreference(chain.url)
                                if (channelPreference != null) {
                                    addChannelPreference(
                                        chain.url,
                                        channelPreference.copy(mineType = null)
                                    )
                                }
                            }
                        }

                        else -> {}
                    }
                    if (chain.hasNext()) {
                        val next = chain.next()
                        chain = next
                        when (next) {
                            is MimetypeChain.Unsupported -> {
                                if (turnToSpareEngine(generation, exception)) return@runIfCurrent
                                playbackException.value = exception
                                closeProviderSessionForGenerationAsync(
                                    generation = generation,
                                    reason = ProviderPlaybackCloseReason.PLAYBACK_FAILED,
                                )
                            }

                            else -> mainCoroutineScope.launch {
                                tryPlay(
                                    generation = generation,
                                    applyContinueWatching = false,
                                )
                            }
                        }
                    }
                }

                PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> {
                    playbackException.value = exception
                    closeProviderSessionForGenerationAsync(
                        generation = generation,
                        reason = ProviderPlaybackCloseReason.PLAYBACK_FAILED,
                    )
                }

                else -> {
                    if (
                        exception != null &&
                        SpareEnginePolicy.canHelpWith(exception.errorCode) &&
                        turnToSpareEngine(generation, exception)
                    ) {
                        return@runIfCurrent
                    }
                    if (exception != null) {
                        timber.e(exception, PlaybackException.getErrorCodeName(exception.errorCode))
                        closeProviderSessionForGenerationAsync(
                            generation = generation,
                            reason = ProviderPlaybackCloseReason.PLAYBACK_FAILED,
                        )
                    }
                    playbackException.value = exception
                }
            }
        }
    }

    /**
     * Brings back a stream that dropped while playing: a channel at its live edge, a film where it
     * stopped. What never opened and provider sessions keep reporting the error at once.
     */
    private fun reconnect(generation: Long, exception: PlaybackException): Boolean {
        val current = playerForGeneration(generation)
        val isLive = current != null &&
            (current.isCurrentMediaItemLive || current.duration == C.TIME_UNSET)
        val wait = if (current != null && !activeProviderPlayback && readyGeneration == generation) {
            liveReconnectPolicy.nextDelay(exception.errorCode)
        } else {
            null
        }
        isReconnecting.value = wait != null
        if (wait == null) return false
        timber.w("stream dropped, trying again in $wait")
        mainCoroutineScope.launch {
            delay(wait)
            playerForGeneration(generation)?.let {
                if (isLive) it.seekToDefaultPosition()
                it.prepare()
            }
        }
        return true
    }

    private fun handleTracksChanged(
        generation: Long,
        tracks: Tracks,
    ) {
        providerSessionState.runIfCurrent(generation) {
            tracksGroups.value = tracks.groups
            if (player.value is ExoPlayer && SpareEnginePolicy.isMissingDecoder(tracks)) {
                turnToSpareEngine(
                    generation,
                    PlaybackException(
                        "There is no decoder for it",
                        null,
                        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                    ),
                )
            }
        }
    }

    private fun handleIsPlayingChanged(
        generation: Long,
        isPlaying: Boolean,
    ) {
        providerSessionState.runIfCurrent(generation) {
            this.isPlaying.value = isPlaying
            // The TV may bring back by itself what had failed.
            if (isPlaying && player.value is TvPlayer) playbackException.value = null
        }
    }

    private fun playerForGeneration(generation: Long): Player? =
        synchronized(playerLifecycleLock) {
            player.value.takeIf { activePlayerGeneration == generation }
        }

    override fun pauseOrContinue(value: Boolean) {
        player.value?.apply {
            if (!value) pause() else {
                playWhenReady = true
                prepare()
            }
        }
    }

    override fun updateSpeed(race: Float) {
        player.value?.apply {
            setPlaybackSpeed(race.coerceAtLeast(0.1f))
        }
    }

    override suspend fun recordVideo(uri: Uri) {
        withContext(Dispatchers.Main) {
            try {
                val currentPlayer = player.value ?: return@withContext
                val tracksGroup = currentPlayer.currentTracks.groups.first {
                    it.type == C.TRACK_TYPE_VIDEO
                } ?: return@withContext
                val formats = (0 until tracksGroup.length).mapNotNull {
                    if (!tracksGroup.isTrackSupported(it)) null
                    else tracksGroup.getTrackFormat(it)
                }
                    .mapNotNull { it.containerMimeType ?: it.sampleMimeType }
                val (mimeType, muxerFactory) = when {
                    formats.any { it in FragmentedMp4Muxer.SUPPORTED_VIDEO_SAMPLE_MIME_TYPES } -> {
                        val mimeType =
                            formats.first { it in FragmentedMp4Muxer.SUPPORTED_VIDEO_SAMPLE_MIME_TYPES }
                        val muxerFactory = InAppFragmentedMp4Muxer.Factory()
                        mimeType to muxerFactory
                    }

                    formats.any { it in Mp4Muxer.SUPPORTED_VIDEO_SAMPLE_MIME_TYPES } -> {
                        val mimeType =
                            formats.first { it in Mp4Muxer.SUPPORTED_VIDEO_SAMPLE_MIME_TYPES }
                        val muxerFactory = InAppMp4Muxer.Factory()
                        mimeType to muxerFactory
                    }

                    else -> {
                        timber.e("Failed to record frame, Unsupported video formats: $formats")
                        return@withContext
                    }
                }
                val transformer = Transformer.Builder(context)
                    .setMuxerFactory(muxerFactory)
                    .setVideoMimeType(mimeType)
                    .setEncoderFactory(
                        DefaultEncoderFactory.Builder(context.applicationContext)
                            .setEnableFallback(true)
//                        .setRequestedVideoEncoderSettings(
//                            VideoEncoderSettings.Builder()
//                                .
//                                .build()
//                        )
                            .build()
                    )
                    .addListener(
                        object : Transformer.Listener {
                            override fun onCompleted(
                                composition: Composition,
                                exportResult: ExportResult
                            ) {
                                super.onCompleted(composition, exportResult)
                                timber.d("transformer, onCompleted")
                            }

                            override fun onError(
                                composition: Composition,
                                exportResult: ExportResult,
                                exportException: ExportException
                            ) {
                                super.onError(composition, exportResult, exportException)
                                timber.e(exportException, "transformer, onError")
                            }

                            override fun onFallbackApplied(
                                composition: Composition,
                                originalTransformationRequest: TransformationRequest,
                                fallbackTransformationRequest: TransformationRequest
                            ) {
                                super.onFallbackApplied(
                                    composition,
                                    originalTransformationRequest,
                                    fallbackTransformationRequest
                                )
                            }
                        }
                    )
                    .build()

                withContext(Dispatchers.Main) {
                    transformer.start(
                        MediaItem.fromUri(chain.url),
                        uri.path.orEmpty()
                    )
                }
            } finally {
                timber.d("Record frame completed")
            }
        }
    }

    override val cwPosition = MutableSharedFlow<Long>(replay = 1)

    override suspend fun onResetPlayback(channelUrl: String) {
        cwPosition.emit(-1L)
        resetContinueWatching(channelUrl, ignorePositionCondition = true)
        val currentPlayer = player.value ?: return
        if (currentPlayer.isCommandAvailable(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)) {
            currentPlayer.seekToDefaultPosition()
        }
    }

    override suspend fun getCwPosition(channelUrl: String): Long {
        val channelPreference = getChannelPreference(channelUrl)
        return channelPreference?.cwPosition ?: -1L
    }

    /** @return whether only the credits are left. */
    private suspend fun storeProgress(channelUrl: String, position: Long, duration: Long): Boolean {
        val finished = isNearEnd(position, duration)
        val preference = getChannelPreference(channelUrl) ?: ChannelPreference()
        addChannelPreference(
            channelUrl,
            preference.copy(
                cwPosition = if (finished) -1L else position,
                duration = duration,
                finished = finished,
            )
        )
        return finished
    }

    override suspend fun getContinueProgress(channel: Channel): WatchProgress? {
        val episode = getCurrentEpisode(channel)
            ?: return getWatchProgress(channel.url)?.takeIf { it.position > 0L }
        val progress = getWatchProgress(channel.copyXtreamEpisode(episode).url) ?: WatchProgress(0L)
        return progress.copy(position = progress.position.coerceAtLeast(0L))
    }

    override suspend fun getEpisodeProgress(
        series: Channel,
        episodes: List<XtreamEpisodeInfo>,
    ): Map<String, WatchProgress> = withContext(Dispatchers.IO) {
        buildMap {
            episodes.forEach { episode ->
                val id = episode.id ?: return@forEach
                getWatchProgress(series.copyXtreamEpisode(episode).url)
                    ?.takeIf { it.finished || it.position > 0L }
                    ?.let { put(id, it) }
            }
        }
    }

    private suspend fun getWatchProgress(channelUrl: String): WatchProgress? =
        getChannelPreference(channelUrl)?.let { WatchProgress(it.cwPosition, it.duration, it.finished) }

    override suspend fun getCurrentEpisode(series: Channel): XtreamEpisodeInfo? =
        withContext(Dispatchers.IO) { currentEpisodes[series.url] }

    override suspend fun setCurrentEpisode(series: Channel, episode: XtreamEpisodeInfo?) {
        withContext(Dispatchers.IO) {
            if (currentEpisodes[series.url] != episode || currentEpisodes.isNew(series.url)) {
                currentEpisodes[series.url] = episode
            }
        }
    }

    /** @return false when it could not be found out what comes after a finished episode. */
    private suspend fun storeEpisodeProgress(command: MediaCommand?, finished: Boolean): Boolean {
        if (command !is MediaCommand.XtreamEpisode) return true
        val series = channelRepository.get(command.channelId) ?: return true
        if (!finished) {
            setCurrentEpisode(series, command.episode)
            return true
        }
        val next = try {
            episodes.around(series, command.episode).second
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            timber.w(e, "Episodes unavailable")
            return false
        }
        setCurrentEpisode(series, next)
        if (next == null) withContext(Dispatchers.IO) {
            currentEpisodes.finish(series.url, FinishedSeries(series.playlistUrl, command.episode))
        }
        return true
    }

    private suspend fun onPlaybackIdle() {}
    private suspend fun onPlaybackBuffering() {}

    private suspend fun onPlaybackReady(generation: Long) {
        if (!providerSessionState.isCurrent(generation)) return
        timber.d("onPlaybackReady, trying the playChain $chain")
        when (val chain = chain) {
            is MimetypeChain.Remembered -> {
                storeContinueWatching(chain.url)
            }

            is MimetypeChain.Trying -> {
                val channelPreference = getChannelPreference(chain.url)
                if (!providerSessionState.isCurrent(generation)) return
                addChannelPreference(
                    chain.url,
                    channelPreference?.copy(mineType = chain.mimetype)
                        ?: ChannelPreference(mineType = chain.mimetype)
                )
                storeContinueWatching(chain.url)
            }

            else -> {}
        }
    }

    private suspend fun onPlaybackEnded(generation: Long) {
        if (!providerSessionState.isCurrent(generation)) return
        onTv?.let { item ->
            // On its own: the next video changes the state that called this.
            mainCoroutineScope.launch {
                runCatching { goOnAfter(item) }.onFailure { timber.w(it, "could not go on") }
            }
            return
        }
        val channelUrl = chain.url
        val episode = mediaCommand.value
        val next = nextAfterEpisode(episode)
        if (!providerSessionState.isCurrent(generation)) return
        if (next != null) {
            resetContinueWatching(channelUrl)
            storeEpisodeProgress(episode, finished = true)
            // On its own: the next video changes the state that called this.
            mainCoroutineScope.launch {
                // A choice made meanwhile wins.
                if (providerSessionState.isCurrent(generation)) play(next)
            }
            return
        }
        if (
            settings[PreferencesKeys.RECONNECT_MODE] == ReconnectMode.RECONNECT &&
            providerSessionState.isCurrent(generation)
        ) {
            if (!quickEndingPolicy.shouldRepeat(generation)) {
                timber.w("the stream keeps ending as soon as it starts")
                providerSessionState.runIfCurrent(generation) {
                    playbackException.value = PlaybackException(
                        "The stream keeps ending as soon as it starts",
                        null,
                        ERROR_CODE_KEEPS_ENDING,
                    )
                }
                return
            }
            val command = mediaCommand.value
            mainCoroutineScope.launch {
                val replayGeneration = providerSessionState.beginGenerationIfCurrent(generation)
                    ?: return@launch
                replay(
                    generation = replayGeneration,
                    command = command,
                )
            }
        }
        if (
            channelUrl.isNotEmpty() &&
            providerSessionState.isCurrent(generation)
        ) {
            resetContinueWatching(channelUrl)
            storeEpisodeProgress(mediaCommand.value, finished = true)
        }
    }

    private fun closeProviderSessionForGenerationAsync(
        generation: Long,
        reason: ProviderPlaybackCloseReason,
    ) {
        closeProviderSessionAsync(
            session = providerSessionState.detach(generation),
            reason = reason,
        )
    }

    private fun closeProviderSessionAsync(
        session: ProviderPlaybackSession?,
        reason: ProviderPlaybackCloseReason,
    ) {
        if (session == null) return
        providerSessionCloseQueue.enqueue(session.accountId) {
            closeProviderSession(session, reason)
        }
    }

    private suspend fun closeProviderSession(
        session: ProviderPlaybackSession?,
        reason: ProviderPlaybackCloseReason,
    ) {
        if (session == null) return
        runCatching {
            subscriptionProviderRepository.closePlayback(session, reason)
        }.onFailure { exception ->
            timber.w(exception, "Failed to close provider playback session")
        }
    }

    @OptIn(FlowPreview::class)
    private suspend fun storeContinueWatching(channelUrl: String) {
        timber.d("start storeContinueWatching")
        // avoid memory leaks caused by loops
        fun checkContinueWatching(): Boolean {
            val currentPlayer = player.value ?: return false
            return continueWatchingCondition.isStoringSupported(currentPlayer)
        }
        if (!checkContinueWatching()) {
            timber.w("failed to storeContinueWatching, playback is not supported.")
            return
        }
        val command = mediaCommand.value
        var isEndStored = false
        playbackPosition
            .sample(5.seconds)
            .collect { newCwPosition ->
                timber.d("storeContinueWatching, received new position: $newCwPosition")
                if (newCwPosition == -1L) return@collect
                val duration = withContext(Dispatchers.Main) { player.value?.contentDuration ?: -1L }
                val finished = storeProgress(channelUrl, newCwPosition, duration)
                if (!finished || !isEndStored) {
                    isEndStored = storeEpisodeProgress(command, finished) && finished
                }
            }
    }

    private suspend fun restoreContinueWatching(player: Player, channelUrl: String) {
        val channelPreference = getChannelPreference(channelUrl)
        val cachedCwPosition = channelPreference?.cwPosition?.takeIf { it != -1L } ?: run {
            cwPosition.emit(-1L)
            return
        }
        withContext(Dispatchers.Main) {
            if (continueWatchingCondition.isRestoringSupported(player)) {
                timber.d("restoreContinueWatching, $cachedCwPosition")
                cwPosition.emit(cachedCwPosition)
                player.seekTo(cachedCwPosition)
            }
        }
    }

    private suspend fun resetContinueWatching(
        channelUrl: String,
        ignorePositionCondition: Boolean = false
    ) {
        timber.d("resetContinueWatching, channelUrl=$channelUrl, ignorePositionCondition=$ignorePositionCondition")
        val channelPreference = getChannelPreference(channelUrl)
        val player = this@PlayerManagerImpl.player.value
        withContext(Dispatchers.Main) {
            if (player != null && continueWatchingCondition.isResettingSupported(
                    player,
                    ignorePositionCondition
                )
            ) {
                val preference = channelPreference ?: ChannelPreference()
                addChannelPreference(
                    channelUrl,
                    preference.copy(
                        cwPosition = -1L,
                        // Starting over is the person's choice; otherwise it is the end that was reached.
                        finished = preference.finished && !ignorePositionCondition,
                    )
                )
            }
        }
    }

    private var chain: MimetypeChain = MimetypeChain.Unsupported("")

    /**
     * Get the kodi url options like this:
     * http://host[:port]/directory/file?a=b&c=d|option1=value1&option2=value2
     * Will get:
     * {option1=value1, option2=value2}
     *
     * https://kodi.wiki/view/HTTP
     */
    private fun String.readKodiUrlOptions(): Map<String, String?> {
        val index = this.indexOf('|')
        if (index == -1) return emptyMap()
        val options = this.drop(index + 1).split("&")
        return options
            .filter { it.isNotBlank() }
            .associate {
                val pair = it.split("=")
                val key = pair.getOrNull(0).orEmpty()
                val value = pair.getOrNull(1)
                key to value
            }
    }

    /**
     * Read user-agent appended to the channelUrl.
     * If there is no result from url, it will use playlist user-agent instead.
     */
    private fun getUserAgent(channelUrl: String, playlist: Playlist?): String? {
        val kodiUrlOptions = channelUrl.readKodiUrlOptions()
        val userAgent = kodiUrlOptions[KodiAdaptions.HTTP_OPTION_UA] ?: playlist?.userAgent
        return userAgent
    }

    private suspend fun getChannelPreference(channelUrl: String): ChannelPreference? {
        if (channelUrl.isEmpty()) return null
        return channelPreferenceProvider[channelUrl]
    }

    private suspend fun addChannelPreference(
        channelUrl: String,
        channelPreference: ChannelPreference
    ) {
        if (channelUrl.isEmpty()) return
        channelPreferenceProvider[channelUrl] = channelPreference
    }
}

fun VideoSize.toRect(): Rect {
    return Rect(0, 0, width, height)
}

private class TvItem(
    val command: MediaCommand,
    val channelUrl: String,
    val video: TvVideo,
)

private data class PlaybackStateEvent(
    val generation: Long,
    val state: @Player.State Int,
)

private sealed class MimetypeChain(val url: String) {
    class Remembered(
        url: String,
        val mimeType: String
    ) : MimetypeChain(url)

    class Unspecified(url: String) : MimetypeChain(url)
    class Trying(url: String, val mimetype: String) : MimetypeChain(url)
    class Unsupported(url: String) : MimetypeChain(url)

    companion object {
        fun ordersFor(url: String): Array<String> {
            val lower = url.lowercase()
            return when {
                lower.startsWith("rtsp://") -> arrayOf(
                    MimeTypes.APPLICATION_RTSP,
                    MimeTypes.APPLICATION_M3U8,
                    MimeTypes.APPLICATION_SS,
                )
                lower.contains(".m3u8") -> arrayOf(
                    MimeTypes.APPLICATION_M3U8,
                    MimeTypes.APPLICATION_SS,
                    MimeTypes.APPLICATION_MPD,
                )
                lower.contains(".mpd") -> arrayOf(
                    MimeTypes.APPLICATION_MPD,
                    MimeTypes.APPLICATION_M3U8,
                    MimeTypes.APPLICATION_SS,
                )
                lower.contains(".mp4") || lower.contains(".mkv") || lower.contains(".avi") ||
                    lower.contains(".mov") || lower.contains(".webm") || lower.contains(".flv") ||
                    lower.contains(".m4v") || lower.contains(".ts") -> arrayOf(
                    MimeTypes.VIDEO_MP4,
                    MimeTypes.APPLICATION_SS,
                    MimeTypes.APPLICATION_M3U8,
                    MimeTypes.APPLICATION_MPD,
                )
                else -> arrayOf(
                    MimeTypes.APPLICATION_M3U8,
                    MimeTypes.VIDEO_MP4,
                    MimeTypes.APPLICATION_SS,
                    MimeTypes.APPLICATION_MPD,
                    MimeTypes.APPLICATION_RTSP,
                )
            }
        }
    }

    override fun toString(): String = when (this) {
        is Unspecified -> "Unspecified[$url]"
        is Trying -> "Trying[$url, $mimetype]"
        is Remembered -> "Remembered[$url, $mimeType]"
        is Unsupported -> "Unsupported[$url]"
    }

    operator fun hasNext(): Boolean = this !is Unsupported

    operator fun next(): MimetypeChain {
        val orders = ordersFor(url)
        return when (this) {
            is Unspecified -> Trying(url, orders.first())
            is Trying -> {
                orders
                    .getOrNull(orders.indexOf(mimetype) + 1)
                    ?.let { Trying(url, it) }
                    ?: Unsupported(url)
            }

            is Remembered -> Unspecified(url)

            else -> throw IllegalArgumentException()
        }
    }
}

/** A whole picture this close to the chosen place is shown at once, instead of decoding up to the exact one. */
private const val SEEK_TOLERANCE_US = 2_000_000L
