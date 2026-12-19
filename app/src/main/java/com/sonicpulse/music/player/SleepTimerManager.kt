package com.sonicpulse.music.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Counts down to the moment playback should stop.
 *
 * `remainingMs` is -1 while the timer is waiting for the end of the current song, a positive number
 * of milliseconds for a timed countdown, and 0 when nothing is running.
 *
 * [onPlaybackTick] exists for the "fade out in final minute" option. The manager cannot read the
 * player, so the service hands it the position and duration on a short tick and gets back the volume
 * the player should be at. Doing the arithmetic here rather than in the service keeps both timer modes
 * (a fixed countdown, and end-of-song) using one fade rule, which is the difference between a timer
 * that slides out gently and one that stops mid-word.
 */
object SleepTimerManager {

    private const val FADE_WINDOW_MS = 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var timerJob: Job? = null

    private val _remainingMs = MutableStateFlow(0L)
    val remainingMs: StateFlow<Long> = _remainingMs.asStateFlow()

    val isActive: Boolean
        get() = _remainingMs.value > 0L || isWaitingForSongEnd

    @Volatile
    var isWaitingForSongEnd: Boolean = false
        private set

    @Volatile
    private var onExpireCallback: (() -> Unit)? = null
    @Volatile
    private var pauseOnExpire = true

    /** Whether the last minute should ramp to silence. Set when the timer is armed. */
    @Volatile
    var fadeLastMinute: Boolean = false
        private set

    /** Volume the player is asked to hold, 1f when no fade is in progress. */
    @Volatile
    var targetVolume: Float = 1f
        private set

    fun bindPauseAction(callback: (() -> Unit)?) {
        onExpireCallback = callback
    }

    fun startAtEndOfSong(pauseWhenDone: Boolean = true, fade: Boolean = false) {
        cancel()
        pauseOnExpire = pauseWhenDone
        fadeLastMinute = fade
        isWaitingForSongEnd = true
        _remainingMs.value = -1L
    }

    fun onCurrentSongEnded(): Boolean {
        if (!isWaitingForSongEnd) return false
        isWaitingForSongEnd = false
        targetVolume = 1f
        _remainingMs.value = 0L
        if (pauseOnExpire) onExpireCallback?.invoke()
        return true
    }

    /**
     * Called by the service with the current position and the item's duration. Returns the volume the
     * player should be holding. A duration of 0 means the item has not reported one yet, in which
     * case nothing is faded rather than risk sliding out a track whose length is unknown.
     */
    fun onPlaybackTick(positionMs: Long, durationMs: Long): Float {
        val wanted = when {
            !fadeLastMinute -> 1f
            isWaitingForSongEnd && durationMs > 0L ->
                ((durationMs - positionMs).coerceAtLeast(0L).toFloat() / FADE_WINDOW_MS).coerceIn(0f, 1f)
            _remainingMs.value > 0L ->
                (_remainingMs.value.toFloat() / FADE_WINDOW_MS).coerceIn(0f, 1f)
            else -> 1f
        }
        targetVolume = wanted
        return wanted
    }

    fun start(minutes: Int, pauseWhenDone: Boolean = true, fade: Boolean = false) {
        cancel()
        if (minutes <= 0) return
        pauseOnExpire = pauseWhenDone
        fadeLastMinute = fade
        val endAt = System.currentTimeMillis() + minutes * 60_000L
        _remainingMs.value = minutes * 60_000L
        timerJob = scope.launch {
            while (true) {
                val left = (endAt - System.currentTimeMillis()).coerceAtLeast(0L)
                _remainingMs.value = left
                if (left <= 0L) {
                    targetVolume = 1f
                    if (pauseOnExpire) onExpireCallback?.invoke()
                    break
                }
                delay(1_000L)
            }
        }
    }

    fun cancel() {
        timerJob?.cancel()
        timerJob = null
        isWaitingForSongEnd = false
        fadeLastMinute = false
        targetVolume = 1f
        _remainingMs.value = 0L
    }
}
