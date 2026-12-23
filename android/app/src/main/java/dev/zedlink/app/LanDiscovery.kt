package dev.zedlink.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap

data class ResolvedRoute(
    val endpoint: String,
    val tlsPinSha256: String?,
    val isDirectLan: Boolean,
)

/**
 * Discovers a paired ZedLink gateway directly on the local Wi-Fi or phone hotspot
 * using Android NsdManager (_zedlink._tcp.) plus native .local DNS fallback.
 * Every candidate is verified against both the pinned SHA-256 TLS fingerprint and gateway_id.
 */
class LanDiscovery(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences("zedlink-profile", Context.MODE_PRIVATE)
    private val lastGoodLanByGateway = ConcurrentHashMap<String, String>()

    fun clearCache(gatewayId: String) {
        val key = gatewayId.lowercase()
        lastGoodLanByGateway.remove(key)
        preferences.edit().remove(lastLanPrefKey(key)).apply()
    }

    suspend fun resolvePreferredRoute(
        profile: ConnectionProfile,
        probeTimeoutMs: Long = 1_800L,
    ): ResolvedRoute {
        val pin = PinnedTls.normalizePin(profile.lanTlsSha256)
        val lanPort = profile.lanPort?.takeIf { it in 1..65535 }
        if (pin == null || lanPort == null) {
            return ResolvedRoute(profile.endpoint.trimEnd('/'), null, isDirectLan = false)
        }

        val hasLocalNet = withContext(Dispatchers.IO) { isLocalNetworkAvailable(appContext) }
        if (!hasLocalNet) {
            return ResolvedRoute(profile.endpoint.trimEnd('/'), null, isDirectLan = false)
        }

        val gatewayKey = profile.gatewayId.lowercase()
        val winner = CompletableDeferred<String>()
        val tried = ConcurrentHashMap.newKeySet<String>()

        suspend fun tryCandidate(endpoint: String) {
            if (!tried.add(endpoint) || winner.isCompleted) return
            val ok = runCatching {
                val client = GatewayClient(
                    profile = profile.copy(endpoint = endpoint),
                    token = null,
                    tlsPinSha256 = pin,
                    connectTimeoutMs = 1_400L,
                    readTimeoutMs = 2_000L,
                )
                val info = client.discover()
                info.gatewayId.equals(profile.gatewayId, ignoreCase = true)
            }.getOrDefault(false)
            if (ok) {
                lastGoodLanByGateway[gatewayKey] = endpoint
                preferences.edit().putString(lastLanPrefKey(gatewayKey), endpoint).apply()
                winner.complete(endpoint)
            }
        }

        val found = withContext(Dispatchers.IO) {
            withTimeoutOrNull(probeTimeoutMs) {
                coroutineScope {
                    val jobs = mutableListOf<kotlinx.coroutines.Job>()

                    // 1. Fast path: previously verified LAN endpoint for this gateway
                    val cachedLan = lastGoodLanByGateway[gatewayKey]
                        ?: preferences.getString(lastLanPrefKey(gatewayKey), null)?.takeIf { it.startsWith("https://") }
                    cachedLan?.let { cached ->
                        jobs += launch { tryCandidate(cached) }
                    }

                    // 2. Native mDNS hostname lookup (Android 12+ resolves .local directly).
                    // Gateway LAN TLS listener binds IPv4 0.0.0.0:<port>, so prefer private IPv4.
                    val mdnsHost = profile.lanMdnsHost?.trim()?.takeIf { it.endsWith(".local", ignoreCase = true) }
                    if (mdnsHost != null) {
                        jobs += launch {
                            val addresses = runCatching { InetAddress.getAllByName(mdnsHost).toList() }
                                .getOrDefault(emptyList())
                                .filter { it is Inet4Address && PinnedTls.isPrivateInetAddress(it) }
                            for (addr in addresses) {
                                val host = formatHostForUrl(addr)
                                if (host.isNotEmpty()) launch { tryCandidate("https://$host:$lanPort") }
                            }
                        }
                    }

                    // 3. NsdManager _zedlink._tcp discovery (works on Wi-Fi, guest Wi-Fi, and Android hotspot)
                    jobs += launch {
                        discoverViaNsd(
                            expectedGatewayId = gatewayKey,
                            expectedPin = pin,
                            onCandidate = { endpoint ->
                                launch { tryCandidate(endpoint) }
                            },
                        )
                    }

                    val resolved = winner.await()
                    jobs.forEach { it.cancel() }
                    resolved
                }
            }
        }

        return if (found != null) {
            ResolvedRoute(endpoint = found, tlsPinSha256 = pin, isDirectLan = true)
        } else {
            ResolvedRoute(endpoint = profile.endpoint.trimEnd('/'), tlsPinSha256 = null, isDirectLan = false)
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun discoverViaNsd(
        expectedGatewayId: String,
        expectedPin: String,
        onCandidate: (String) -> Unit,
    ) {
        val nsd = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        var multicastLock: WifiManager.MulticastLock? = null

        val done = CompletableDeferred<Unit>()
        val foundChannel = Channel<NsdServiceInfo>(Channel.UNLIMITED)
        val callbacks34 = mutableListOf<NsdManager.ServiceInfoCallback>()
        var stopped = false
        val executor34 = if (Build.VERSION.SDK_INT >= 34) Dispatchers.IO.asExecutor() else null

        fun emitResolved(resolved: NsdServiceInfo) {
            val attrs = resolved.attributes
            val gw = attrs["gw"]?.toString(Charsets.UTF_8)?.lowercase()
            val fp = attrs["fp"]?.toString(Charsets.UTF_8)?.lowercase()
            if (gw != null && gw != expectedGatewayId) return
            if (fp != null && fp != expectedPin) return
            val port = resolved.port
            if (port !in 1..65535) return
            val hosts: List<InetAddress> = if (Build.VERSION.SDK_INT >= 34) {
                resolved.hostAddresses
            } else {
                listOfNotNull(resolved.host)
            }
            hosts.filter { it is Inet4Address && PinnedTls.isPrivateInetAddress(it) }
                .forEach { addr ->
                    val hostStr = formatHostForUrl(addr)
                    if (hostStr.isNotEmpty()) onCandidate("https://$hostStr:$port")
                }
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { done.complete(Unit) }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { done.complete(Unit) }
            override fun onDiscoveryStopped(serviceType: String) { done.complete(Unit) }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("_zedlink._tcp")) return
                if (Build.VERSION.SDK_INT >= 34 && executor34 != null) {
                    val cb = object : NsdManager.ServiceInfoCallback {
                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
                        override fun onServiceUpdated(info: NsdServiceInfo) { emitResolved(info) }
                        override fun onServiceLost() {}
                        override fun onServiceInfoCallbackUnregistered() {}
                    }
                    synchronized(callbacks34) {
                        if (stopped) return
                        callbacks34.add(cb)
                        runCatching { nsd.registerServiceInfoCallback(serviceInfo, executor34, cb) }
                            .onFailure { callbacks34.remove(cb) }
                    }
                } else {
                    foundChannel.trySend(serviceInfo)
                }
            }
        }

        try {
            multicastLock = runCatching {
                wifi?.createMulticastLock("zedlink-mdns")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.getOrNull()
            coroutineScope {
                if (Build.VERSION.SDK_INT < 34) {
                    // Serialize legacy resolveService calls to avoid FAILURE_ALREADY_ACTIVE races on API 26-33.
                    launch {
                        for (serviceInfo in foundChannel) {
                            val resolved = CompletableDeferred<NsdServiceInfo?>()
                            runCatching {
                                nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                                        resolved.complete(null)
                                    }
                                    override fun onServiceResolved(info: NsdServiceInfo) {
                                        resolved.complete(info)
                                    }
                                })
                            }.onFailure { resolved.complete(null) }
                            withTimeoutOrNull(1_000L) { resolved.await() }?.let(::emitResolved)
                        }
                    }
                }
                nsd.discoverServices("_zedlink._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
                done.await()
                foundChannel.close()
            }
        } catch (_: Throwable) {
            // Cancelled or unsupported on this network.
        } finally {
            foundChannel.close()
            runCatching { nsd.stopServiceDiscovery(listener) }
            if (Build.VERSION.SDK_INT >= 34) {
                synchronized(callbacks34) {
                    stopped = true
                    callbacks34.forEach { cb -> runCatching { nsd.unregisterServiceInfoCallback(cb) } }
                    callbacks34.clear()
                }
            }
            runCatching { if (multicastLock?.isHeld == true) multicastLock.release() }
        }
    }

    companion object {
        private val allowedLanPrefixes = listOf("wlan", "ap", "swlan", "softap", "eth", "usb", "rndis")
        private val blockedLanPrefixes = listOf("tun", "tap", "rmnet", "ccmni", "pdp", "wwan", "v4-", "dummy", "lo")

        internal fun lastLanPrefKey(gatewayId: String): String = "lan_last.${gatewayId.lowercase()}"

        internal fun isLanOrHotspotInterface(
            name: String,
            isUp: Boolean,
            isLoopback: Boolean,
            addresses: List<InetAddress>,
        ): Boolean {
            if (!isUp || isLoopback) return false
            val lower = name.trim().lowercase()
            if (lower.isEmpty()) return false
            if (blockedLanPrefixes.any { lower.startsWith(it) }) return false
            if (allowedLanPrefixes.none { lower.startsWith(it) }) return false
            return addresses.any { addr ->
                addr is Inet4Address && !addr.isLoopbackAddress && PinnedTls.isPrivateInetAddress(addr)
            }
        }

        fun isLocalNetworkAvailable(context: Context): Boolean {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                val hasWifiOrEth = runCatching {
                    @Suppress("DEPRECATION")
                    cm.allNetworks.any { network ->
                        val caps = cm.getNetworkCapabilities(network) ?: return@any false
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    }
                }.getOrDefault(false)
                if (hasWifiOrEth) return true
            }
            // Covers Android Wi-Fi Hotspot / USB tethering where ConnectivityManager reports cellular.
            return runCatching {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().any { iface ->
                    isLanOrHotspotInterface(
                        name = iface.name.orEmpty(),
                        isUp = iface.isUp,
                        isLoopback = iface.isLoopback,
                        addresses = iface.inetAddresses?.toList().orEmpty(),
                    )
                }
            }.getOrDefault(false)
        }

        internal fun formatHostForUrl(addr: InetAddress): String {
            val raw = addr.hostAddress?.substringBefore('%') ?: return ""
            return if (raw.contains(':')) "[$raw]" else raw
        }
    }
}
