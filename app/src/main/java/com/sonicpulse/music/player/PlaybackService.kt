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
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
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
import com.sonicpulse.music.data.ResolvedAudioStream
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.SonicPulseEngine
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
    private val streamPool = ActiveStreamPool()
    private val retryCountByVideoId = ConcurrentHashMap<String, Int>()

    private var offloadEnabled = false
    private var stallWatchdogJob: Job? = null
    private var watchtimeJob: Job? = null
    private var persistenceJob: Job? = null
    private var sleepFadeJob: Job? = null
    private var reportedStartVideoId: String? = null

    /** True only while the persisted queue is being replayed into a cold player. */
    @Volatile private var restoringQueue = false

    @Volatile
    private var restoreGuardUntilMs = 0L
    private var appliedAudioQuality = AudioQuality.AUTO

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
        val mediaSourceFactory = SonicPulseMediaSourceFactory(upstreamFactory)

        // Start as soon as the first playable audio is ready, then build a meaningful reserve.
        // A tiny rebuffer threshold made slow/variable links repeatedly stall a moment after start.
        // Keep startup latency low while requiring a few seconds of reserve before resuming from a stall.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 45_000,
                /* bufferForPlaybackMs = */ 150,
                /* bufferForPlaybackAfterRebufferMs = */ 2_000
            )
            .build()

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            // Owns the audio sink so the Effects tab has a real PCM stage to work on.
            .setRenderersFactory(SoundRenderersFactory(this))
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        // Offload bypasses audio processors, so a restored "effects on" preference has to win here —
        // otherwise the EQ would stay silent until the user touched the tab again.
        SoundState.init(applicationContext)
        applyAudioOffload(
            enabled = AccountPrefs.audioOffloadFailedBuild != Build.FINGERPRINT && !SoundState.active
        )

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
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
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
                // Resolve the next stream while this track is playing; tapping Next can then
                // reuse the short-lived URL/headers and avoid an avoidable resolver round trip.
                val nextIndex = player.currentMediaItemIndex + 1
                if (nextIndex in 0 until player.mediaItemCount) {
                    val nextVideoId = SongItem.extractVideoId(player.getMediaItemAt(nextIndex).mediaId)
                    serviceScope.launch {
                        runCatching {
                            val effective = com.sonicpulse.music.data.NetworkQualityMonitor.resolveEffectiveQuality(
                                AccountPrefs.audioQuality
                            )
                            SonicPulseEngine.streamResolver.resolve(
                                videoId = nextVideoId,
                                audioQuality = effective
                            )
                        }
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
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
                        val mediaId = player.currentMediaItem?.mediaId ?: return
                        val videoId = SongItem.extractVideoId(mediaId)
                        retryCountByVideoId.remove(videoId)
                        activeStreams[videoId]?.let { stream ->
                            SonicPulseEngine.streamResolver.reportPlaybackSuccess(stream.profileId)
                            reportPlaybackStartIfNeeded(stream)
                        }
                        if (!isRestoringQueue()) persistPlaybackState(full = false)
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
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
        }

        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(pendingIntent)
            .setCallback(sessionCallback)
            .build()

        appliedAudioQuality = AccountPrefs.audioQuality
        refreshNotificationButtons()
        syncWidget()
        restoreLastQueue()
        updatePersistenceTicker()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_WIDGET_PLAY_PAUSE -> {
                if (player.mediaItemCount > 0) {
                    if (player.isPlaying) player.pause() else player.play()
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

            // Give network/SABR up to 9s total to advance playback before declaring a stall
            delay(7_500L)
            if (player.currentMediaItem?.mediaId != item.mediaId || !player.playWhenReady) return@launch
            val advanced = player.currentPosition > startPos + 250L
            if (advanced) return@launch

            val isStuckBuffering = player.playbackState == Player.STATE_BUFFERING
            val isSilentPlayingStall = player.playbackState == Player.STATE_READY && player.isPlaying
            if (!isStuckBuffering && !isSilentPlayingStall) return@launch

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
        val url = mediaItem.mediaId
        val metadata = mediaItem.mediaMetadata
        return SongItem(
            videoId = SongItem.extractVideoId(url),
            title = metadata.title?.toString().orEmpty(),
            artist = metadata.artist?.toString().orEmpty().ifBlank { "YouTube Music" },
            url = SongItem.normalizeUrl(url),
            thumbnailUrl = metadata.artworkUri?.toString(),
            durationSec = metadata.extras?.getLong("durationSec", 0L) ?: 0L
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
        val shouldRun = AccountPrefs.resumeLastTrack &&
            runCatching { player.isPlaying }.getOrDefault(false)
        if (!shouldRun) {
            persistenceJob?.cancel()
            persistenceJob = null
            return
        }
        if (persistenceJob?.isActive == true) return
        persistenceJob = serviceScope.launch {
            while (isActive) {
                delay(2_500L)
                withContext(Dispatchers.Main) {
                    if (player.isPlaying) persistPlaybackState(full = false)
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

    // ---- USER SETTINGS (QUALITY / CACHE BUDGET) ----

    /**
     * Called when the Settings screen changes the stream quality or cache budget. A quality swap
     * re-opens the current track at the same millisecond so the change is audible immediately,
     * instead of only after the next song.
     */
    private fun applyUserSettings() {
        val quality = runCatching { AccountPrefs.audioQuality }.getOrDefault(AudioQuality.AUTO)
        val currentItem = runCatching { player.currentMediaItem }.getOrNull()
        serviceScope.launch {
            // LRU trim touches the filesystem, so never run it on the service's main thread.
            withContext(Dispatchers.IO) { DirectAudioCache.applyMaxSize() }
            if (quality == appliedAudioQuality) return@launch
            appliedAudioQuality = quality
            if (currentItem != null) {
                val videoId = SongItem.extractVideoId(currentItem.mediaId)
                withContext(Dispatchers.IO) { streamPool.evict(videoId) }
                activeStreams.remove(videoId)
            }
            SonicPulseEngine.streamResolver.clearAll()
            withContext(Dispatchers.Main) {
                restartCurrentTrack(currentItem, AccountPrefs.audioQuality)
                persistPlaybackState(full = true)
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
            // Replacing the item forces ExoPlayer to build a fresh MediaSource, which re-enters
            // SonicPulseDataSource.open() and resolves again with the newly selected quality.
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
        // Flush the exact stop position before the player disappears. Teardown path only, and the
        // payload is a few KB, so a synchronous write is cheaper than racing a cancelled scope.
        runCatching {
            if (AccountPrefs.resumeLastTrack && player.mediaItemCount > 0) {
                PlaybackStateStore.capture(player)?.let {
                    PlaybackStateStore.writeSnapshot(applicationContext, it)
                }
            }
        }
        persistenceJob?.cancel()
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
    }
}

/**
 * Routes Direct & SABR streams through ProgressiveMediaSource with 64 KB backpressure checks
 * (matching Metrolist's ExoPlaybackPlayer) while keeping HLS (.m3u8) on DefaultMediaSourceFactory.
 */
@OptIn(UnstableApi::class)
private class SonicPulseMediaSourceFactory(
    dataSourceFactory: DataSource.Factory
) : MediaSource.Factory {

    private val progressiveFactory = ProgressiveMediaSource.Factory(dataSourceFactory)
        .setContinueLoadingCheckIntervalBytes(65_536)

    private val defaultFactory = DefaultMediaSourceFactory(dataSourceFactory)

    override fun setDrmSessionManagerProvider(
        drmSessionManagerProvider: DrmSessionManagerProvider
    ): MediaSource.Factory {
        progressiveFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
        defaultFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
        return this
    }

    override fun setLoadErrorHandlingPolicy(
        loadErrorHandlingPolicy: LoadErrorHandlingPolicy
    ): MediaSource.Factory {
        progressiveFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        defaultFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        return this
    }

    override fun getSupportedTypes(): IntArray = defaultFactory.supportedTypes

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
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
