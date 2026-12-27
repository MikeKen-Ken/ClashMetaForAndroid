package com.github.kr328.clash.service.remote

import android.os.ParcelFileDescriptor
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.*
import com.github.kr328.kaidl.BinderInterface

@BinderInterface
interface IClashManager {
    fun queryTunnelState(): TunnelState
    fun queryNetworkDiagnostics(): String
    fun queryTrafficTotal(): Long
    fun queryProxyGroupNames(excludeNotSelectable: Boolean): List<String>
    fun queryProxyGroup(name: String, proxySort: ProxySort): ProxyGroup
    fun queryConfiguration(): UiConfiguration
    fun queryProviders(): ProviderList
    fun queryRuntimeYamlByProfile(profilePath: String): String
    fun writeRuntimeYamlByProfile(profilePath: String, outputPath: String): Boolean

    fun patchSelector(group: String, name: String): Boolean
    fun clearManualSelectionForGroup(group: String): Boolean

    fun setHealthCheckWorkerLimit(limit: Int)

    suspend fun healthCheck(group: String)
    suspend fun healthCheckWithTimeout(group: String, timeoutMs: Int, concurrency: Int): DelayTestResult
    suspend fun healthCheckProxy(group: String, proxy: String, timeoutMs: Int): DelayTestResult
    suspend fun applyManualConnectivityOrder()
    suspend fun updateProvider(type: Provider.Type, name: String)

    fun queryOverride(slot: Clash.OverrideSlot): ConfigurationOverride
    fun patchOverride(slot: Clash.OverrideSlot, configuration: ConfigurationOverride)

    fun clearOverride(slot: Clash.OverrideSlot)

    fun addTemporaryRule(rule: TemporaryRule)
    fun removeTemporaryRule(id: String): Boolean
    fun clearTemporaryRules()

    fun queryActiveConnectionCount(): Int
    fun queryConnections(): ConnectionsSnapshot
    fun queryConnectionsSince(sinceRecentSeq: Long, includeActive: Boolean): ConnectionsSnapshot
    fun queryConnectionsJsonFd(sinceRecentSeq: Long, includeActive: Boolean): ParcelFileDescriptor?
    fun closeConnection(id: String): Boolean
    fun closeAllConnections()
    fun closeConnectionsExcludingDirect()
    fun closeConnectionsUsingProxyGroup(group: String)
    fun closeLanConnections()

    fun flushFakeIpCache()

    fun clearProxyConnectivityStats(resetWatermarks: String): Boolean
    fun clearProxyConnectivityStatsFor(name: String, resetWatermarks: String): Boolean
    fun queryProxyConnectivityStats(): String
    fun exportProxyConnectivityStats(): String
    fun replaceProxyConnectivityStats(raw: String): Boolean
    fun mergeProxyConnectivityStats(
        previousOthers: String,
        remoteOthers: String,
        resetWatermarks: String,
    ): String

    fun queryConnectivityMergeStatus(): String
    suspend fun syncConnectivityStatistics(): String
    suspend fun resetConnectivityStatistics(name: String)
    suspend fun clearAllConnectivityStatistics()

    fun setLogObserver(observer: ILogObserver?)
}
