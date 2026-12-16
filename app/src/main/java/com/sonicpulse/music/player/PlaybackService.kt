package com.sonicpulse.music.player

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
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
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.metrolist.innertubex.sabr.findSabrProtocolException
import com.sonicpulse.music.MainActivity
import com.sonicpulse.music.R
import com.sonicpulse.music.data.AccountPrefs
import com.sonicpulse.music.data.LibraryDatabase
import com.sonicpulse.music.data.ResolvedAudioStream
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.SonicPulseEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private lateinit var player: ExoPlayer
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeStreams = ConcurrentHashMap<String, ResolvedAudioStream>()
    private val retryCountByVideoId = ConcurrentHashMap<String, Int>()

    override fun onCreate() {
        super.onCreate()
        AccountPrefs.init(applicationContext)
        SonicPulseEngine.init(applicationContext)

        val upstreamFactory = SonicPulseDataSource.Factory(applicationContext, activeStreams)

        val cacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(AudioCache.get(applicationContext))
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(20_000, 50_000, 1_500, 3_000)
            .build()

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(cacheDataSourceFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        val offloadPrefs = TrackSelectionParameters.AudioOffloadPreferences.Builder()
            .setAudioOffloadMode(
                TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED
            )
            .setIsGaplessSupportRequired(false)
            .setIsSpeedChangeSupportRequired(false)
            .build()

        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setAudioOffloadPreferences(offloadPrefs)
            .build()

        SleepTimerManager.bindPauseAction {
            player.pause()
        }

        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                mediaItem?.let { recordHistory(it) }
                refreshNotificationButtons()
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                refreshNotificationButtons()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    val mediaId = player.currentMediaItem?.mediaId ?: return
                    val videoId = SongItem.extractVideoId(mediaId)
                    retryCountByVideoId.remove(videoId)
                    activeStreams[videoId]?.let { stream ->
                        SonicPulseEngine.streamResolver.reportPlaybackSuccess(stream.profileId)
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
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
                                LibraryDatabase.get(applicationContext).toggleFavorite(song)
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
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
        }

        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(pendingIntent)
            .setCallback(sessionCallback)
            .build()

        refreshNotificationButtons()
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
            SonicPulseEngine.streamResolver.reportPlaybackFailure(
                videoId = videoId,
                clientName = failedStream?.clientName,
                profileId = failedStream?.profileId,
                httpStatus = httpCode,
                isSabrAttestation = isSabrAttestation
            )
            // Evict any partial cached entry if 403 / SABR error happened
            runCatching { AudioCache.get(applicationContext).removeResource(currentItem.mediaId) }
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

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val currentPlayer = mediaSession?.player
        if (currentPlayer == null || !currentPlayer.playWhenReady || currentPlayer.mediaItemCount == 0 ||
            currentPlayer.playbackState == Player.STATE_ENDED
        ) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        SleepTimerManager.bindPauseAction(null)
        serviceScope.cancel()
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PlaybackService"
        private const val MAX_CLIENT_RETRIES = 3
        const val ACTION_TOGGLE_FAVORITE = "com.sonicpulse.music.ACTION_TOGGLE_FAVORITE"
        const val ACTION_TOGGLE_REPEAT = "com.sonicpulse.music.ACTION_TOGGLE_REPEAT"
        const val ACTION_REFRESH_CONTROLS = "com.sonicpulse.music.ACTION_REFRESH_CONTROLS"

        val CMD_TOGGLE_FAVORITE = SessionCommand(ACTION_TOGGLE_FAVORITE, Bundle.EMPTY)
        val CMD_TOGGLE_REPEAT = SessionCommand(ACTION_TOGGLE_REPEAT, Bundle.EMPTY)
        val CMD_REFRESH_CONTROLS = SessionCommand(ACTION_REFRESH_CONTROLS, Bundle.EMPTY)
    }
}
