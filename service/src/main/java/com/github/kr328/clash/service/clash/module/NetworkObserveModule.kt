package com.github.kr328.clash.service.clash.module

import android.app.Service
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.service.util.asSocketAddressText
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class NetworkSnapshot(
    val network: Network?,
    val dnsList: List<String>,
    val change: NetworkChange,
)

enum class NetworkChange {
    Initial,
    Route,
    Dns,
}

fun NetworkSnapshot.notifyCore() {
    if (change == NetworkChange.Route) {
        Clash.notifyNetworkChanged(dnsList)
    } else {
        Clash.notifyDnsChanged(dnsList)
    }
}

private data class ObservedNetworkState(
    val network: Network?,
    val dnsList: List<String>,
    val route: NetworkRouteFingerprint?,
) {
    fun publicSnapshot(change: NetworkChange) = NetworkSnapshot(network, dnsList, change)
}

class NetworkObserveModule(service: Service) : Module<NetworkSnapshot>(service) {
    private val connectivity = service.getSystemService<ConnectivityManager>()!!
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val request = NetworkRequest.Builder().apply {
        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
    }.build()

    private data class NetworkInfo(
        @Volatile var losingMs: Long = 0,
        @Volatile var dnsList: List<InetAddress> = emptyList(),
        @Volatile var route: NetworkRouteFingerprint? = null,
        @Volatile var capabilities: NetworkCapabilities? = null,
        val capabilitiesKey: AtomicInteger = AtomicInteger(CAPABILITIES_UNSET),
        @Volatile var blocked: Boolean = false,
    ) {
        fun isAvailable(): Boolean = losingMs < System.currentTimeMillis() && !blocked
    }

