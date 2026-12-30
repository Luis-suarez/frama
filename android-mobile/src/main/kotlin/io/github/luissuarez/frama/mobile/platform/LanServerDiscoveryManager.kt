package io.github.luissuarez.frama.mobile.platform

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import io.github.luissuarez.frama.domain.LanDiscoveredServer
import io.github.luissuarez.frama.domain.ServerKind
import io.github.luissuarez.frama.domain.isAllowedPrivateLanIp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.Executors

/**
 * Real LAN server discovery combining Android NSD (mDNS) and UDP 7359 Emby/Jellyfin broadcast.
 *
 * Security guardrail (docs/pitfalls.md):
 * Every discovered endpoint MUST resolve to a verified RFC1918 or CGNAT (`100.64.0.0/10`) private IP
 * (rejecting public IPs, loopback, and cloud metadata `169.254.x.x`) to prevent public Wi-Fi spoofing.
 */
class LanServerDiscoveryManager(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val callbackExecutor = Executors.newSingleThreadExecutor()

    private val _servers = MutableStateFlow<List<LanDiscoveredServer>>(emptyList())
    val servers: StateFlow<List<LanDiscoveredServer>> = _servers.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val activeListeners = mutableListOf<NsdManager.DiscoveryListener>()
    private val activeInfoCallbacks = mutableListOf<Any>()
    private val legacyResolveLock = Any()
    private val legacyResolveQueue = ArrayDeque<Triple<NsdServiceInfo, ServerKind, Long>>()
    private var legacyResolveInFlight: Boolean = false
    @Volatile
    private var scanJob: Job? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val scanGen = java.util.concurrent.atomic.AtomicLong(0L)

    fun startScan(durationMs: Long = 8_000L) {
        stopScan()
        val gen = scanGen.incrementAndGet()
        _servers.value = emptyList()
        _isScanning.value = true

        runCatching {
            multicastLock = wifiManager?.createMulticastLock("frama_lan_discovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }

        startNsdDiscovery(gen)
        scanJob = scope.launch(Dispatchers.IO) {
            runUdpBroadcastDiscovery(gen)
            delay(durationMs)
            if (scanGen.get() == gen) {
                stopScan()
            }
        }
    }

    fun stopScan() {
        scanGen.incrementAndGet()
        scanJob?.cancel()
        scanJob = null
        val manager = nsdManager
        synchronized(activeListeners) {
            activeListeners.forEach { listener ->
                runCatching { manager?.stopServiceDiscovery(listener) }
            }
            activeListeners.clear()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            synchronized(activeInfoCallbacks) {
                activeInfoCallbacks.forEach { cb ->
                    (cb as? NsdManager.ServiceInfoCallback)?.let { infoCb ->
                        runCatching { manager?.unregisterServiceInfoCallback(infoCb) }
                    }
                }
                activeInfoCallbacks.clear()
            }
        }
        synchronized(legacyResolveLock) {
            legacyResolveQueue.clear()
            legacyResolveInFlight = false
        }
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }
        multicastLock = null
        _isScanning.value = false
    }

    fun close() {
        stopScan()
        runCatching { callbackExecutor.shutdownNow() }
    }

    private fun startNsdDiscovery(gen: Long) {
        val manager = nsdManager ?: return
        val serviceTypes = listOf(
            "_emby._tcp." to ServerKind.EMBY,
            "_jellyfin._tcp." to ServerKind.JELLYFIN,
            "_plexmediasvr._tcp." to ServerKind.PLEX,
            "_http._tcp." to null,
        )
        serviceTypes.forEach { (serviceType, hintedKind) ->
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) = Unit
                override fun onDiscoveryStopped(serviceType: String) = Unit
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    if (scanGen.get() != gen) return
                    val lowerName = serviceInfo.serviceName.orEmpty().lowercase()
                    val resolvedKind = hintedKind ?: when {
                        "emby" in lowerName -> ServerKind.EMBY
                        "jellyfin" in lowerName -> ServerKind.JELLYFIN
                        "plex" in lowerName -> ServerKind.PLEX
                        "fnos" in lowerName || "trim" in lowerName || "飞牛" in lowerName -> ServerKind.FNOS
                        else -> return
                    }
                    resolveNsdService(manager, serviceInfo, resolvedKind, gen)
                }
            }
            runCatching {
                manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
                synchronized(activeListeners) {
                    activeListeners += listener
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveNsdService(
        manager: NsdManager,
        serviceInfo: NsdServiceInfo,
        kind: ServerKind,
        gen: Long,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                val callback = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                        synchronized(activeInfoCallbacks) { activeInfoCallbacks.remove(this) }
                    }
                    override fun onServiceLost() = Unit
                    override fun onServiceInfoCallbackUnregistered() {
                        synchronized(activeInfoCallbacks) { activeInfoCallbacks.remove(this) }
                    }
                    override fun onServiceUpdated(updated: NsdServiceInfo) {
                        if (scanGen.get() != gen) {
                            runCatching { manager.unregisterServiceInfoCallback(this) }
                            return
                        }
                        val ip = updated.hostAddresses
                            .mapNotNull { it.hostAddress }
                            .firstOrNull(::isAllowedPrivateLanIp)
                        val port = updated.port
                        if (ip != null && port in 1..65_535) {
                            publishDiscovered(
                                name = updated.serviceName?.takeIf { it.isNotBlank() } ?: kind.displayLabel,
                                kind = kind,
                                hostIp = ip,
                                port = port,
                                source = "局域网发现",
                                gen = gen,
                            )
                        }
                        runCatching { manager.unregisterServiceInfoCallback(this) }
                    }
                }
                synchronized(activeInfoCallbacks) { activeInfoCallbacks += callback }
                manager.registerServiceInfoCallback(serviceInfo, callbackExecutor, callback)
            }
        } else {
            // Android 9–13 (API 28–33) NsdManager only permits one active resolveService() call at a time;
            // concurrent calls fail with FAILURE_ALREADY_ACTIVE (3). Serialize resolutions via an explicit queue.
            synchronized(legacyResolveLock) {
                val duplicate = legacyResolveQueue.any { (queued, _, queuedGen) ->
                    queuedGen == gen &&
                        queued.serviceName == serviceInfo.serviceName &&
                        queued.serviceType == serviceInfo.serviceType
                }
                if (!duplicate) {
                    legacyResolveQueue.addLast(Triple(serviceInfo, kind, gen))
                }
                if (!legacyResolveInFlight) {
                    legacyResolveInFlight = true
                    drainNextLegacyResolveLocked(manager)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun drainNextLegacyResolveLocked(manager: NsdManager) {
        while (legacyResolveQueue.isNotEmpty()) {
            val (nextInfo, nextKind, nextGen) = legacyResolveQueue.removeFirst()
            if (scanGen.get() != nextGen) {
                continue
            }
            val dispatched = runCatching {
                manager.resolveService(
                    nextInfo,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                            onLegacyResolveFinished(manager)
                        }

                        override fun onServiceResolved(info: NsdServiceInfo) {
                            if (scanGen.get() == nextGen) {
                                val ip = info.host?.hostAddress?.takeIf(::isAllowedPrivateLanIp)
                                val port = info.port.takeIf { it in 1..65_535 }
                                if (ip != null && port != null) {
                                    publishDiscovered(
                                        name = info.serviceName?.takeIf { it.isNotBlank() } ?: nextKind.displayLabel,
                                        kind = nextKind,
                                        hostIp = ip,
                                        port = port,
                                        source = "局域网发现",
                                        gen = nextGen,
                                    )
                                }
                            }
                            onLegacyResolveFinished(manager)
                        }
                    },
                )
                true
            }.getOrDefault(false)
            if (dispatched) {
                return
            }
        }
        legacyResolveInFlight = false
    }

    private fun onLegacyResolveFinished(manager: NsdManager) {
        synchronized(legacyResolveLock) {
            drainNextLegacyResolveLocked(manager)
        }
    }

    private fun collectUdpBroadcastTargets(): List<InetAddress> {
        val targets = linkedSetOf<InetAddress>()
        runCatching { targets += InetAddress.getByName("255.255.255.255") }
        runCatching {
            val ifaces = java.net.NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                nif.interfaceAddresses?.forEach { ifaceAddr ->
                    val bcast = ifaceAddr.broadcast ?: return@forEach
                    val host = bcast.hostAddress.orEmpty()
                    if (host.isNotBlank() && !bcast.isLoopbackAddress) {
                        targets += bcast
                    }
                }
            }
        }
        return targets.toList()
    }

    private suspend fun runUdpBroadcastDiscovery(gen: Long) {
        val probes = listOf(
            "who is EmbyServer?" to ServerKind.EMBY,
            "who is JellyfinServer?" to ServerKind.JELLYFIN,
        )
        val broadcastTargets = collectUdpBroadcastTargets()
        if (broadcastTargets.isEmpty()) return
        // Use separate sockets per probe protocol in parallel so custom-named Jellyfin servers
        // (e.g. "客厅影院") replying to `who is JellyfinServer?` are authoritatively typed as
        // JELLYFIN instead of being misclassified as EMBY.
        kotlinx.coroutines.coroutineScope {
            probes.forEach { (payload, probeKind) ->
                launch(Dispatchers.IO) {
                    runSingleUdpProbe(
                        gen = gen,
                        payload = payload,
                        probeKind = probeKind,
                        broadcastTargets = broadcastTargets,
                    )
                }
            }
        }
    }

    private suspend fun runSingleUdpProbe(
        gen: Long,
        payload: String,
        probeKind: ServerKind,
        broadcastTargets: List<InetAddress>,
    ) {
        runCatching {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 450
                val bytes = payload.toByteArray(Charsets.UTF_8)
                broadcastTargets.forEach { targetAddr ->
                    val packet = DatagramPacket(bytes, bytes.size, targetAddr, UDP_DISCOVERY_PORT)
                    runCatching { socket.send(packet) }
                }

                val buf = ByteArray(2048)
                val deadline = System.currentTimeMillis() + 2_400L
                while (System.currentTimeMillis() < deadline &&
                    kotlinx.coroutines.currentCoroutineContext().isActive &&
                    scanGen.get() == gen
                ) {
                    val recv = DatagramPacket(buf, buf.size)
                    try {
                        socket.receive(recv)
                    } catch (_: java.net.SocketTimeoutException) {
                        // Keep listening until the full 2.4s window elapses so waking Wi-Fi NAS
                        // servers replying after 450ms are never missed.
                        continue
                    } catch (_: Throwable) {
                        break
                    }
                    val senderIp = recv.address?.hostAddress?.takeIf(::isAllowedPrivateLanIp) ?: continue
                    val body = String(recv.data, 0, recv.length, Charsets.UTF_8).trim()
                    parseUdpDiscoveryPayload(body, senderIp, defaultKind = probeKind)?.let { found ->
                        val parsedScheme = found.url.substringBefore("://", "").lowercase()
                            .takeIf { it == "http" || it == "https" }
                        publishDiscovered(
                            name = found.name,
                            kind = found.serverKind,
                            hostIp = found.hostIp,
                            port = found.port,
                            source = found.discoverySource,
                            gen = gen,
                            schemeOverride = parsedScheme,
                        )
                    }
                }
            }
        }
    }

    private fun publishDiscovered(
        name: String,
        kind: ServerKind,
        hostIp: String,
        port: Int,
        source: String,
        gen: Long,
        schemeOverride: String? = null,
    ) {
        if (scanGen.get() != gen) return
        if (!isAllowedPrivateLanIp(hostIp)) return
        val formattedHost = if (':' in hostIp && !hostIp.startsWith('[')) "[$hostIp]" else hostIp
        val scheme = schemeOverride?.lowercase()?.takeIf { it == "http" || it == "https" }
            ?: if (port in setOf(443, 8920, 5667)) "https" else "http"
        val url = "$scheme://$formattedHost:$port"
        val id = "${kind.storageKey}::$hostIp:$port"
        val entry = LanDiscoveredServer(
            id = id,
            name = name.trim().ifEmpty { kind.displayLabel },
            serverKind = kind,
            url = url,
            hostIp = hostIp,
            port = port,
            discoverySource = source,
        )
        _servers.update { existing ->
            if (existing.any { it.id == id }) existing else existing + entry
        }
    }

    companion object {
        private const val UDP_DISCOVERY_PORT = 7359

        private val JSON_STRING_FIELD_REGEX = Regex(
            pattern = "\"([A-Za-z0-9_]+)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"",
        )

        private fun extractJsonStringField(rawJson: String, fieldName: String): String? {
            for (match in JSON_STRING_FIELD_REGEX.findAll(rawJson)) {
                if (match.groupValues[1].equals(fieldName, ignoreCase = true)) {
                    return match.groupValues[2]
                        .replace("\\/", "/")
                        .replace("\\\"", "\"")
                        .replace("\\\\", "\\")
                }
            }
            return null
        }

        /**
         * Pure parser for Emby / Jellyfin UDP 7359 discovery responses.
         * Never trusts spoofed public hosts in JSON `Address`: uses verified packet source IP
         * or requires JSON host literal to also pass [isAllowedPrivateLanIp].
         */
        internal fun parseUdpDiscoveryPayload(
            rawJson: String,
            verifiedSenderIp: String,
            defaultKind: ServerKind = ServerKind.EMBY,
        ): LanDiscoveredServer? {
            if (!isAllowedPrivateLanIp(verifiedSenderIp)) return null
            val trimmed = rawJson.trim()
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
            val name = extractJsonStringField(trimmed, "Name")?.trim().orEmpty().ifEmpty { "局域网媒体服务器" }
            val address = extractJsonStringField(trimmed, "Address")?.trim().orEmpty()
            val parsedUri = runCatching { URI(address) }.getOrNull()
            val rawUriHost = parsedUri?.host?.trim()?.trim('[', ']')
            // Never allow a LAN broadcaster to redirect traffic to a DIFFERENT LAN host.
            val candidateHost = if (rawUriHost != null && rawUriHost.equals(verifiedSenderIp.trim('[', ']'), ignoreCase = true)) {
                rawUriHost
            } else {
                verifiedSenderIp.trim('[', ']')
            }
            val scheme = parsedUri?.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: "http"
            val formattedHost = if (':' in candidateHost) "[$candidateHost]" else candidateHost
            val port = parsedUri?.port?.takeIf { it in 1..65_535 } ?: if (scheme == "https") 8920 else 8096
            val lowerAll = "$name $address".lowercase()
            val kind = when {
                defaultKind == ServerKind.JELLYFIN -> ServerKind.JELLYFIN
                "jellyfin" in lowerAll -> ServerKind.JELLYFIN
                else -> defaultKind
            }
            return LanDiscoveredServer(
                id = "${kind.storageKey}::$candidateHost:$port",
                name = name,
                serverKind = kind,
                url = "$scheme://$formattedHost:$port",
                hostIp = candidateHost,
                port = port,
                discoverySource = "局域网广播",
            )
        }
    }
}
