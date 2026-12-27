package com.github.kr328.clash

import android.content.ClipData
import android.content.ClipboardManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.net.safeNetworkInterfaces
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.core.model.ConfigurationOverride
import com.github.kr328.clash.design.NetworkSettingsDesign
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.service.remote.IClashManager
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.sendOverrideChanged
import com.github.kr328.clash.util.LanPort
import com.github.kr328.clash.util.scheduleClashMutation
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.io.File

class NetworkSettingsActivity : BaseActivity<NetworkSettingsDesign>() {
    override suspend fun main() {
        val serviceStore = ServiceStore(this)
        val persistOverride = withClash { queryOverride(Clash.OverrideSlot.Persist) }
        val sessionOverride = withClash { queryOverride(Clash.OverrideSlot.Session) }
        val allowLanEffective = persistOverride.allowLan ?: false
        if (allowLanEffective && persistOverride.tun.strictRoute != false) {
            persistOverride.tun.strictRoute = false
            scheduleClashMutation("网络设置-严格路由与局域网互斥校正") {
                patchPersistField { latest ->
                    if (latest.allowLan == true && latest.tun.strictRoute != false) {
                        latest.tun.strictRoute = false
                        true
                    } else {
                        false
                    }
                }
            }
        }
        val strictRouteForUi =
            if (allowLanEffective) false else (persistOverride.tun.strictRoute ?: true)
        val lanAddresses = withContext(Dispatchers.IO) {
            resolveLanAddresses(serviceStore, sessionOverride, persistOverride)
        }
        val design = NetworkSettingsDesign(
            this,
            uiStore,
            serviceStore,
            clashRunning,
            allowLanEffective,
            strictRouteForUi,
            lanAddresses,
        )

        setContentDesign(design)

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ClashStart, Event.ClashStop, Event.ServiceRecreated ->
                            recreate()
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        NetworkSettingsDesign.Request.StartAccessControlList ->
                            startActivity(AccessControlActivity::class.intent)
                        NetworkSettingsDesign.Request.StartLanDevices ->
                            startActivity(
                                ConnectionsActivity::class.intent.putExtra(
                                    ConnectionsActivity.EXTRA_INITIAL_TAB,
                                    ConnectionsActivity.TAB_DEVICES,
                                )
                            )
                        is NetworkSettingsDesign.Request.UpdateAllowLan -> {
                            val enabled = it.enabled
                            val turningOff = persistOverride.allowLan == true && !enabled
                            applyAllowLanOverride(persistOverride, enabled)
                            if (turningOff) {
                                withClash { closeLanConnections() }
                            }
                            // 立即持久化，基于最新 Persist 槽位就地更新，避免覆盖其他页面的并发写入
                            scheduleClashMutation("网络设置-局域网") {
                                patchPersistField { latest ->
                                    applyAllowLanOverride(latest, enabled)
                                    true
                                }
                            }
                        }
                        is NetworkSettingsDesign.Request.UpdateStrictRoute -> {
                            val enabled = it.enabled
                            if (applyStrictRouteOverride(persistOverride, enabled)) {
                                // 立即持久化，基于最新 Persist 槽位就地更新，避免覆盖其他页面的并发写入
                                scheduleClashMutation("网络设置-严格路由") {
                                    patchPersistField { latest ->
                                        applyStrictRouteOverride(latest, enabled)
                                    }
                                }
                            }
                        }
                        is NetworkSettingsDesign.Request.CopyLanAddress ->
                            copyTextToClipboard(it.address)
                        NetworkSettingsDesign.Request.RefreshLanPort ->
                            refreshLanPort(design, persistOverride, sessionOverride, serviceStore)
                        is NetworkSettingsDesign.Request.UpdateTailscaleEnabled -> {
                            serviceStore.tailscaleCoexistEnabled = it.enabled
                            sendOverrideChanged()
                            if (clashRunning) {
                                design.showToast(R.string.tailscale_settings_applied, ToastDuration.Short)
                            }
                        }
                        is NetworkSettingsDesign.Request.UpdateTailscaleAuthKey -> {
                            serviceStore.tailscaleAuthKey = it.authKey
                            design.refreshTailscaleSummary(serviceStore)
                            sendOverrideChanged()
                            if (clashRunning) {
                                design.showToast(R.string.tailscale_settings_applied, ToastDuration.Short)
                            }
                        }
                        is NetworkSettingsDesign.Request.UpdateTailscaleHostname -> {
                            serviceStore.tailscaleHostname = it.hostname.trim().ifEmpty { "mihomo-client" }
                            design.refreshTailscaleSummary(serviceStore)
                            sendOverrideChanged()
                            if (clashRunning) {
                                design.showToast(R.string.tailscale_settings_applied, ToastDuration.Short)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun refreshLanPort(
        design: NetworkSettingsDesign,
        persistOverride: ConfigurationOverride,
        sessionOverride: ConfigurationOverride,
        serviceStore: ServiceStore,
    ) {
        val current = resolveLanPort(serviceStore, sessionOverride, persistOverride)
        val next = withContext(Dispatchers.IO) { LanPort.pickRandom(current) }
        if (next == null) {
            design.showToast(R.string.lan_port_refresh_failed, ToastDuration.Short)
            return
        }
        persistOverride.cfaLanPort = next
        design.replaceLanPort(next)
        scheduleClashMutation("网络设置-刷新局域网端口") {
            patchPersistField { latest ->
                latest.cfaLanPort = next
                true
            }
        }
        design.showToast(R.string.lan_port_refreshed, ToastDuration.Short)
    }

    private fun IClashManager.patchPersistField(
        mutate: (ConfigurationOverride) -> Boolean,
    ): Boolean = mutatePersistOverrideInPlace(
        query = { queryOverride(Clash.OverrideSlot.Persist) },
        patch = { patchOverride(Clash.OverrideSlot.Persist, it) },
        mutate = mutate,
    )

    private fun explicitLanPort(port: Int?): Int? = port?.takeIf { it in 1..65535 }

    private fun copyTextToClipboard(text: String) {
        getSystemService<ClipboardManager>()?.setPrimaryClip(
            ClipData.newPlainText("lan_address", text)
        )
    }

    private fun resolveLanAddresses(
        serviceStore: ServiceStore,
        sessionOverride: ConfigurationOverride,
        persistOverride: ConfigurationOverride,
    ): List<String> {
        val port = resolveLanPort(serviceStore, sessionOverride, persistOverride)
        val preferredIpv4 = resolvePreferredIpv4Address()
        val addresses = mutableListOf<String>()
        val networks = safeNetworkInterfaces()
        while (networks.hasMoreElements()) {
            val network = networks.nextElement()
            if (!network.isUp || network.isLoopback || network.isVirtual) continue

            val inetAddresses = network.inetAddresses
            while (inetAddresses.hasMoreElements()) {
                val address = inetAddresses.nextElement()
                if (address !is Inet4Address) continue
                if (address.isLoopbackAddress || address.isLinkLocalAddress) continue
                addresses.add("${address.hostAddress}:$port")
            }
        }

        // 优先展示系统当前活跃网络对应的 IPv4，降低多网卡/热点/VPN 场景下选错地址的概率。
        return addresses.distinct().sortedWith { a, b ->
            val pa = lanAddressSortKey(a, preferredIpv4)
            val pb = lanAddressSortKey(b, preferredIpv4)
            if (pa != pb) pa.compareTo(pb) else a.compareTo(b)
        }
    }

    private fun resolvePreferredIpv4Address(): String? {
        val connectivityManager = getSystemService<ConnectivityManager>() ?: return null
        val activeNetwork = connectivityManager.activeNetwork

        if (activeNetwork != null) {
            val activeCaps = connectivityManager.getNetworkCapabilities(activeNetwork)
            if (isWifiNetwork(activeCaps) && !isVpnNetwork(activeCaps)) {
                connectivityManager.getLinkProperties(activeNetwork)?.let { props ->
                    extractIpv4Address(props)?.let { return it }
                }
            }
        }

        for (network in connectivityManager.allNetworks) {
            val caps = connectivityManager.getNetworkCapabilities(network) ?: continue
            if (!isWifiNetwork(caps) || isVpnNetwork(caps)) continue

            connectivityManager.getLinkProperties(network)?.let { props ->
                extractIpv4Address(props)?.let { return it }
            }
        }

        for (network in connectivityManager.allNetworks) {
            val caps = connectivityManager.getNetworkCapabilities(network) ?: continue
            if (isVpnNetwork(caps)) continue
            connectivityManager.getLinkProperties(network)?.let { props ->
                extractIpv4Address(props)?.let { return it }
            }
        }

        if (activeNetwork != null) {
            val activeCaps = connectivityManager.getNetworkCapabilities(activeNetwork)
            if (activeCaps != null && !isVpnNetwork(activeCaps)) {
                connectivityManager.getLinkProperties(activeNetwork)?.let { props ->
                    extractIpv4Address(props)?.let { return it }
                }
            }
        }

        return null
    }

    private fun isWifiNetwork(caps: NetworkCapabilities?): Boolean {
        return caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    private fun isVpnNetwork(caps: NetworkCapabilities?): Boolean {
        return caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }

    private fun extractIpv4Address(linkProperties: LinkProperties): String? {
        return linkProperties.linkAddresses
            .asSequence()
            .mapNotNull { it.address as? Inet4Address }
            .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?.hostAddress
    }

    /** 优先活跃网络地址，其次按常见私网网段排序。 */
    private fun lanAddressSortKey(addressWithPort: String, preferredIpv4: String?): Int {
        val ip = addressWithPort.substringBefore(':')
        if (!preferredIpv4.isNullOrBlank() && ip == preferredIpv4) return -1

        return when {
            ip.startsWith("192.168.") -> 0
            ip.startsWith("10.") -> 1
            ip.startsWith("172.") -> 2
            else -> 3
        }
    }

    private fun resolveLanPort(
        serviceStore: ServiceStore,
        sessionOverride: ConfigurationOverride,
        persistOverride: ConfigurationOverride,
    ): Int {
        val profileMixedPort = resolveProfileMixedPort(serviceStore)
        return explicitLanPort(sessionOverride.cfaLanPort)
            ?: explicitLanPort(persistOverride.cfaLanPort)
            ?: sessionOverride.mixedPort
            ?: persistOverride.mixedPort
            ?: sessionOverride.httpPort
            ?: persistOverride.httpPort
            ?: sessionOverride.socksPort
            ?: persistOverride.socksPort
            ?: profileMixedPort
            ?: 10801
    }

    private fun resolveProfileMixedPort(serviceStore: ServiceStore): Int? {
        val activeProfile = serviceStore.activeProfile ?: return null
        val config = File(filesDir, "imported/$activeProfile/config.yaml")
        if (!config.exists()) return null

        val mixedPortRegex = Regex("""^\s*mixed-port\s*:\s*(\d+)\s*(?:#.*)?$""")
        return config.useLines { lines ->
            lines.firstNotNullOfOrNull { line ->
                mixedPortRegex.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
            }
        }
    }
}

internal fun applyAllowLanOverride(persistOverride: ConfigurationOverride, enabled: Boolean) {
    persistOverride.allowLan = enabled
    persistOverride.tun.strictRoute = !enabled
    // 始终绑定 "*"，避免覆盖 127.0.0.1 本机监听、换网后绑定失效或关闭开关后滞留旧网卡 IP。
    persistOverride.bindAddress = "*"
}

internal fun applyStrictRouteOverride(
    persistOverride: ConfigurationOverride,
    enabled: Boolean,
): Boolean {
    if (persistOverride.allowLan == true && enabled) {
        return false
    }
    persistOverride.tun.strictRoute = enabled
    return true
}

internal fun mutatePersistOverrideInPlace(
    query: () -> ConfigurationOverride,
    patch: (ConfigurationOverride) -> Unit,
    mutate: (ConfigurationOverride) -> Boolean,
): Boolean {
    val latest = query()
    if (!mutate(latest)) return false
    patch(latest)
    return true
}