    private fun capabilitiesRelevanceKey(capabilities: NetworkCapabilities): Int {
        var mask = 0
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        ) {
            mask = mask or (1 shl 0)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P ||
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
        ) {
            mask = mask or (1 shl 1)
        }
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) mask = mask or (1 shl 2)
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) mask = mask or (1 shl 3)
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) mask = mask or (1 shl 4)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_USB)
        ) {
            mask = mask or (1 shl 5)
        }
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) mask = mask or (1 shl 6)
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) mask = mask or (1 shl 7)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_SATELLITE)
        ) {
            mask = mask or (1 shl 8)
        }
        return mask
    }

    private val networkInfos = ConcurrentHashMap<Network, NetworkInfo>()

    private fun infoFor(network: Network): NetworkInfo =
        networkInfos[network] ?: NetworkInfo().also { newInfo ->
            networkInfos.putIfAbsent(network, newInfo)
        }.let { networkInfos[network] ?: it }

    private fun signalChange() {
        changes.trySend(Unit)
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            Log.i("NetworkObserve onAvailable network=$network")
            infoFor(network).losingMs = 0
            signalChange()
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val info = infoFor(network)
            info.capabilities = capabilities
            val nextKey = capabilitiesRelevanceKey(capabilities)
            if (info.capabilitiesKey.getAndSet(nextKey) != nextKey) {
                signalChange()
            }
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            Log.i("NetworkObserve onBlockedStatusChanged network=$network blocked=$blocked")
            infoFor(network).blocked = blocked
            signalChange()
        }

        override fun onLosing(network: Network, maxMsToLive: Int) {
            Log.i("NetworkObserve onLosing network=$network")
            infoFor(network).losingMs = System.currentTimeMillis() + maxMsToLive
            signalChange()
        }

        override fun onLost(network: Network) {
            Log.i("NetworkObserve onLost network=$network")
            networkInfos.remove(network)
            signalChange()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            Log.i("NetworkObserve onLinkPropertiesChanged network=$network $linkProperties")
            infoFor(network).apply {
                dnsList = linkProperties.dnsServers
                route = linkProperties.routeSnapshot()
            }
            signalChange()
        }

        override fun onUnavailable() {
            Log.i("NetworkObserve onUnavailable")
            signalChange()
        }
    }

    private fun register() {
        Log.i("NetworkObserve start register")
        try {
            connectivity.registerNetworkCallback(request, callback)
        } catch (e: Exception) {
            Log.w("NetworkObserve register failed", e)
        }
    }

    private fun unregister() {
        Log.i("NetworkObserve start unregister")
        try {
            connectivity.unregisterNetworkCallback(callback)
        } catch (e: Exception) {
            Log.w("NetworkObserve unregister failed", e)
        }
    }

    private fun networkPriority(entry: Map.Entry<Network, NetworkInfo>): Int {
        val capabilities = entry.value.capabilities
        if (capabilities == null) return PRIORITY_UNKNOWN

        val readinessPenalty = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED) -> PRIORITY_SUSPENDED_PENALTY
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> PRIORITY_UNVALIDATED_PENALTY
            else -> 0
        }
        val transportPriority = when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> 90
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_USB) -> 2
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> 3
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 4
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_SATELLITE) -> 5
            else -> 20
        }
        return readinessPenalty + transportPriority
    }

    private fun currentSnapshot(preferred: Network?): ObservedNetworkState {
        val selected = networkInfos.entries.asSequence()
            .filter { it.value.isAvailable() }
            .minWithOrNull(compareBy<Map.Entry<Network, NetworkInfo>>(::networkPriority)
                .thenBy { if (it.key == preferred) 0 else 1 })
        return snapshotFor(selected?.key)
    }

    private fun snapshotFor(network: Network?): ObservedNetworkState {
        val info = networkInfos[network ?: return ObservedNetworkState(null, emptyList(), null)]
        val dnsList = info?.dnsList.orEmpty()
            .map { it.asSocketAddressText(53) }
        return ObservedNetworkState(network, dnsList, info?.route)
    }

    private fun isUsable(network: Network?): Boolean {
        val info = network?.let(networkInfos::get) ?: return false
        val caps = info.capabilities ?: return false
        return info.isAvailable() &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED))
    }

    override suspend fun run() {
        register()

        var previous: ObservedNetworkState? = null
        val handover = NetworkHandoverGate<Network>()
        signalChange()
        try {
            while (true) {
                val remaining = handover.remaining(SystemClock.elapsedRealtime())
                if (remaining == null) changes.receive()
                else withTimeoutOrNull(remaining) { changes.receive() }
                delay(NETWORK_CHANGE_DEBOUNCE_MS)
                while (changes.tryReceive().isSuccess) {
                    // Coalesce callback bursts into one complete snapshot.
                }

                val candidate = currentSnapshot(previous?.network)
                val chosen = handover.choose(previous?.network, candidate.network,
                    isUsable(previous?.network), SystemClock.elapsedRealtime())
                val snapshot = if (chosen == candidate.network) candidate else snapshotFor(chosen)
                if (snapshot == previous) continue

                val previousState = previous
                val change = classifyNetworkTransition(
                    networkChanged = previousState?.network != snapshot.network,
                    isInitial = previousState == null,
                    previousRoute = previousState?.route,
                    currentRoute = snapshot.route,
                    previousDns = previousState?.dnsList,
                    currentDns = snapshot.dnsList,
                )
                Log.diag(
                    "Network",
                    "transition ${previous?.network} -> ${snapshot.network}, " +
                        "change=$change, dns=${snapshot.dnsList}",
                )
                previous = snapshot
                if (change != null) {
                    enqueueEvent(snapshot.publicSnapshot(change))
                }
            }
        } finally {
            unregister()
        }
    }

    companion object {
        private const val CAPABILITIES_UNSET = -1
        private const val NETWORK_CHANGE_DEBOUNCE_MS = 250L
        private const val PRIORITY_UNVALIDATED_PENALTY = 1_000
        private const val PRIORITY_SUSPENDED_PENALTY = 2_000
        private const val PRIORITY_UNKNOWN = 10_000
    }
}

private fun LinkProperties.routeSnapshot() = NetworkRouteFingerprint(
    interfaceName = interfaceName,
    linkAddresses = linkAddresses.mapTo(mutableSetOf()) { it.toString() },
    routes = routes.filter { it.isDefaultRoute }.mapTo(mutableSetOf()) { it.toString() },
    mtu = mtu,
    nat64Prefix = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        nat64Prefix?.toString()
    } else {
        null
    },
)
