package com.sonicpulse.music.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.widget.RemoteViews
import coil.Coil
import coil.request.ImageRequest
import coil.transform.RoundedCornersTransformation
import com.sonicpulse.music.MainActivity
import com.sonicpulse.music.R
import com.sonicpulse.music.player.PlaybackService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Lightweight event-driven home screen music widget.
 * Zero background polling — updated only on PlaybackService state transitions.
 */
class SonicPulseWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        updateAllWidgets(context, lastTitle, lastArtist, lastArtUrl, lastPlaying)
    }

    companion object {
        private val widgetScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        @Volatile
        private var lastTitle: String = "SonicPulse"

        @Volatile
        private var lastArtist: String = "Tap to play music"

        @Volatile
        private var lastArtUrl: String? = null

        @Volatile
        private var lastPlaying: Boolean = false

        @Volatile
        private var cachedArtUrl: String? = null

        @Volatile
        private var cachedBitmap: Bitmap? = null

        fun updateAllWidgets(
            context: Context,
            title: String,
            artist: String,
            artUrl: String?,
            isPlaying: Boolean
        ) {
            lastTitle = title.ifBlank { "SonicPulse" }
            lastArtist = artist.ifBlank { "YouTube Music" }
            lastArtUrl = artUrl
            lastPlaying = isPlaying

            val appContext = context.applicationContext
            val manager = AppWidgetManager.getInstance(appContext)
            val ids = manager.getAppWidgetIds(
                ComponentName(appContext, SonicPulseWidgetProvider::class.java)
            )
            if (ids.isEmpty()) return

            val currentBitmap = if (artUrl != null && artUrl == cachedArtUrl) cachedBitmap else null
            pushRemoteViews(appContext, manager, ids, lastTitle, lastArtist, isPlaying, currentBitmap)

            if (!artUrl.isNullOrBlank() && artUrl != cachedArtUrl) {
                widgetScope.launch {
                    val bmp = runCatching {
                        val req = ImageRequest.Builder(appContext)
                            .data(artUrl)
                            .size(160, 160)
                            .allowHardware(false)
                            .transformations(RoundedCornersTransformation(20f))
                            .build()
                        val drawable = Coil.imageLoader(appContext).execute(req).drawable
                        (drawable as? BitmapDrawable)?.bitmap
                    }.getOrNull()
                    if (bmp != null) {
                        cachedArtUrl = artUrl
                        cachedBitmap = bmp
                        val currentIds = manager.getAppWidgetIds(
                            ComponentName(appContext, SonicPulseWidgetProvider::class.java)
                        )
                        if (currentIds.isNotEmpty() && lastArtUrl == artUrl) {
                            pushRemoteViews(appContext, manager, currentIds, lastTitle, lastArtist, lastPlaying, bmp)
                        }
                    }
                }
            }
        }

        private fun pushRemoteViews(
            context: Context,
            manager: AppWidgetManager,
            ids: IntArray,
            title: String,
            artist: String,
            isPlaying: Boolean,
            artBitmap: Bitmap?
        ) {
            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            }
            val openPending = PendingIntent.getActivity(
                context,
                100,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val prevPending = serviceActionPendingIntent(context, PlaybackService.ACTION_WIDGET_PREV, 101)
            val playPausePending = serviceActionPendingIntent(context, PlaybackService.ACTION_WIDGET_PLAY_PAUSE, 102)
            val nextPending = serviceActionPendingIntent(context, PlaybackService.ACTION_WIDGET_NEXT, 103)

            for (id in ids) {
                val views = RemoteViews(context.packageName, R.layout.widget_music_player).apply {
                    setTextViewText(R.id.widgetTitle, title)
                    setTextViewText(R.id.widgetArtist, artist)
                    setImageViewResource(
                        R.id.widgetPlayPause,
                        if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
                    )
                    if (artBitmap != null) {
                        setImageViewBitmap(R.id.widgetArt, artBitmap)
                    } else {
                        setImageViewResource(R.id.widgetArt, R.drawable.ic_launcher_fg)
                    }
                    setOnClickPendingIntent(R.id.widgetRoot, openPending)
                    setOnClickPendingIntent(R.id.widgetPrev, prevPending)
                    setOnClickPendingIntent(R.id.widgetPlayPause, playPausePending)
                    setOnClickPendingIntent(R.id.widgetNext, nextPending)
                }
                manager.updateAppWidget(id, views)
            }
        }

        private fun serviceActionPendingIntent(
            context: Context,
            action: String,
            requestCode: Int
        ): PendingIntent {
            val intent = Intent(context, PlaybackService::class.java).setAction(action)
            return PendingIntent.getService(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
