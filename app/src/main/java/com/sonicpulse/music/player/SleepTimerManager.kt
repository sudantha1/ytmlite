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

object SleepTimerManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var timerJob: Job? = null

    private val _remainingMs = MutableStateFlow(0L)
    val remainingMs: StateFlow<Long> = _remainingMs.asStateFlow()

    val isActive: Boolean
        get() = _remainingMs.value > 0L

    @Volatile
    private var onExpireCallback: (() -> Unit)? = null

    fun bindPauseAction(callback: (() -> Unit)?) {
        onExpireCallback = callback
    }

    fun start(minutes: Int) {
        cancel()
        if (minutes <= 0) return
        val endAt = System.currentTimeMillis() + minutes * 60_000L
        _remainingMs.value = minutes * 60_000L
        timerJob = scope.launch {
            while (true) {
                val left = (endAt - System.currentTimeMillis()).coerceAtLeast(0L)
                _remainingMs.value = left
                if (left <= 0L) {
                    onExpireCallback?.invoke()
                    break
                }
                delay(1_000L)
            }
        }
    }

    fun cancel() {
        timerJob?.cancel()
        timerJob = null
        _remainingMs.value = 0L
    }
}
