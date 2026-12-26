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
 * when network connectivity recovers after an outage (debounced, zero polling).
 */
class AndroidNetworkMonitor(
    context: Context,
    private val onNetworkRecovered: () -> Unit,
) {
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val registered = AtomicBoolean(false)
    private val lastNotifyElapsedMs = AtomicLong(0L)
    private val hadLostNetwork = AtomicBoolean(false)

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val now = SystemClock.elapsedRealtime()
            val prev = lastNotifyElapsedMs.get()
            if (hadLostNetwork.getAndSet(false) || now - prev >= 15_000L) {
                if (now - prev >= 2_000L && lastNotifyElapsedMs.compareAndSet(prev, now)) {
                    onNetworkRecovered()
                }
            }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                hadLostNetwork.getAndSet(false)
            ) {
                val now = SystemClock.elapsedRealtime()
                val prev = lastNotifyElapsedMs.get()
                if (now - prev >= 2_000L && lastNotifyElapsedMs.compareAndSet(prev, now)) {
                    onNetworkRecovered()
                }
            }
        }

        override fun onLost(network: Network) {
            hadLostNetwork.set(true)
        }
    }

    fun start() {
        val cm = connectivityManager ?: return
        if (registered.compareAndSet(false, true)) {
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
