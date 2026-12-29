package io.github.luissuarez.frama.platform

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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

    private fun notifyRecoveredIfDebounced(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val prev = lastNotifyElapsedMs.get()
        if (force || now - prev >= 15_000L) {
            if (now - prev >= 2_000L && lastNotifyElapsedMs.compareAndSet(prev, now)) {
                onNetworkRecovered()
            }
        }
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
            val caps = connectivityManager?.getNetworkCapabilities(network)
            val isUnmetered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
            val wasMetered = lastObservedMetered.getAndSet(!isUnmetered)
            val hadOutage = hadLostNetwork.getAndSet(false)
            if (isUnmetered && (hadOutage || wasMetered)) {
                notifyUnmeteredIfDebounced()
            } else if (!isUnmetered && !wasMetered) {
                notifyMeteredEnteredIfDebounced()
            }
            notifyRecoveredIfDebounced(force = hadOutage || (isUnmetered && wasMetered))
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (!hasInternet) return
            val isUnmetered = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            val wasMetered = lastObservedMetered.getAndSet(!isUnmetered)
            val hadOutage = hadLostNetwork.getAndSet(false)
            if (isUnmetered && (wasMetered || hadOutage)) {
                notifyUnmeteredIfDebounced()
                notifyRecoveredIfDebounced(force = true)
            } else if (!isUnmetered && !wasMetered) {
                notifyMeteredEnteredIfDebounced()
            } else if (hadOutage) {
                notifyRecoveredIfDebounced(force = true)
            }
        }

        override fun onLost(network: Network) {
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
            runCatching { cm.unregisterNetworkCallback(callback) }
        }
    }
}
