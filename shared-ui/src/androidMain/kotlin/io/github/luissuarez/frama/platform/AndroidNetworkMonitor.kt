package io.github.luissuarez.frama.platform

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure network state-transition evaluator ensuring that recovering from an outage onto metered
 * cellular (Wi-Fi -> Lost -> 5G/4G) STILL emits `notifyRecovered` (to auto-heal error screens and
 * flush offline SQLite sync queues) alongside `notifyMeteredEntered` (to enforce cellular caps and
 * Wi-Fi-only download pauses).
 */
data class NetworkTransitionDecision(
    val notifyMeteredEntered: Boolean,
    val notifyUnmetered: Boolean,
    val notifyRecovered: Boolean,
)

fun evaluateNetworkTransition(
    isUnmetered: Boolean,
    wasMetered: Boolean,
    hadOutage: Boolean,
): NetworkTransitionDecision = NetworkTransitionDecision(
    notifyMeteredEntered = !isUnmetered && !wasMetered,
    notifyUnmetered = isUnmetered && (wasMetered || hadOutage),
    notifyRecovered = hadOutage || (isUnmetered && wasMetered),
)

/**
 * Guard for delayed trailing recovery callbacks so a second outage occurring inside the 2s
 * debounce window NEVER fires a spurious recovery while offline and NEVER consumes `hadLostNetwork`.
 */
fun shouldFireTrailingRecovery(
    registered: Boolean,
    hasInternetNow: Boolean,
): Boolean = registered && hasInternetNow

/**
 * Lightweight Android ConnectivityManager monitor that triggers offline playback queue flushing
 * when network connectivity recovers after an outage AND notifies listeners when transitioning
 * seamlessly from metered cellular (5G/4G) to unmetered Wi-Fi without an intermediate `onLost`.
 */
class AndroidNetworkMonitor(
    context: Context,
    private val onNetworkRecovered: () -> Unit,
    private val onUnmeteredNetworkAvailable: (() -> Unit)?,
    private val onMeteredNetworkEntered: (() -> Unit)? = null,
) {
    /** Secondary constructor preserves trailing-lambda compatibility for `:android-tv`. */
    constructor(
        context: Context,
        onNetworkRecovered: () -> Unit,
    ) : this(context, onNetworkRecovered, null, null)
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val registered = AtomicBoolean(false)
    private val lastNotifyElapsedMs = AtomicLong(0L)
    private val lastUnmeteredNotifyElapsedMs = AtomicLong(0L)
    private val lastMeteredNotifyElapsedMs = AtomicLong(0L)
    private val hadLostNetwork = AtomicBoolean(false)
    private val lastObservedMetered = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val trailingRecoveryRunnable = Runnable {
        if (!registered.get()) return@Runnable
        val activeCaps = connectivityManager?.let { cm ->
            runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
        }
        val hasInternetNow = activeCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        if (!shouldFireTrailingRecovery(registered = true, hasInternetNow = hasInternetNow)) {
            // Preserve `hadLostNetwork = true` if offline again so real reconnect later is NOT swallowed.
            return@Runnable
        }
        if (hadLostNetwork.compareAndSet(true, false)) {
            notifyRecoveredIfDebounced(force = true)
        }
    }

    private fun notifyRecoveredIfDebounced(force: Boolean): Boolean {
        val now = SystemClock.elapsedRealtime()
        val prev = lastNotifyElapsedMs.get()
        if (force || now - prev >= 15_000L) {
            if (now - prev >= 2_000L && lastNotifyElapsedMs.compareAndSet(prev, now)) {
                onNetworkRecovered()
                return true
            }
        }
        return false
    }

    private fun notifyUnmeteredIfDebounced() {
        val cb = onUnmeteredNetworkAvailable ?: return
        val now = SystemClock.elapsedRealtime()
        val prev = lastUnmeteredNotifyElapsedMs.get()
        if (now - prev >= 1_500L && lastUnmeteredNotifyElapsedMs.compareAndSet(prev, now)) {
            cb()
        }
    }

    private fun notifyMeteredEnteredIfDebounced() {
        val cb = onMeteredNetworkEntered ?: return
        val now = SystemClock.elapsedRealtime()
        val prev = lastMeteredNotifyElapsedMs.get()
        if (now - prev >= 1_500L && lastMeteredNotifyElapsedMs.compareAndSet(prev, now)) {
            cb()
        }
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            // Android SDK contract: never synchronously poll getNetworkCapabilities(network) or
            // fire premature recovery callbacks inside onAvailable() before NET_CAPABILITY_INTERNET
            // is confirmed by onCapabilitiesChanged().
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (!hasInternet) return
            val isUnmetered = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            val wasMetered = lastObservedMetered.getAndSet(!isUnmetered)
            val hadOutage = hadLostNetwork.getAndSet(false)
            val decision = evaluateNetworkTransition(
                isUnmetered = isUnmetered,
                wasMetered = wasMetered,
                hadOutage = hadOutage,
            )
            // Enforce metered cellular policy FIRST before triggering recovery so Wi-Fi-only
            // downloads are paused before any network-recovery hooks run.
            if (decision.notifyMeteredEntered) {
                notifyMeteredEnteredIfDebounced()
            }
            if (decision.notifyUnmetered) {
                notifyUnmeteredIfDebounced()
            }
            if (decision.notifyRecovered) {
                if (!notifyRecoveredIfDebounced(force = true)) {
                    // Preserve outage flag and schedule a trailing flush right after the 2s debounce
                    // window so <2s sub-second flap recoveries NEVER silently drop `onNetworkRecovered`.
                    hadLostNetwork.set(true)
                    mainHandler.removeCallbacks(trailingRecoveryRunnable)
                    mainHandler.postDelayed(trailingRecoveryRunnable, 2_050L)
                }
            }
        }

        override fun onLost(network: Network) {
            mainHandler.removeCallbacks(trailingRecoveryRunnable)
            hadLostNetwork.set(true)
        }
    }

    fun start() {
        val cm = connectivityManager ?: return
        if (registered.compareAndSet(false, true)) {
            val initCaps = runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
            lastObservedMetered.set(
                initCaps != null && !initCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            )
            runCatching { cm.registerDefaultNetworkCallback(callback) }
                .onFailure { registered.set(false) }
        }
    }

    fun stop() {
        val cm = connectivityManager ?: return
        if (registered.compareAndSet(true, false)) {
            mainHandler.removeCallbacks(trailingRecoveryRunnable)
            runCatching { cm.unregisterNetworkCallback(callback) }
        }
    }
}
