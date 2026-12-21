package com.sonicpulse.music.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import com.metrolist.innertubex.extraction.AudioQuality
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToLong

data class NetworkQualitySnapshot(
    val connected: Boolean = true,
    val isWifi: Boolean = false,
    val isCellular: Boolean = false,
    val isMetered: Boolean = false,
    val linkDownstreamKbps: Int = 0,
    val measuredKbps: Long = 0L,
    val networkScope: String = "initial",
) {
    /**
     * Resolves what actual AudioQuality tier should be used when the user selects AUTO.
     * - Slow network (< 400 kbps measured, or link < 500 kbps) -> LOW (~48-64 kbps)
     * - Metered cellular with moderate speed (< 1200 kbps) -> LOW (~48-64 kbps)
     * - Fast Wi-Fi / 4G / 5G -> HIGH (128-256 kbps)
     */
    fun recommendedAutoQuality(): AudioQuality {
        if (!connected) return AudioQuality.LOW
        val effectiveKbps = when {
            measuredKbps > 0L -> measuredKbps
            linkDownstreamKbps > 0 -> linkDownstreamKbps.toLong()
            isWifi && !isMetered -> 10_000L
            isCellular -> 800L
            else -> 2_000L
        }
        return when {
            effectiveKbps < 400L -> AudioQuality.LOW
            isCellular && isMetered && effectiveKbps < 1_200L -> AudioQuality.LOW
            else -> AudioQuality.HIGH
        }
    }

    fun humanSummary(): String {
        if (!connected) return "Offline"
        val transport = when {
            isWifi -> "Wi-Fi"
            isCellular -> "Mobile data"
            else -> "Network"
        }
        val tier = when (recommendedAutoQuality()) {
            AudioQuality.LOW -> "Data saver (~50 kbps)"
            else -> "High (128–256 kbps)"
        }
        val speedPart = if (measuredKbps > 0L) {
            if (measuredKbps >= 1000L) {
                String.format(java.util.Locale.US, " · %.1f Mbps", measuredKbps / 1000.0)
            } else {
                " · ${measuredKbps} kbps"
            }
        } else {
            ""
        }
        return "$transport$speedPart → $tier"
    }
}

/**
 * Metrolist-inspired network state & EMA bandwidth meter.
 * Monitors Wi-Fi / Cellular transitions via ConnectivityManager and measures real audio
 * stream throughput so AUTO quality smoothly drops to ~48-64 kbps on slow links and
 * scales up to 128-256 kbps on fast links.
 */
object NetworkQualityMonitor {
    private const val TAG = "NetworkQualityMonitor"
    private const val EMA_ALPHA = 0.25
    private const val MIN_SAMPLE_BYTES = 8 * 1024L
    private const val MIN_SAMPLE_MS = 20L

    @Volatile
    private var initialized = false

    @Volatile
    private var connectivityManager: ConnectivityManager? = null

    @Volatile
    private var onScopeChanged: (() -> Unit)? = null

    private val emaKbpsBits = AtomicLong(0L) // Double bits of smoothed kbps

    private val _snapshot = MutableStateFlow(NetworkQualitySnapshot())
    val snapshot: StateFlow<NetworkQualitySnapshot> = _snapshot.asStateFlow()

    fun init(context: Context, onNetworkScopeChanged: (() -> Unit)? = null) {
        if (onNetworkScopeChanged != null) {
            onScopeChanged = onNetworkScopeChanged
        }
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            connectivityManager = cm
            updateFromCurrentNetwork(notifyScopeChange = false)
            if (cm != null) {
                runCatching {
                    cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            updateFromCurrentNetwork(notifyScopeChange = true)
                        }

                        override fun onLost(network: Network) {
                            updateFromCurrentNetwork(notifyScopeChange = true)
                        }

                        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                            updateFromCurrentNetwork(notifyScopeChange = false)
                        }
                    })
                }.onFailure {
                    Log.w(TAG, "Failed to register network callback: ${it.message}")
                }
            }
            initialized = true
        }
    }

    /**
     * Resolves the effective AudioQuality to request from StreamResolver.
     * - User LOW -> always AudioQuality.LOW (strict ~48-64 kbps)
     * - User HIGH -> always AudioQuality.HIGH
     * - User MP4 -> always AudioQuality.MP4
     * - User AUTO -> dynamically adapts to current network + measured throughput!
     */
    fun resolveEffectiveQuality(preference: AudioQuality = AccountPrefs.audioQuality): AudioQuality {
        updateFromCurrentNetwork(notifyScopeChange = false)
        return when (preference) {
            AudioQuality.AUTO -> _snapshot.value.recommendedAutoQuality()
            else -> preference
        }
    }

    /**
     * Records a completed network audio read so AUTO mode adapts to real throughput.
     */
    fun recordTransfer(bytesRead: Long, durationMs: Long) {
        if (bytesRead < MIN_SAMPLE_BYTES || durationMs < MIN_SAMPLE_MS) return
        val instantKbps = ((bytesRead * 8.0) / durationMs.toDouble()).coerceIn(32.0, 200_000.0)
        val prevBits = emaKbpsBits.get()
        val prev = Double.fromBits(prevBits)
        val next = if (prev <= 0.0) instantKbps else (EMA_ALPHA * instantKbps + (1.0 - EMA_ALPHA) * prev)
        emaKbpsBits.set(next.toRawBits())
        val rounded = next.roundToLong()
        val current = _snapshot.value
        if (kotlin.math.abs(current.measuredKbps - rounded) >= 25L || current.measuredKbps == 0L) {
            _snapshot.value = current.copy(measuredKbps = rounded)
        }
    }

    private fun updateFromCurrentNetwork(notifyScopeChange: Boolean) {
        val cm = connectivityManager ?: return
        val active = runCatching { cm.activeNetwork }.getOrNull()
        val caps = active?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
        val connected = active != null && caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
        val isCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val isMetered = if (caps != null) {
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        } else {
            runCatching { cm.isActiveNetworkMetered }.getOrDefault(false)
        }
        val downstreamKbps = caps?.linkDownstreamBandwidthKbps?.coerceAtLeast(0) ?: 0
        val handle = if (active != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            active.networkHandle.toString()
        } else {
            "none"
        }
        val newScope = if (!connected) "offline" else "net-$handle-${if (isWifi) "w" else if (isCellular) "c" else "o"}"
        val prev = _snapshot.value
        val scopeChanged = prev.networkScope != "initial" && prev.networkScope != newScope
        if (scopeChanged) {
            // Reset stale bandwidth measurement when switching between Wi-Fi and cellular
            emaKbpsBits.set(0L)
        }
        val measured = Double.fromBits(emaKbpsBits.get()).roundToLong().coerceAtLeast(0L)
        _snapshot.value = NetworkQualitySnapshot(
            connected = connected,
            isWifi = isWifi,
            isCellular = isCellular,
            isMetered = isMetered,
            linkDownstreamKbps = downstreamKbps,
            measuredKbps = measured,
            networkScope = newScope,
        )
        if (notifyScopeChange && scopeChanged) {
            Log.i(TAG, "Network scope changed (${prev.networkScope} -> $newScope); invalidating stale stream URLs")
            onScopeChanged?.invoke()
        }
    }
}
