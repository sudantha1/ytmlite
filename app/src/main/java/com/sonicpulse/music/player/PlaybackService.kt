package com.sonicpulse.music.player

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.metrolist.innertubex.extraction.AudioQuality
import com.metrolist.innertubex.sabr.findSabrProtocolException
import com.sonicpulse.music.MainActivity
import com.sonicpulse.music.data.AccountPrefs
import com.sonicpulse.music.data.LibraryDatabase
import com.sonicpulse.music.data.NetworkClient
import com.sonicpulse.music.data.ResolvedAudioStream
import com.sonicpulse.music.data.ResolvedVideoStream
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.SonicPulseEngine
import com.sonicpulse.music.data.VideoQuality
import com.sonicpulse.music.widget.SonicPulseWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private lateinit var player: ExoPlayer
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeStreams = ConcurrentHashMap<String, ResolvedAudioStream>()
    private val activeVideoStreams = ConcurrentHashMap<String, ResolvedVideoStream>()
    private val streamPool = ActiveStreamPool()
    private val retryCountByVideoId = ConcurrentHashMap<String, Int>()

    private var offloadEnabled = false
    private var stallWatchdogJob: Job? = null
    private var watchtimeJob: Job? = null
    private var persistenceJob: Job? = null
    private var sleepFadeJob: Job? = null
    private var videoSwitchJob: Job? = null
    private var backgroundPrefetchJob: Job? = null
    private var reportedStartVideoId: String? = null

    /** True only while the persisted queue is being replayed into a cold player. */
    @Volatile private var restoringQueue = false

    @Volatile
    private var restoreGuardUntilMs = 0L

    /** Guard window around in-place Song <-> Video / Quality item replacements on the active track. */
    @Volatile
    private var swappingMediaModeUntilMs = 0L

    private var appliedAudioQuality = AudioQuality.AUTO
    private var appliedVideoQuality = VideoQuality.DEFAULT

    private fun isSwappingMediaMode(): Boolean = System.currentTimeMillis() < swappingMediaModeUntilMs

    /**
     * Player state callbacks are normally delivered synchronously, but a queued one can also land
     * after `setMediaItems` returned. The short time window keeps the "this is not a new listen"
     * guard correct for both deliveries so restoring never inflates history/play counts.
     */
    private fun beginRestoreGuard() {
        restoringQueue = true
        restoreGuardUntilMs = System.currentTimeMillis() + RESTORE_GUARD_MS
    }

    private fun endRestoreGuard() {
        restoringQueue = false
    }

    private fun isRestoringQueue(): Boolean =
        restoringQueue || System.currentTimeMillis() < restoreGuardUntilMs
    @Volatile private var radioContinuation: String? = null
    @Volatile private var isLoadingRadio = false
    @Volatile private var radioGeneration = 0L
    private var radioLoadJob: Job? = null

    /** Invalidate in-flight recommendations whenever the user replaces the queue. */
    private fun resetRadioQueueState() {
        radioGeneration++
        radioContinuation = null
        isLoadingRadio = false
        radioLoadJob?.cancel()
        radioLoadJob = null
    }

    override fun onCreate() {
        super.onCreate()
        AccountPrefs.init(applicationContext)
        DirectAudioCache.init(applicationContext)
        SonicPulseEngine.init(applicationContext)

        val upstreamFactory = SonicPulseDataSource.Factory(
            applicationContext,
            activeStreams,
            streamPool
        )
        val mediaSourceFactory = SonicPulseMediaSourceFactory(
            appContext = applicationContext,
            dataSourceFactory = upstreamFactory,
            streamPool = streamPool
        )

        // Start as soon as the first playable audio is ready, then build a meaningful reserve.
        // A tiny rebuffer threshold made slow/variable links repeatedly stall a moment after start.
        // Keep startup latency low while requiring a few seconds of reserve before resuming from a stall.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 20_000,
                /* maxBufferMs = */ 40_000,
                /* bufferForPlaybackMs = */ 150,
                /* bufferForPlaybackAfterRebufferMs = */ 1_000
            )
            // Keep recently played media so short rewinds don't go back to the network.
            .setBackBuffer(/* backBufferDurationMs = */ 15_000, /* retainBackBufferFromKeyframe = */ true)
            .build()

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val renderersFactory = SoundRenderersFactory(this).apply {
            setEnableDecoderFallback(true)
        }

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            // Owns the audio sink so the Effects tab has a real PCM stage to work on.
            .setRenderersFactory(renderersFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        // Offload bypasses audio processors, so a restored "effects on" preference has to win here —
        // otherwise the EQ would stay silent until the user touched the tab again.
        SoundState.init(applicationContext)
        applyAudioOffload(
            enabled = AccountPrefs.audioOffloadFailedBuild != Build.FINGERPRINT &&
                !SoundState.active && !VideoPlaybackState.isVideoMode.value
        )

        // Bind NowPlayingActivity's TextureView directly to ExoPlayer in-process on the main thread.
        // Crucially, detaching the TextureView when collapsing to Mini Player does NOT disable
        // C.TRACK_TYPE_VIDEO or replace the MediaItem — ExoPlayer swaps seamlessly to its 1x1
        // PlaceholderSurface and back in <2 ms so Mini Player <-> Full Player never reloads!
        VideoPlaybackState.registerPlayerSurfaceBinder { attachView, clearView ->
            if (clearView != null) {
                runCatching { player.clearVideoTextureView(clearView) }
            }
            if (attachView != null) {
                runCatching { player.setVideoTextureView(attachView) }
            }
        }

        serviceScope.launch(Dispatchers.Main) {
            VideoPlaybackState.surfaceAttached.collect { attached ->
                if (attached) {
                    val item = player.currentMediaItem
                    if (item != null) {
                        if (VideoPlaybackState.isVideoMode.value && !VideoPlaybackState.isVideoMediaItem(item)) {
                            switchCurrentTrackMediaMode(wantVideo = true, userInitiated = false)
                        } else if (!VideoPlaybackState.isVideoMode.value && player.playbackState == Player.STATE_READY) {
                            scheduleCalmPostReadyPrefetch()
                        }
                    }
                }
            }
        }

        SleepTimerManager.bindPauseAction {
            player.pause()
        }

        // The optional fade. remainingMs moves whenever a timer is armed, ticks while it counts down
        // and lands on 0 when it is cancelled or fires, which makes it a cheap signal for whether a
        // volume ramp should be running; the ramp itself reads the player, so it can serve both the
        // timed mode and end-of-song. When nothing is fading the player is handed back full volume —
        // leaving it at a ramped level would silently quiet everything the user plays next.
        serviceScope.launch {
            SleepTimerManager.remainingMs.collect {
                updateSleepFade()
                if (!SleepTimerManager.isActive) restoreVolumeAfterFade()
            }
        }

        // Catch silent hardware offload sink/codec failures on MIUI/HyperOS/ColorOS/etc.
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioSinkError(
                eventTime: AnalyticsListener.EventTime,
                audioSinkError: Exception
            ) {
                Log.w(TAG, "AudioSinkError: ${audioSinkError.message}")
                if (offloadEnabled) {
                    disableOffloadAndRecover()
                }
            }

            override fun onAudioCodecError(
                eventTime: AnalyticsListener.EventTime,
                audioCodecError: Exception
            ) {
                Log.w(TAG, "AudioCodecError: ${audioCodecError.message}")
                if (offloadEnabled) {
                    disableOffloadAndRecover()
                }
            }
        })

        player.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    VideoPlaybackState.updateRenderedDimensions(videoSize.width, videoSize.height)
                }
            }

            override fun onRenderedFirstFrame() {
                VideoPlaybackState.markFirstFrameRendered()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                VideoPlaybackState.livePlaybackPositionMs = newPosition.positionMs.coerceAtLeast(0L)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // An in-place Song <-> Video or VideoQuality swap on the same track must not wipe
                // the infinite radio continuation token or double-count listening history.
                if (isSwappingMediaMode()) {
                    VideoPlaybackState.livePlaybackPositionMs = player.currentPosition.coerceAtLeast(0L)
                    if (player.playWhenReady) armStallWatchdog()
                    return
                }
                // Autoplay passes over disliked songs and blocked artists; picking one by hand still plays it.
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && mediaItem != null &&
                    player.hasNextMediaItem() && com.sonicpulse.music.data.BlockedStore.isBlocked(
                        SongItem.extractVideoId(mediaItem.mediaId),
                        mediaItem.mediaMetadata.artist?.toString().orEmpty()
                    )
                ) {
                    player.seekToNextMediaItem()
                    return
                }
                backgroundPrefetchJob?.cancel()
                VideoPlaybackState.livePlaybackPositionMs = 0L

                // setMediaItems() replaces a queue before the UI's follow-up custom command
                // is necessarily delivered. Invalidate old radio fetches at the player event.
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
                    resetRadioQueueState()
                }
                val sleepTimerExpired = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO &&
                    SleepTimerManager.onCurrentSongEnded()
                reportedStartVideoId = null
                watchtimeJob?.cancel()
                refreshNotificationButtons()
                syncWidget()
                // Cold-start restore replays the previous queue. It is NOT a new listen, so it
                // must not bump play_count / push YouTube Music history or pre-fetch streams.
                if (isRestoringQueue()) return
                mediaItem?.let { recordHistory(it) }
                if (player.playWhenReady) {
                    armStallWatchdog()
                }
                persistPlaybackState(full = true)
                if (!sleepTimerExpired) ensureInfiniteQueueIfNeeded(force = false)

                // If Video Mode is active, immediately switch the newly selected track into Video
                // Mode (even while collapsed to Mini Player!) so expanding Full Player later is 0ms.
                // All non-essential prefetches wait until STATE_READY so current playback has 100% bandwidth.
                if (mediaItem != null) {
                    val isVideoItem = VideoPlaybackState.isVideoMediaItem(mediaItem)
                    if (VideoPlaybackState.isVideoMode.value) {
                        if (!isVideoItem ||
                            VideoPlaybackState.activeVideo.value?.songVideoId !=
                            VideoPlaybackState.canonicalSongId(mediaItem) ||
                            VideoPlaybackState.extractQuality(mediaItem) != AccountPrefs.videoQuality
                        ) {
                            switchCurrentTrackMediaMode(wantVideo = true, userInitiated = false)
                        }
                    } else if (isVideoItem) {
                        switchCurrentTrackMediaMode(wantVideo = false, userInitiated = false)
                    }
                }
                releaseIdleStreams()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                VideoPlaybackState.livePlaybackPositionMs = player.currentPosition.coerceAtLeast(0L)
                syncWidget()
                updatePersistenceTicker()
                if (isPlaying) {
                    scheduleWatchtimeReporting()
                    armStallWatchdog()
                } else {
                    watchtimeJob?.cancel()
                    if (!player.playWhenReady) {
                        stallWatchdogJob?.cancel()
                    }
                    // Pause/stop is exactly where the user left off — bank it immediately.
                    if (!isRestoringQueue()) persistPlaybackState(full = true)
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) {
                    armStallWatchdog()
                } else {
                    stallWatchdogJob?.cancel()
                }
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                refreshNotificationButtons()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val endedBySleepTimer = playbackState == Player.STATE_ENDED &&
                    SleepTimerManager.onCurrentSongEnded()
                when (playbackState) {
                    Player.STATE_READY -> {
                        val currentItem = player.currentMediaItem ?: return
                        val mediaId = currentItem.mediaId
                        val videoId = SongItem.extractVideoId(mediaId)
                        VideoPlaybackState.livePlaybackPositionMs = player.currentPosition.coerceAtLeast(0L)
                        retryCountByVideoId.remove(videoId)
                        VideoPlaybackState.extractTargetVideoId(currentItem)?.let { targetVid ->
                            retryCountByVideoId.remove("video:$targetVid")
                            activeVideoStreams[targetVid]?.let { vStream ->
                                SonicPulseEngine.streamResolver.reportPlaybackSuccess(vStream.profileId)
                            }
                        }
                        activeStreams[videoId]?.let { stream ->
                            SonicPulseEngine.streamResolver.reportPlaybackSuccess(stream.profileId)
                            reportPlaybackStartIfNeeded(stream)
                        }
                        if (!isRestoringQueue()) {
                            persistPlaybackState(full = false)
                            scheduleCalmPostReadyPrefetch()
                        }
                        if (player.playWhenReady) {
                            armStallWatchdog()
                        }
                    }

                    Player.STATE_BUFFERING -> {
                        if (player.playWhenReady) {
                            armStallWatchdog()
                        }
                    }

                    Player.STATE_IDLE, Player.STATE_ENDED -> {
                        stallWatchdogJob?.cancel()
                        watchtimeJob?.cancel()
                        if (playbackState == Player.STATE_ENDED && player.mediaItemCount > 0 && !endedBySleepTimer) {
                            persistPlaybackState(full = true)
                            ensureInfiniteQueueIfNeeded(force = true, autoPlayWhenAppended = true)
                        }
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                stallWatchdogJob?.cancel()
                handlePlayerError(error)
            }
        })

        val openAppIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val sessionCallback = object : MediaSession.Callback {
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ): MediaSession.ConnectionResult {
                val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                    .buildUpon()
                    .add(CMD_TOGGLE_FAVORITE)
                    .add(CMD_TOGGLE_REPEAT)
                    .add(CMD_REFRESH_CONTROLS)
                    .add(CMD_LOAD_MORE_QUEUE)
                    .add(CMD_RESET_RADIO_STATE)
                    .add(CMD_APPLY_SETTINGS)
                    .add(CMD_SET_SOUND)
                    .add(CMD_SET_VIDEO_MODE)
                    .build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .build()
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle
            ): ListenableFuture<SessionResult> {
                when (customCommand.customAction) {
                    ACTION_TOGGLE_FAVORITE -> {
                        val item = player.currentMediaItem
                        if (item != null) {
                            val song = mediaItemToSong(item)
                            serviceScope.launch {
                                val liked = LibraryDatabase.get(applicationContext).toggleFavorite(song)
                                runCatching { SonicPulseEngine.syncLikeToYouTube(song.videoId, liked) }
                                withContext(Dispatchers.Main) {
                                    refreshNotificationButtons()
                                }
                            }
                        }
                    }

                    ACTION_TOGGLE_REPEAT -> {
                        val nextMode = when (player.repeatMode) {
                            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                            else -> Player.REPEAT_MODE_OFF
                        }
                        player.repeatMode = nextMode
                        refreshNotificationButtons()
                    }

                    ACTION_REFRESH_CONTROLS -> {
                        refreshNotificationButtons()
                    }

                    ACTION_RESET_RADIO_STATE -> resetRadioQueueState()

                    ACTION_LOAD_MORE_QUEUE -> {
                        ensureInfiniteQueueIfNeeded(force = true)
                    }

                    ACTION_APPLY_SETTINGS -> applyUserSettings()
                    ACTION_SET_SOUND -> applySoundChain()
                    ACTION_SET_VIDEO_MODE -> {
                        val wantVideo = args.getBoolean(EXTRA_WANT_VIDEO, false)
                        switchCurrentTrackMediaMode(wantVideo = wantVideo, userInitiated = true)
                    }
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
        }

        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(pendingIntent)
            .setCallback(sessionCallback)
            .build()

        appliedAudioQuality = AccountPrefs.audioQuality
        appliedVideoQuality = AccountPrefs.videoQuality
        refreshNotificationButtons()
        syncWidget()
        restoreLastQueue()
        updatePersistenceTicker()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_WIDGET_PLAY_PAUSE -> {
                if (player.mediaItemCount > 0) {
                    if (player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)) {
                        player.pause()
                    } else {
                        if (player.playbackState == Player.STATE_IDLE) player.prepare()
                        if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition()
                        player.play()
                    }
                } else {
                    val launch = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(launch)
                }
            }
            ACTION_WIDGET_NEXT -> if (player.hasNextMediaItem()) player.seekToNextMediaItem()
            ACTION_WIDGET_PREV -> if (player.hasPreviousMediaItem()) player.seekToPreviousMediaItem() else player.seekTo(0L)
            // Settings screen changed the stream quality / cache budget.
            ACTION_APPLY_SETTINGS -> applyUserSettings()
        }
        return super.onStartCommand(intent, flags, startId)
    }

    /**
     * Runs non-essential prefetches (next track audio + optional instant 360p video prewarm)
     * strictly AFTER the active track reaches [Player.STATE_READY], one step at a time, so
     * active playback startup never competes for network bandwidth or BotGuard PoToken minting.
     */
    private fun scheduleCalmPostReadyPrefetch() {
        backgroundPrefetchJob?.cancel()
        val currentItem = runCatching { player.currentMediaItem }.getOrNull() ?: return
        val currentSong = mediaItemToSong(currentItem)
        val nextIndex = player.currentMediaItemIndex + 1
        val nextSong = if (nextIndex in 0 until player.mediaItemCount) {
            mediaItemToSong(player.getMediaItemAt(nextIndex))
        } else {
            null
        }
        val expectedCanonicalId = currentSong.videoId

        backgroundPrefetchJob = serviceScope.launch {
            delay(1_800L)
            val stillSameAndReady = withContext(Dispatchers.Main) {
                val live = player.currentMediaItem
                live != null &&
                    VideoPlaybackState.canonicalSongId(live) == expectedCanonicalId &&
                    player.playbackState == Player.STATE_READY
            }
            if (!stillSameAndReady) return@launch

            if (nextSong != null && nextSong.videoId.isNotBlank()) {
                runCatching {
                    val effective = com.sonicpulse.music.data.NetworkQualityMonitor.resolveEffectiveQuality(
                        AccountPrefs.audioQuality
                    )
                    SonicPulseEngine.streamResolver.resolve(
                        videoId = nextSong.videoId,
                        audioQuality = effective
                    )
                }
            }

            delay(650L)
            if (VideoPlaybackState.isVideoMode.value) {
                if (nextSong != null && nextSong.videoId.isNotBlank()) {
                    runCatching { SonicPulseEngine.prewarmVideo(nextSong, AccountPrefs.videoQuality) }
                }
            } else if (VideoPlaybackState.surfaceAttached.value) {
                val cp = runCatching { SonicPulseEngine.resolveVideoCounterpart(currentSong) }.getOrNull()
                if (cp != null) {
                    // Resolve the selected quality ahead of time so tapping Video starts at once.
                    runCatching {
                        SonicPulseEngine.streamResolver.resolveVideo(cp.videoId, AccountPrefs.videoQuality)
                    }
                }
            }
        }
    }

    /**
     * Pushes the sound chain state onto the player.
     *
     * The processor reads [SoundState] directly on the playback thread, so only two things need doing
     * here: re-apply tempo/pitch, and — on the first switch-on — leave hardware audio offload behind.
     * Offload hands encoded buffers straight to the DSP path and no audio processors run there, so the
     * current track has to be re-prepared once before the EQ is audible. Going the other way needs no
     * restart: the preference simply lets the next track use the hardware path again.
     */
    private fun applySoundChain() {
        SoundState.init(applicationContext)
        runCatching { player.playbackParameters = SoundState.playbackParameters() }
        if (SoundState.active && offloadEnabled) {
            applyAudioOffload(false)
            restartCurrentTrack(
                runCatching { player.currentMediaItem }.getOrNull(),
                AccountPrefs.audioQuality
            )
        }
    }

    private fun applyAudioOffload(enabled: Boolean) {
        offloadEnabled = enabled
        val mode = if (enabled) {
            TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED
        } else {
            TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
        }
        val offloadPrefs = TrackSelectionParameters.AudioOffloadPreferences.Builder()
            .setAudioOffloadMode(mode)
            .setIsGaplessSupportRequired(false)
            .setIsSpeedChangeSupportRequired(false)
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setAudioOffloadPreferences(offloadPrefs)
            .build()
    }

    private fun disableOffloadAndRecover() {
        AccountPrefs.audioOffloadFailedBuild = Build.FINGERPRINT
        applyAudioOffload(enabled = false)
        val idx = player.currentMediaItemIndex
        val pos = player.currentPosition.coerceAtLeast(0L)
        if (idx >= 0 && player.mediaItemCount > 0) {
            player.seekTo(idx, pos)
            player.prepare()
            player.play()
        }
    }

    /**
     * Watches only during active start/buffering transitions — immediately exits once audio
     * position advances smoothly (zero polling overhead during normal playback or pause).
     * Fixes the "downloads from YouTube (speed spikes) yet never plays" stall!
     */
    private fun armStallWatchdog() {
        stallWatchdogJob?.cancel()
        val item = player.currentMediaItem ?: return
        val videoId = SongItem.extractVideoId(item.mediaId)
        val startPos = player.currentPosition
        val startIndex = player.currentMediaItemIndex

        stallWatchdogJob = serviceScope.launch(Dispatchers.Main) {
            delay(1_500L)
            if (player.currentMediaItem?.mediaId != item.mediaId || !player.playWhenReady) return@launch
            if (player.isPlaying && player.currentPosition > startPos + 250L) return@launch

            // Give slow networks / cold BotGuard PoToken minting up to 16s total before declaring a stall
            delay(14_500L)
            if (player.currentMediaItem?.mediaId != item.mediaId || !player.playWhenReady) return@launch
            val advanced = player.currentPosition > startPos + 250L
            if (advanced) return@launch

            val isStuckBuffering = player.playbackState == Player.STATE_BUFFERING
            val isSilentPlayingStall = player.playbackState == Player.STATE_READY && player.isPlaying
            if (!isStuckBuffering && !isSilentPlayingStall) return@launch

            val activeItem = player.currentMediaItem ?: return@launch
            if (VideoPlaybackState.isVideoMediaItem(activeItem)) {
                val targetVid = VideoPlaybackState.extractTargetVideoId(activeItem).orEmpty()
                val retryKey = "video:$targetVid"
                val vAttempts = (retryCountByVideoId[retryKey] ?: 0) + 1
                retryCountByVideoId[retryKey] = vAttempts
                val failedVideo = activeVideoStreams[targetVid]
                withContext(Dispatchers.IO) {
                    streamPool.evict(targetVid)
                    SonicPulseEngine.streamResolver.reportVideoPlaybackFailure(
                        videoId = targetVid,
                        clientName = failedVideo?.clientName,
                        profileId = failedVideo?.profileId,
                        httpStatus = null,
                        isSabrAttestation = failedVideo is ResolvedVideoStream.SabrMerged
                    )
                }
                if (vAttempts <= 2) {
                    switchCurrentTrackMediaMode(wantVideo = true, userInitiated = false, forceReloadVideo = true)
                } else {
                    VideoPlaybackState.postMessage("Video connection slow · switched to audio")
                    switchCurrentTrackMediaMode(wantVideo = false, userInitiated = false)
                }
                return@launch
            }

            Log.w(
                TAG,
                "Playback stall detected for $videoId (state=${player.playbackState}, pos=${player.currentPosition}, offload=$offloadEnabled)"
            )

            // 1. If playing silently at STATE_READY with hardware offload, disable offload first!
            if (isSilentPlayingStall && offloadEnabled) {
                disableOffloadAndRecover()
                return@launch
            }

            // 2. Otherwise evict pooled stream, penalize stuck client, and switch to next InnerTubeX client
            val attempts = (retryCountByVideoId[videoId] ?: 0) + 1
            if (attempts > MAX_CLIENT_RETRIES) return@launch
            retryCountByVideoId[videoId] = attempts

            val failedStream = activeStreams[videoId]
            withContext(Dispatchers.IO) {
                streamPool.evict(videoId)
                DirectAudioCache.evict(videoId)
                SonicPulseEngine.streamResolver.reportPlaybackFailure(
                    videoId = videoId,
                    clientName = failedStream?.clientName,
                    profileId = failedStream?.profileId,
                    httpStatus = null,
                    isSabrAttestation = failedStream?.isSabr == true
                )
            }

            if (player.currentMediaItem?.mediaId == item.mediaId && player.playWhenReady) {
                player.seekTo(startIndex, startPos.coerceAtLeast(0L))
                player.prepare()
                player.play()
            }
        }
    }

    private fun reportPlaybackStartIfNeeded(stream: ResolvedAudioStream) {
        if (!AccountPrefs.isLoggedIn()) return
        if (reportedStartVideoId == stream.videoId) return
        reportedStartVideoId = stream.videoId
        serviceScope.launch {
            runCatching { SonicPulseEngine.reportPlaybackStart(stream) }
        }
    }

    private fun scheduleWatchtimeReporting() {
        watchtimeJob?.cancel()
        if (!AccountPrefs.isLoggedIn()) return
        val item = player.currentMediaItem ?: return
        val videoId = SongItem.extractVideoId(item.mediaId)
        val startMs = player.currentPosition.coerceAtLeast(0L)
        watchtimeJob = serviceScope.launch {
            delay(10_000L)
            val stream = activeStreams[videoId] ?: return@launch
            val currentPosMs = withContext(Dispatchers.Main) {
                if (player.currentMediaItem?.mediaId == item.mediaId && player.isPlaying) {
                    player.currentPosition
                } else {
                    -1L
                }
            }
            if (currentPosMs > startMs) {
                val startSec = String.format(java.util.Locale.US, "%.1f", startMs / 1000.0)
                val endSec = String.format(java.util.Locale.US, "%.1f", currentPosMs / 1000.0)
                runCatching {
                    SonicPulseEngine.reportWatchtime(
                        stream = stream,
                        startTimeSec = startSec,
                        endTimeSec = endSec,
                        currentMediaTimeSec = endSec,
                        realTimeSec = "10.0",
                        final = false
                    )
                }
            }
        }
    }

    private fun handlePlayerError(error: PlaybackException) {
        val currentItem = player.currentMediaItem ?: return
        val currentIndex = player.currentMediaItemIndex
        val videoId = SongItem.extractVideoId(currentItem.mediaId)

        if (VideoPlaybackState.isVideoMediaItem(currentItem)) {
            val targetVid = VideoPlaybackState.extractTargetVideoId(currentItem).orEmpty()
            val retryKey = "video:$targetVid"
            val vAttempts = (retryCountByVideoId[retryKey] ?: 0) + 1
            retryCountByVideoId[retryKey] = vAttempts
            val httpCode = findHttpStatusCode(error)
            val isSabrAttestation = error.findSabrProtocolException() != null
            val failedVideo = activeVideoStreams[targetVid]

            serviceScope.launch {
                streamPool.evict(targetVid)
                SonicPulseEngine.streamResolver.reportVideoPlaybackFailure(
                    videoId = targetVid,
                    clientName = failedVideo?.clientName,
                    profileId = failedVideo?.profileId,
                    httpStatus = httpCode,
                    isSabrAttestation = isSabrAttestation
                )
                withContext(Dispatchers.Main) {
                    if (vAttempts <= 2) {
                        Log.w(TAG, "Retrying video stream (#$vAttempts) for $targetVid after ${error.errorCodeName}")
                        switchCurrentTrackMediaMode(wantVideo = true, userInitiated = false, forceReloadVideo = true)
                    } else {
                        Log.w(TAG, "Video stream failed for $targetVid; falling back seamlessly to audio")
                        VideoPlaybackState.postMessage("Video stream unavailable · playing audio")
                        switchCurrentTrackMediaMode(wantVideo = false, userInitiated = false)
                    }
                }
            }
            return
        }

        // Check for HLS fallback signal
        val hlsEx = generateSequence<Throwable>(error) { it.cause?.takeUnless { c -> c === it } }
            .filterIsInstance<HlsFallbackException>()
            .firstOrNull()
        if (hlsEx != null) {
            val hlsStream = hlsEx.stream
            val hlsItem = currentItem.buildUpon()
                .setUri(Uri.parse(hlsStream.url))
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .setCustomCacheKey(null)
                .build()
            player.replaceMediaItem(currentIndex, hlsItem)
            player.prepare()
            player.play()
            return
        }

        val attempts = (retryCountByVideoId[videoId] ?: 0) + 1
        if (attempts > MAX_CLIENT_RETRIES) {
            Log.w(TAG, "Exhausted recovery attempts for $videoId: ${error.errorCodeName}")
            return
        }
        retryCountByVideoId[videoId] = attempts

        val httpCode = findHttpStatusCode(error)
        val isSabrAttestation = error.findSabrProtocolException() != null
        val failedStream = activeStreams[videoId]

        serviceScope.launch {
            streamPool.evict(videoId)
            DirectAudioCache.evict(videoId)
            SonicPulseEngine.streamResolver.reportPlaybackFailure(
                videoId = videoId,
                clientName = failedStream?.clientName,
                profileId = failedStream?.profileId,
                httpStatus = httpCode,
                isSabrAttestation = isSabrAttestation
            )
            withContext(Dispatchers.Main) {
                if (player.currentMediaItem?.mediaId == currentItem.mediaId) {
                    val resumePos = player.currentPosition.coerceAtLeast(0L)
                    player.seekTo(currentIndex, resumePos)
                    player.prepare()
                    player.play()
                }
            }
        }
    }

    private fun findHttpStatusCode(error: Throwable): Int? =
        generateSequence(error) { it.cause?.takeUnless { c -> c === it } }
            .mapNotNull { cause ->
                when (cause) {
                    is HttpMediaStatusException -> cause.httpStatusCode
                    is HttpDataSource.InvalidResponseCodeException -> cause.responseCode
                    else -> null
                }
            }
            .firstOrNull()

    private fun syncWidget() {
        val item = player.currentMediaItem
        val meta = item?.mediaMetadata
        SonicPulseWidgetProvider.updateAllWidgets(
            context = applicationContext,
            title = meta?.title?.toString().orEmpty(),
            artist = meta?.artist?.toString().orEmpty(),
            artUrl = meta?.artworkUri?.toString(),
            isPlaying = player.isPlaying
        )
    }

    private fun refreshNotificationButtons() {
        val session = mediaSession ?: return
        val currentId = player.currentMediaItem?.mediaId
        val repeatMode = player.repeatMode
        serviceScope.launch {
            val isFav = currentId != null && LibraryDatabase.get(applicationContext).isFavorite(currentId)
            val favButton = CommandButton.Builder(
                if (isFav) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED
            )
                .setDisplayName(if (isFav) "Remove Favorite" else "Favorite")
                .setSessionCommand(CMD_TOGGLE_FAVORITE)
                .setSlots(CommandButton.SLOT_BACK_SECONDARY, CommandButton.SLOT_OVERFLOW)
                .build()

            val (repeatIcon, repeatLabel) = when (repeatMode) {
                Player.REPEAT_MODE_ALL -> CommandButton.ICON_REPEAT_ALL to "Repeat All"
                Player.REPEAT_MODE_ONE -> CommandButton.ICON_REPEAT_ONE to "Repeat One"
                else -> CommandButton.ICON_REPEAT_OFF to "Repeat Off"
            }
            val repeatButton = CommandButton.Builder(repeatIcon)
                .setDisplayName(repeatLabel)
                .setSessionCommand(CMD_TOGGLE_REPEAT)
                .setSlots(CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
                .build()

            val buttons = ImmutableList.of(favButton, repeatButton)
            withContext(Dispatchers.Main) {
                session.setMediaButtonPreferences(buttons)
            }
        }
    }

    private fun mediaItemToSong(mediaItem: MediaItem): SongItem {
        val canonicalId = VideoPlaybackState.canonicalSongId(mediaItem)
        val metadata = mediaItem.mediaMetadata
        val durSec = metadata.extras?.getLong("originDurationSec", 0L)?.takeIf { it > 0L }
            ?: metadata.extras?.getLong("durationSec", 0L)
            ?: 0L
        return SongItem(
            videoId = canonicalId,
            title = metadata.title?.toString().orEmpty(),
            artist = metadata.artist?.toString().orEmpty().ifBlank { "YouTube Music" },
            url = SongItem.normalizeUrl(canonicalId.ifBlank { mediaItem.mediaId }),
            thumbnailUrl = metadata.artworkUri?.toString(),
            durationSec = durSec
        )
    }

    private fun recordHistory(mediaItem: MediaItem) {
        if (mediaItem.mediaId.isBlank()) return
        val song = mediaItemToSong(mediaItem)
        serviceScope.launch {
            runCatching { LibraryDatabase.get(applicationContext).addToHistory(song) }
        }
    }

    /**
     * Keeps the Up Next queue playing nonstop (never capped at 20 tracks):
     * - Automatically appends more YouTube Music Radio tracks when <= 5 songs remain,
     *   or on-demand when the user scrolls to the bottom of the Queue sheet.
     * - Uses continuation tokens when available, and seamlessly re-seeds a fresh Radio
     *   from the last song in the queue if continuation runs out.
     */
    private fun ensureInfiniteQueueIfNeeded(
        force: Boolean,
        autoPlayWhenAppended: Boolean = false
    ) {
        if (isLoadingRadio) return
        val count = player.mediaItemCount
        if (count == 0) return
        val currentIndex = player.currentMediaItemIndex.coerceAtLeast(0)
        val remaining = count - 1 - currentIndex
        if (!force && remaining > 5) return

        val lastItem = player.getMediaItemAt(count - 1)
        val seedVideoId = SongItem.extractVideoId(lastItem.mediaId)
        val existingIds = HashSet<String>(count)
        for (i in 0 until count) {
            existingIds.add(SongItem.extractVideoId(player.getMediaItemAt(i).mediaId))
        }
        val tokenSnapshot = radioContinuation
        val generationSnapshot = radioGeneration

        isLoadingRadio = true
        radioLoadJob = serviceScope.launch {
            try {
                var page = if (!tokenSnapshot.isNullOrBlank()) {
                    runCatching { SonicPulseEngine.getRadioQueue(continuation = tokenSnapshot) }.getOrNull()
                } else {
                    null
                }
                if (page == null || page.songs.none { it.videoId !in existingIds }) {
                    // Fresh radio seeded from the tail track so playback NEVER runs dry
                    page = runCatching {
                        SonicPulseEngine.getRadioQueue(videoId = seedVideoId)
                    }.getOrNull()
                }
                // A cancelled request may finish its network call despite cancellation. Never
                // let recommendations for the previous queue leak into the newly selected queue.
                if (page != null && generationSnapshot == radioGeneration) {
                    radioContinuation = page.continuation
                    val freshSongs = page.songs.filter { it.videoId !in existingIds }
                    if (freshSongs.isNotEmpty()) {
                        val mediaItems = freshSongs.map(::songToMediaItem)
                        withContext(Dispatchers.Main) {
                            if (generationSnapshot != radioGeneration) return@withContext
                            val wasEnded = player.playbackState == Player.STATE_ENDED
                            val startInsertIdx = player.mediaItemCount
                            player.addMediaItems(mediaItems)
                            if (autoPlayWhenAppended && wasEnded && startInsertIdx < player.mediaItemCount) {
                                player.seekTo(startInsertIdx, 0L)
                                player.prepare()
                                player.play()
                            }
                        }
                    }
                }
            } finally {
                if (generationSnapshot == radioGeneration) isLoadingRadio = false
            }
        }
    }

    private fun songToMediaItem(item: SongItem): MediaItem {
        val extras = Bundle().apply {
            putLong("durationSec", item.durationSec)
        }
        val metadata = androidx.media3.common.MediaMetadata.Builder()
            .setTitle(item.title)
            .setArtist(item.artist)
            .setExtras(extras)
            .apply {
                item.thumbnailUrl?.let { setArtworkUri(Uri.parse(it)) }
            }
            .build()
        return MediaItem.Builder()
            .setMediaId(item.url)
            .setUri(item.url)
            .setMediaMetadata(metadata)
            .build()
    }

    // ---- COLD-START QUEUE RESTORE (survives force-stop) ----

    /**
     * Replays the last queue into a brand-new player: same tracks, same index, same millisecond.
     * The player is deliberately left unprepared so this costs zero network until the user hits
     * play — the mini-player and Now Playing screen can still show the exact resume point from
     * the media metadata + [PlaybackStateStore].
     */
    private fun restoreLastQueue() {
        if (!AccountPrefs.resumeLastTrack) return
        serviceScope.launch {
            val snapshot = withContext(Dispatchers.IO) { PlaybackStateStore.load(applicationContext) }
                ?.takeIf { it.items.isNotEmpty() && it.ageMs < PlaybackStateStore.SNAPSHOT_TTL_MS }
                ?: return@launch
            withContext(Dispatchers.Main) {
                if (player.mediaItemCount > 0) return@withContext
                beginRestoreGuard()
                try {
                    val items = snapshot.items.map { it.toPersistedMediaItem() }
                    val index = snapshot.index.coerceIn(items.indices)
                    val position = PlaybackStateStore.resumePositionMs(snapshot)
                    player.setMediaItems(items, index, position)
                    player.repeatMode = snapshot.repeatMode
                    player.shuffleModeEnabled = snapshot.shuffleEnabled
                    player.playWhenReady = false
                    Log.i(TAG, "Restored queue: ${items.size} items, index=$index, position=${position}ms")
                } catch (error: Exception) {
                    Log.w(TAG, "Queue restore skipped: ${error.localizedMessage}")
                } finally {
                    endRestoreGuard()
                }
                refreshNotificationButtons()
                syncWidget()
            }
        }
    }

    /**
     * Persist the live queue. `full` rebuilds the item list (queue/track changed); otherwise only
     * the cursor moves, which keeps the 2.5 s ticker to a tiny allocation + throttled disk write.
     */
    private fun persistPlaybackState(full: Boolean) {
        if (!AccountPrefs.resumeLastTrack) return
        if (player.mediaItemCount == 0) return
        val snapshot = if (full) {
            PlaybackStateStore.capture(player)
        } else {
            PlaybackStateStore.updateProgress(player.currentMediaItemIndex, player.currentPosition)
                ?: PlaybackStateStore.capture(player)
        } ?: return
        if (!full && !PlaybackStateStore.dueForDiskWrite()) return
        val appContext = applicationContext
        serviceScope.launch(Dispatchers.IO) { PlaybackStateStore.writeSnapshot(appContext, snapshot) }
    }

    /**
     * Position ticker. Only alive while audio is actually advancing — an idle or paused player
     * costs nothing (ExoPlayer state must still be read on the application thread).
     */
    private fun updatePersistenceTicker() {
        val shouldRun = runCatching { player.isPlaying }.getOrDefault(false)
        if (!shouldRun) {
            persistenceJob?.cancel()
            persistenceJob = null
            return
        }
        if (persistenceJob?.isActive == true) return
        persistenceJob = serviceScope.launch {
            while (isActive) {
                delay(2_000L)
                withContext(Dispatchers.Main) {
                    if (player.isPlaying) {
                        VideoPlaybackState.livePlaybackPositionMs = player.currentPosition.coerceAtLeast(0L)
                        if (AccountPrefs.resumeLastTrack) {
                            persistPlaybackState(full = false)
                        }
                    }
                }
            }
        }
    }

    /**
     * Starts or stops the sleep timer's volume ramp. Tick rate is 200 ms because a fade over a minute
     * needs enough steps to sound like a slide; at one step per second it is a staircase, and a
     * staircase under a quiet vocal is what people hear as a wobble.
     */
    private fun updateSleepFade() {
        val shouldRun = SleepTimerManager.isActive && SleepTimerManager.fadeLastMinute
        if (!shouldRun) {
            sleepFadeJob?.cancel()
            sleepFadeJob = null
            return
        }
        if (sleepFadeJob?.isActive == true) return
        sleepFadeJob = serviceScope.launch {
            while (isActive) {
                withContext(Dispatchers.Main) {
                    val position = runCatching { player.currentPosition }.getOrDefault(0L)
                    val duration = runCatching { player.duration }.getOrDefault(-1L)
                    val wanted = SleepTimerManager.onPlaybackTick(
                        position, if (duration > 0L) duration else 0L
                    )
                    if (kotlin.math.abs(player.volume - wanted) > 0.004f) player.volume = wanted
                }
                delay(200L)
            }
        }
    }

    /** Puts the volume back where the user left it once a fade is over, cancelled or not. */
    private fun restoreVolumeAfterFade() {
        sleepFadeJob?.cancel()
        sleepFadeJob = null
        serviceScope.launch {
            withContext(Dispatchers.Main) {
                if (player.volume != 1f) player.volume = 1f
            }
        }
    }

    // ---- SONG <-> VIDEO SWITCHING & USER SETTINGS ----

    /**
     * Updates video resolution constraints WITHOUT disabling [C.TRACK_TYPE_VIDEO].
     * Never toggling track disablement ensures collapsing Full Player -> Mini Player -> Full Player
     * keeps the active MediaPeriod and SampleQueue hot with zero reload or rebuffer!
     */
    private fun updateVideoTrackConstraint(
        quality: VideoQuality = AccountPrefs.videoQuality,
    ) {
        val builder = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
        if (VideoPlaybackState.isVideoMode.value) {
            builder.setMaxVideoSize(quality.maxWidth, quality.maxHeight)
        } else {
            builder.clearVideoSizeConstraints()
        }
        val next = builder.build()
        if (next != player.trackSelectionParameters) {
            player.trackSelectionParameters = next
        }
    }

    /**
     * Seamlessly switches the currently playing track between Music-only (Song) and Video mode
     * without interrupting playback while resolving, preserving playback position and song metadata.
     */
    private fun switchCurrentTrackMediaMode(
        wantVideo: Boolean,
        userInitiated: Boolean,
        forceReloadVideo: Boolean = false,
    ) {
        videoSwitchJob?.cancel()
        val initialItem = runCatching { player.currentMediaItem }.getOrNull()
        if (initialItem == null || player.mediaItemCount == 0) {
            VideoPlaybackState.setVideoModeFlag(wantVideo)
            return
        }

        if (!wantVideo) {
            VideoPlaybackState.setVideoModeFlag(false)
            updateVideoTrackConstraint()
            if (VideoPlaybackState.isVideoMediaItem(initialItem)) {
                val index = player.currentMediaItemIndex.coerceAtLeast(0)
                val posMs = runCatching { player.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
                val wasPlaying = if (userInitiated && player.playbackState == Player.STATE_IDLE) {
                    true
                } else {
                    player.playWhenReady
                }
                val canonicalUrl = SongItem.normalizeUrl(VideoPlaybackState.canonicalSongId(initialItem))
                val origDur = initialItem.mediaMetadata.extras?.getLong("originDurationSec", 0L) ?: 0L
                val restoredMeta = if (origDur > 0L) {
                    val b = Bundle(initialItem.mediaMetadata.extras ?: Bundle()).apply {
                        putLong("durationSec", origDur)
                    }
                    initialItem.mediaMetadata.buildUpon().setExtras(b).build()
                } else {
                    initialItem.mediaMetadata
                }
                val audioItem = initialItem.buildUpon()
                    .setUri(Uri.parse(canonicalUrl))
                    .setMimeType(null)
                    .setCustomCacheKey(null)
                    .setMediaMetadata(restoredMeta)
                    .build()
                swappingMediaModeUntilMs = System.currentTimeMillis() + 750L
                VideoPlaybackState.livePlaybackPositionMs = posMs
                player.replaceMediaItem(index, audioItem)
                val maxAudioMs = origDur * 1000L
                val safeSeek = if (maxAudioMs > 2_000L && posMs >= maxAudioMs - 1_000L) 0L else posMs
                if (safeSeek > 0L) {
                    player.seekTo(index, safeSeek)
                }
                player.prepare()
                player.playWhenReady = wasPlaying
                releaseIdleStreams()
            }
            if (!SoundState.active && AccountPrefs.audioOffloadFailedBuild != Build.FINGERPRINT) {
                applyAudioOffload(true)
            }
            return
        }

        // Switching TO Video mode (or hot-swapping VideoQuality while already in Video mode)
        VideoPlaybackState.setVideoModeFlag(true)
        if (!forceReloadVideo &&
            VideoPlaybackState.isVideoMediaItem(initialItem) &&
            VideoPlaybackState.extractQuality(initialItem) == AccountPrefs.videoQuality &&
            VideoPlaybackState.activeVideo.value?.songVideoId ==
            VideoPlaybackState.canonicalSongId(initialItem) &&
            player.playbackState != Player.STATE_IDLE
        ) {
            VideoPlaybackState.setLoading(false)
            return
        }
        if (offloadEnabled) {
            applyAudioOffload(false)
        }

        val song = mediaItemToSong(initialItem)
        val quality = AccountPrefs.videoQuality
        val origSongDurSec = initialItem.mediaMetadata.extras?.getLong("originDurationSec", 0L)
            ?.takeIf { it > 0L }
            ?: initialItem.mediaMetadata.extras?.getLong("durationSec", 0L)
            ?: 0L

        val cachedCp = if (!forceReloadVideo) SonicPulseEngine.peekCachedVideoCounterpart(song.videoId) else null
        val cachedStream = cachedCp?.let {
            if (!forceReloadVideo) SonicPulseEngine.streamResolver.peekResolvedVideo(it.videoId, quality) else null
        }
        if (cachedCp == null || cachedStream == null) {
            VideoPlaybackState.setLoading(true)
        }

        videoSwitchJob = serviceScope.launch {
            val counterpart = runCatching {
                cachedCp ?: SonicPulseEngine.resolveVideoCounterpart(song)
            }.getOrNull()

            if (counterpart == null) {
                withContext(Dispatchers.Main) {
                    VideoPlaybackState.setLoading(false)
                    if (userInitiated) {
                        VideoPlaybackState.setVideoModeFlag(false)
                        VideoPlaybackState.postMessage("No music video available for this track")
                    } else {
                        VideoPlaybackState.setActiveVideo(null)
                    }
                }
                return@launch
            }

            val stream = runCatching {
                cachedStream ?: SonicPulseEngine.streamResolver.resolveVideo(
                    videoId = counterpart.videoId,
                    quality = quality,
                    forceRefresh = forceReloadVideo
                )
            }.getOrNull()

            if (stream == null) {
                withContext(Dispatchers.Main) {
                    VideoPlaybackState.setLoading(false)
                    val curItem = player.currentMediaItem
                    if (userInitiated) {
                        VideoPlaybackState.postMessage("Could not load video stream · playing audio")
                    }
                    if (userInitiated || VideoPlaybackState.isVideoMediaItem(curItem)) {
                        switchCurrentTrackMediaMode(wantVideo = false, userInitiated = false)
                    } else {
                        VideoPlaybackState.setActiveVideo(null)
                    }
                }
                return@launch
            }

            activeVideoStreams[counterpart.videoId] = stream

            withContext(Dispatchers.Main) {
                if (!VideoPlaybackState.isVideoMode.value) {
                    VideoPlaybackState.setLoading(false)
                    return@withContext
                }
                val liveItem = player.currentMediaItem
                if (liveItem == null || VideoPlaybackState.canonicalSongId(liveItem) != song.videoId) {
                    VideoPlaybackState.setLoading(false)
                    return@withContext
                }

                val liveIndex = player.currentMediaItemIndex.coerceAtLeast(0)
                val livePosMs = runCatching { player.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
                val wasPlaying = if (userInitiated && player.playbackState == Player.STATE_IDLE) {
                    true
                } else {
                    player.playWhenReady
                }

                val videoDurSec = stream.durationSeconds?.takeIf { it > 0L }
                    ?: counterpart.durationSec.takeIf { it > 0L }
                    ?: origSongDurSec

                val extras = Bundle(liveItem.mediaMetadata.extras ?: Bundle()).apply {
                    if (origSongDurSec > 0L) putLong("originDurationSec", origSongDurSec)
                    if (videoDurSec > 0L) putLong("durationSec", videoDurSec)
                }
                val updatedMeta = liveItem.mediaMetadata.buildUpon().setExtras(extras).build()
                val videoUri = VideoPlaybackState.buildVideoUri(counterpart, quality)
                val videoItem = liveItem.buildUpon()
                    .setUri(videoUri)
                    .setMimeType(null)
                    .setCustomCacheKey(null)
                    .setMediaMetadata(updatedMeta)
                    .build()

                VideoPlaybackState.setActiveVideo(
                    VideoPlaybackState.ActiveVideoInfo(
                        songVideoId = song.videoId,
                        playingVideoId = counterpart.videoId,
                        quality = quality,
                        actualHeight = stream.actualHeight,
                        videoWidth = stream.width.takeIf { it > 0 } ?: 16,
                        videoHeight = stream.actualHeight.takeIf { it > 0 } ?: 9,
                        firstFrameRendered = false,
                        posterUrl = counterpart.thumbnailUrl ?: "https://i.ytimg.com/vi/${counterpart.videoId}/hqdefault.jpg"
                    )
                )
                VideoPlaybackState.setLoading(false)
                updateVideoTrackConstraint(quality = quality)

                val maxVideoMs = videoDurSec * 1000L
                val safeSeek = if (maxVideoMs > 3_000L && livePosMs >= maxVideoMs - 1_500L) 0L else livePosMs
                VideoPlaybackState.livePlaybackPositionMs = safeSeek

                swappingMediaModeUntilMs = System.currentTimeMillis() + 800L
                player.replaceMediaItem(liveIndex, videoItem)
                if (safeSeek > 0L) {
                    player.seekTo(liveIndex, safeSeek)
                }
                player.prepare()
                player.playWhenReady = wasPlaying
                releaseIdleStreams()
            }
        }
    }

    /**
     * Keeps both the song and video streams of the current track (plus the next track's), so
     * switching Song <-> Video reuses downloaded data. Only the playing side keeps downloading.
     */
    private fun releaseIdleStreams() {
        val current = player.currentMediaItem ?: return
        val nextIndex = player.nextMediaItemIndex
        val next = if (nextIndex != C.INDEX_UNSET) player.getMediaItemAt(nextIndex) else null
        val nextIds = listOfNotNull(
            next?.let { VideoPlaybackState.canonicalSongId(it) },
            VideoPlaybackState.extractTargetVideoId(next),
        ).filter { it.isNotBlank() }

        val songId = VideoPlaybackState.canonicalSongId(current)
        val playingVideo = VideoPlaybackState.extractTargetVideoId(current)
        val videoId = playingVideo
            ?: SonicPulseEngine.peekCachedVideoCounterpart(songId)?.videoId
        val quality = AccountPrefs.videoQuality

        fun isSongStream(key: String) =
            key == songId || key == "cache:$songId" || key == "download:$songId"
        fun isVideoStream(key: String): Boolean {
            val parts = key.split(':')
            return parts.size > 2 && parts[1] == videoId && parts.last() == quality.name
        }

        streamPool.retain { key ->
            val parts = key.split(':')
            val id = if (parts.size > 1) parts[1] else key
            id in nextIds || isSongStream(key) || isVideoStream(key)
        }
        // A video item with no resolved stream is playing its audio fallback.
        val songSideActive = playingVideo == null ||
            SonicPulseEngine.streamResolver.peekResolvedVideo(playingVideo, quality) == null
        streamPool.suspendIdle { key ->
            if (songSideActive) isSongStream(key) else isVideoStream(key)
        }
    }

    /**
     * Called when the Settings screen changes the audio quality, video quality, or cache budget.
     * Re-opens the current track at the exact millisecond so the change takes effect immediately.
     */
    private fun applyUserSettings() {
        val audioQual = runCatching { AccountPrefs.audioQuality }.getOrDefault(AudioQuality.AUTO)
        val videoQual = runCatching { AccountPrefs.videoQuality }.getOrDefault(VideoQuality.DEFAULT)
        val currentItem = runCatching { player.currentMediaItem }.getOrNull()
        serviceScope.launch {
            withContext(Dispatchers.IO) { DirectAudioCache.applyMaxSize() }
            val audioChanged = audioQual != appliedAudioQuality
            val videoChanged = videoQual != appliedVideoQuality
            appliedAudioQuality = audioQual
            appliedVideoQuality = videoQual

            if (videoChanged) {
                withContext(Dispatchers.Main) {
                    if (VideoPlaybackState.isVideoMode.value && currentItem != null) {
                        switchCurrentTrackMediaMode(
                            wantVideo = true,
                            userInitiated = false,
                            forceReloadVideo = false
                        )
                    } else if (VideoPlaybackState.surfaceAttached.value &&
                        currentItem != null &&
                        player.playbackState == Player.STATE_READY &&
                        videoQual == VideoQuality.P360
                    ) {
                        val song = mediaItemToSong(currentItem)
                        serviceScope.launch { SonicPulseEngine.prewarmVideo(song, videoQual) }
                    }
                }
            }

            if (!audioChanged) return@launch
            if (currentItem != null && !VideoPlaybackState.isVideoMediaItem(currentItem)) {
                val videoId = SongItem.extractVideoId(currentItem.mediaId)
                withContext(Dispatchers.IO) { streamPool.evict(videoId) }
                activeStreams.remove(videoId)
                SonicPulseEngine.streamResolver.clearAll()
                withContext(Dispatchers.Main) {
                    restartCurrentTrack(currentItem, AccountPrefs.audioQuality)
                    persistPlaybackState(full = true)
                }
            }
        }
    }

    private fun restartCurrentTrack(item: MediaItem?, quality: AudioQuality) {
        if (item == null || player.mediaItemCount == 0) return
        val index = player.currentMediaItemIndex.coerceAtLeast(0)
        val position = runCatching { player.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
        val wasPrepared = runCatching { player.playbackState != Player.STATE_IDLE }.getOrDefault(false)
        val wasPlaying = runCatching { player.isPlaying }.getOrDefault(false)
        runCatching {
            swappingMediaModeUntilMs = System.currentTimeMillis() + 600L
            player.replaceMediaItem(index, item)
            player.seekTo(index, position)
            if (wasPrepared) {
                player.prepare()
                if (wasPlaying) player.play()
            }
        }
        Log.i(TAG, "Reopened current track for audioQuality=$quality at ${position}ms")
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        persistPlaybackState(full = true)
        val currentPlayer = mediaSession?.player
        if (currentPlayer == null || !currentPlayer.playWhenReady || currentPlayer.mediaItemCount == 0 ||
            currentPlayer.playbackState == Player.STATE_ENDED
        ) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        VideoPlaybackState.registerPlayerSurfaceBinder(null)
        runCatching {
            if (AccountPrefs.resumeLastTrack && player.mediaItemCount > 0) {
                PlaybackStateStore.capture(player)?.let {
                    PlaybackStateStore.writeSnapshot(applicationContext, it)
                }
            }
        }
        persistenceJob?.cancel()
        videoSwitchJob?.cancel()
        backgroundPrefetchJob?.cancel()
        SleepTimerManager.bindPauseAction(null)
        stallWatchdogJob?.cancel()
        watchtimeJob?.cancel()
        radioLoadJob?.cancel()
        serviceScope.cancel()
        streamPool.closeAll()
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PlaybackService"
        private const val MAX_CLIENT_RETRIES = 4
        private const val RESTORE_GUARD_MS = 400L
        const val ACTION_TOGGLE_FAVORITE = "com.sonicpulse.music.ACTION_TOGGLE_FAVORITE"
        const val ACTION_TOGGLE_REPEAT = "com.sonicpulse.music.ACTION_TOGGLE_REPEAT"
        const val ACTION_REFRESH_CONTROLS = "com.sonicpulse.music.ACTION_REFRESH_CONTROLS"
        const val ACTION_LOAD_MORE_QUEUE = "com.sonicpulse.music.ACTION_LOAD_MORE_QUEUE"
        const val ACTION_RESET_RADIO_STATE = "com.sonicpulse.music.ACTION_RESET_RADIO_STATE"

        const val ACTION_APPLY_SETTINGS = "com.sonicpulse.music.ACTION_APPLY_SETTINGS"
        const val ACTION_SET_SOUND = "com.sonicpulse.music.ACTION_SET_SOUND"
        const val ACTION_SET_VIDEO_MODE = "com.sonicpulse.music.ACTION_SET_VIDEO_MODE"
        const val EXTRA_WANT_VIDEO = "want_video"

        const val ACTION_WIDGET_PLAY_PAUSE = "com.sonicpulse.music.WIDGET_PLAY_PAUSE"
        const val ACTION_WIDGET_NEXT = "com.sonicpulse.music.WIDGET_NEXT"
        const val ACTION_WIDGET_PREV = "com.sonicpulse.music.WIDGET_PREV"

        val CMD_TOGGLE_FAVORITE = SessionCommand(ACTION_TOGGLE_FAVORITE, Bundle.EMPTY)
        val CMD_TOGGLE_REPEAT = SessionCommand(ACTION_TOGGLE_REPEAT, Bundle.EMPTY)
        val CMD_REFRESH_CONTROLS = SessionCommand(ACTION_REFRESH_CONTROLS, Bundle.EMPTY)
        val CMD_LOAD_MORE_QUEUE = SessionCommand(ACTION_LOAD_MORE_QUEUE, Bundle.EMPTY)
        val CMD_RESET_RADIO_STATE = SessionCommand(ACTION_RESET_RADIO_STATE, Bundle.EMPTY)
        val CMD_APPLY_SETTINGS = SessionCommand(ACTION_APPLY_SETTINGS, Bundle.EMPTY)
        val CMD_SET_SOUND = SessionCommand(ACTION_SET_SOUND, Bundle.EMPTY)
        val CMD_SET_VIDEO_MODE = SessionCommand(ACTION_SET_VIDEO_MODE, Bundle.EMPTY)
    }
}

/**
 * The video routes load from a different URL than the queued item. Without this wrapper the player
 * reports that internal URL as the current item, so [VideoPlaybackState.isVideoMediaItem] is false
 * while video plays: returning to the full player reloads the stream and Song mode never leaves it.
 */
@OptIn(UnstableApi::class)
private class TaggedMediaSource(
    source: MediaSource,
    private val original: MediaItem,
) : WrappingMediaSource(source) {
    override fun getMediaItem(): MediaItem = original

    override fun canUpdateMediaItem(mediaItem: MediaItem): Boolean = false

    override fun getInitialTimeline(): Timeline? = super.getInitialTimeline()?.let(::tag)

    override fun onChildSourceInfoRefreshed(newTimeline: Timeline) {
        refreshSourceInfo(tag(newTimeline))
    }

    private fun tag(timeline: Timeline): Timeline = object : ForwardingTimeline(timeline) {
        override fun getWindow(
            windowIndex: Int,
            window: Timeline.Window,
            defaultPositionProjectionUs: Long,
        ): Timeline.Window {
            super.getWindow(windowIndex, window, defaultPositionProjectionUs)
            window.mediaItem = original
            return window
        }
    }
}

/**
 * Routes:
 * - Audio streams through ProgressiveMediaSource (64 KB backpressure) / DefaultMediaSourceFactory (HLS).
 * - Pre-resolved `sonicpulse://video/...` items through single-stream MuxedProgressive (360p fast-path),
 *   SABR dual-stream MergingMediaSource (VISIONOS_SABR / WEB_REMIX_SABR), direct AdaptiveMerged, or HLS.
 */
@OptIn(UnstableApi::class)
private class SonicPulseMediaSourceFactory(
    private val appContext: android.content.Context,
    dataSourceFactory: DataSource.Factory,
    private val streamPool: ActiveStreamPool,
) : MediaSource.Factory {

    private val progressiveFactory = ProgressiveMediaSource.Factory(dataSourceFactory)
        .setContinueLoadingCheckIntervalBytes(65_536)

    private val defaultFactory = DefaultMediaSourceFactory(dataSourceFactory)

    private var customDrmProvider: DrmSessionManagerProvider? = null
    private var customErrorPolicy: LoadErrorHandlingPolicy? = null

    override fun setDrmSessionManagerProvider(
        drmSessionManagerProvider: DrmSessionManagerProvider
    ): MediaSource.Factory {
        customDrmProvider = drmSessionManagerProvider
        progressiveFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
        defaultFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
        return this
    }

    override fun setLoadErrorHandlingPolicy(
        loadErrorHandlingPolicy: LoadErrorHandlingPolicy
    ): MediaSource.Factory {
        customErrorPolicy = loadErrorHandlingPolicy
        progressiveFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        defaultFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        return this
    }

    override fun getSupportedTypes(): IntArray = defaultFactory.supportedTypes

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        if (VideoPlaybackState.isVideoMediaItem(mediaItem)) {
            val targetVid = VideoPlaybackState.extractTargetVideoId(mediaItem)
            val quality = VideoPlaybackState.extractQuality(mediaItem)
            val resolved = targetVid?.let {
                SonicPulseEngine.streamResolver.peekResolvedVideo(it, quality)
            }
            when (resolved) {
                is ResolvedVideoStream.MuxedProgressive -> {
                    val factory = ProgressiveMediaSource.Factory(
                        DirectTrackDataSource.Factory(
                            track = resolved.track,
                            quality = quality,
                            streamPool = streamPool,
                            isVideoTrack = true
                        )
                    ).setContinueLoadingCheckIntervalBytes(131_072)
                    customDrmProvider?.let(factory::setDrmSessionManagerProvider)
                    customErrorPolicy?.let(factory::setLoadErrorHandlingPolicy)
                    val directItem = mediaItem.buildUpon().setUri(Uri.parse(resolved.track.url)).build()
                    return TaggedMediaSource(factory.createMediaSource(directItem), mediaItem)
                }

                is ResolvedVideoStream.SabrMerged -> {
                    val vFactory = ProgressiveMediaSource.Factory(
                        SabrTrackDataSource.Factory(
                            context = appContext,
                            stream = resolved,
                            streamPool = streamPool,
                            isVideoTrack = true
                        )
                    ).setContinueLoadingCheckIntervalBytes(262_144)
                    val aFactory = ProgressiveMediaSource.Factory(
                        SabrTrackDataSource.Factory(
                            context = appContext,
                            stream = resolved,
                            streamPool = streamPool,
                            isVideoTrack = false
                        )
                    ).setContinueLoadingCheckIntervalBytes(65_536)
                    customDrmProvider?.let {
                        vFactory.setDrmSessionManagerProvider(it)
                        aFactory.setDrmSessionManagerProvider(it)
                    }
                    customErrorPolicy?.let {
                        vFactory.setLoadErrorHandlingPolicy(it)
                        aFactory.setLoadErrorHandlingPolicy(it)
                    }
                    val vItem = mediaItem.buildUpon()
                        .setUri(Uri.parse("sonicpulse://sabr-video/${resolved.videoId}"))
                        .build()
                    val aItem = mediaItem.buildUpon()
                        .setUri(Uri.parse("sonicpulse://sabr-audio/${resolved.videoId}"))
                        .build()
                    return TaggedMediaSource(
                        MergingMediaSource(
                            /* adjustPeriodTimeOffsets = */ true,
                            /* clipDurations = */ true,
                            vFactory.createMediaSource(vItem),
                            aFactory.createMediaSource(aItem)
                        ),
                        mediaItem
                    )
                }

                is ResolvedVideoStream.AdaptiveMerged -> {
                    val vFactory = ProgressiveMediaSource.Factory(
                        DirectTrackDataSource.Factory(
                            track = resolved.videoTrack,
                            quality = quality,
                            streamPool = streamPool,
                            isVideoTrack = true
                        )
                    ).setContinueLoadingCheckIntervalBytes(262_144)
                    val aFactory = ProgressiveMediaSource.Factory(
                        DirectTrackDataSource.Factory(
                            track = resolved.audioTrack,
                            quality = quality,
                            streamPool = streamPool,
                            isVideoTrack = false
                        )
                    ).setContinueLoadingCheckIntervalBytes(65_536)
                    customDrmProvider?.let {
                        vFactory.setDrmSessionManagerProvider(it)
                        aFactory.setDrmSessionManagerProvider(it)
                    }
                    customErrorPolicy?.let {
                        vFactory.setLoadErrorHandlingPolicy(it)
                        aFactory.setLoadErrorHandlingPolicy(it)
                    }
                    val vItem = mediaItem.buildUpon().setUri(Uri.parse(resolved.videoTrack.url)).build()
                    val aItem = mediaItem.buildUpon().setUri(Uri.parse(resolved.audioTrack.url)).build()
                    return TaggedMediaSource(
                        MergingMediaSource(
                            /* adjustPeriodTimeOffsets = */ true,
                            /* clipDurations = */ true,
                            vFactory.createMediaSource(vItem),
                            aFactory.createMediaSource(aItem)
                        ),
                        mediaItem
                    )
                }

                is ResolvedVideoStream.Hls -> {
                    val okFactory = OkHttpDataSource.Factory(NetworkClient.directMediaHttpClient)
                        .setDefaultRequestProperties(resolved.headers)
                    val hlsFactory = DefaultMediaSourceFactory(okFactory)
                    customDrmProvider?.let(hlsFactory::setDrmSessionManagerProvider)
                    customErrorPolicy?.let(hlsFactory::setLoadErrorHandlingPolicy)
                    val hlsItem = mediaItem.buildUpon()
                        .setUri(Uri.parse(resolved.hlsUrl))
                        .setMimeType(MimeTypes.APPLICATION_M3U8)
                        .build()
                    return TaggedMediaSource(hlsFactory.createMediaSource(hlsItem), mediaItem)
                }

                null -> {
                    // Cold fallback: play canonical audio item cleanly while video mode re-arms
                    val fallbackUrl = SongItem.normalizeUrl(VideoPlaybackState.canonicalSongId(mediaItem))
                    val audioFallback = mediaItem.buildUpon().setUri(Uri.parse(fallbackUrl)).build()
                    return progressiveFactory.createMediaSource(audioFallback)
                }
            }
        }

        val local = mediaItem.localConfiguration
        val uriStr = local?.uri?.toString().orEmpty()
        val isHls = local?.mimeType == MimeTypes.APPLICATION_M3U8 ||
            uriStr.contains(".m3u8", ignoreCase = true) ||
            uriStr.contains("/hls_playlist/", ignoreCase = true)
        return if (isHls) {
            defaultFactory.createMediaSource(mediaItem)
        } else {
            progressiveFactory.createMediaSource(mediaItem)
        }
    }
}
