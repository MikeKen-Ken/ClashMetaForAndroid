package com.github.kr328.clash.service

import android.content.Context
import android.os.ParcelFileDescriptor
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.*
import com.github.kr328.clash.service.data.Selection
import com.github.kr328.clash.service.data.SelectionDao
import com.github.kr328.clash.service.remote.IClashManager
import com.github.kr328.clash.service.remote.ILogObserver
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.config.ConfigurationOverrideClassifier
import com.github.kr328.clash.service.config.OverrideReloadDecision
import com.github.kr328.clash.service.config.OverrideRuntimeApplier
import com.github.kr328.clash.service.util.persistSummaryForDebug
import com.github.kr328.clash.service.util.importedDir
import com.github.kr328.clash.service.connectivitysync.ConnectivityStatsSync
import com.github.kr328.clash.service.connectivitysync.ConnectivitySyncResult
import com.github.kr328.clash.service.connectivitysync.ConnectivitySyncSettings
import com.github.kr328.clash.service.connectivitysync.ConnectivitySyncStatus
import com.github.kr328.clash.service.util.sendDebugUiLog
import com.github.kr328.clash.service.util.sendOverrideChanged
import com.github.kr328.clash.service.util.sendRuntimeConfigUpdated
import kotlinx.serialization.json.Json
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ReceiveChannel
import java.io.File

private const val DBG_TAG_OVERRIDE = "覆写Persist"

private const val LOG_FLUSH_FAKE_IP = "FakeIpFlush"

class ClashManager(private val context: Context) : IClashManager,
    CoroutineScope by CoroutineScope(Dispatchers.IO) {
    private val store = ServiceStore(context)
    private val sessionOverrideLock = Any()
    private var logReceiver: ReceiveChannel<LogMessage>? = null

    override fun queryTunnelState(): TunnelState {
        return Clash.queryTunnelState()
    }

    override fun queryTrafficTotal(): Long {
        return Clash.queryTrafficTotal()
    }

    override fun queryProxyGroupNames(excludeNotSelectable: Boolean): List<String> {
        return Clash.queryGroupNames(excludeNotSelectable)
    }

    override fun queryProxyGroup(name: String, proxySort: ProxySort): ProxyGroup {
        return Clash.queryGroup(name, proxySort)
    }

    override fun queryConfiguration(): UiConfiguration {
        return Clash.queryConfiguration()
    }

    override fun queryProviders(): ProviderList {
        return ProviderList(Clash.queryProviders())
    }

    override fun queryRuntimeYamlByProfile(profilePath: String): String {
        return Clash.queryRuntimeYamlByProfile(File(profilePath))
    }

    override fun writeRuntimeYamlByProfile(profilePath: String, outputPath: String): Boolean {
        val yaml = Clash.queryRuntimeYamlByProfile(File(profilePath))
        if (yaml.isBlank()) {
            return false
        }
        val outFile = File(outputPath)
        outFile.parentFile?.mkdirs()
        outFile.writeText(yaml, Charsets.UTF_8)
        return true
    }

    override fun queryOverride(slot: Clash.OverrideSlot): ConfigurationOverride {
        return Clash.queryOverride(slot)
    }

    // A saved pin is written when the user picks a node and removed only by
    // clearManualSelectionForGroup (the user's explicit unpin). A failed patch
    // never deletes an existing pin.
    override fun patchSelector(group: String, name: String): Boolean {
        return Clash.patchSelector(group, name).also {
            if (!it) return@also
            val current = store.activeProfile ?: return@also
            SelectionDao().setSelected(Selection(current, group, name))
        }
    }

    override fun clearManualSelectionForGroup(group: String): Boolean {
        return Clash.clearManualSelectionForGroup(group).also {
            if (!it) return@also
            val current = store.activeProfile ?: return@also
            SelectionDao().removeSelected(current, group)
        }
    }

    override fun setHealthCheckWorkerLimit(limit: Int) {
        Clash.setHealthCheckWorkerLimit(limit)
    }

    override fun patchOverride(slot: Clash.OverrideSlot, configuration: ConfigurationOverride) {
        if (slot == Clash.OverrideSlot.Persist) {
            val (previous, decision) = Clash.withPersistOverrideSync {
                val prev = Clash.queryOverride(Clash.OverrideSlot.Persist)
                val dec = ConfigurationOverrideClassifier.classify(slot, prev, configuration)
                Clash.patchOverride(Clash.OverrideSlot.Persist, configuration)
                prev to dec
            }
            // 与 ConfigurationModule 一致：运行配置/导出 YAML 合并时 Session 会参与；
            // 仅写 Persist 不同步 Session 会导致 Persist 已更新但运行配置仍显示旧值，直到下次整包 load。
            // Must sync Session before firing override/runtime notifications.
            syncPersistMirroredFieldsToSession(configuration)
            runCatching {
                context.sendDebugUiLog(
                    DBG_TAG_OVERRIDE,
                    "Binder patchPersist decision=$decision 旧=${previous.persistSummaryForDebug()} 新=${configuration.persistSummaryForDebug()}",
                )
            }
            notifyOverrideDecision(decision, previous, configuration)
            return
        }

        val (previous, decision) = if (slot == Clash.OverrideSlot.Session) {
            synchronized(sessionOverrideLock) {
                val prev = queryOverride(slot)
                val dec = ConfigurationOverrideClassifier.classify(slot, prev, configuration)
                Clash.patchOverride(slot, configuration)
                prev to dec
            }
        } else {
            val prev = queryOverride(slot)
            val dec = ConfigurationOverrideClassifier.classify(slot, prev, configuration)
            Clash.patchOverride(slot, configuration)
            prev to dec
        }

        if (slot == Clash.OverrideSlot.Session) {
            configuration.mode?.let { store.persistedProxyUiMode = it.name }
            configuration.proxyDelayTestTimeoutMs?.takeIf { it > 0 }?.let {
                store.persistedProxyDelayTestTimeoutMs = it
            }
            configuration.proxyDelayTestConcurrency?.takeIf { it > 0 }?.let {
                store.persistedProxyDelayTestConcurrency = it
            }
            configuration.autoDelayDetection?.let {
                store.persistedAutoDelayDetection = it
                store.persistedAutoDelayDetectionSet = true
            }
            configuration.autoDelayDetectionIntervalMinutes?.takeIf { it > 0 }?.let {
                store.persistedAutoDelayDetectionIntervalMinutes = it
            }
        }

        notifyOverrideDecision(decision, previous, configuration)
    }

    private fun notifyOverrideDecision(
        decision: OverrideReloadDecision,
        previous: ConfigurationOverride,
        configuration: ConfigurationOverride,
    ) {
        when (decision) {
            OverrideReloadDecision.FullConfigurationReload -> context.sendOverrideChanged()
            OverrideReloadDecision.RuntimeLightOnly -> {
                if (OverrideRuntimeApplier.apply(previous, configuration)) {
                    context.sendRuntimeConfigUpdated()
                }
            }
        }
    }

    /**
     * 将 Persist 中在 [ConfigurationModule] load 前会写入 Session 的字段做镜像，
     * 避免仅 Binder 更新 Persist 时 Session 残留旧值（运行配置 YAML 与真实合并态不一致）。
     */
    private fun syncPersistMirroredFieldsToSession(persist: ConfigurationOverride) {
        synchronized(sessionOverrideLock) {
            val prevSession = Clash.queryOverride(Clash.OverrideSlot.Session)
            var nextSession = prevSession
            var dirty = false
            if (nextSession.logLevel != persist.logLevel) {
                nextSession = nextSession.copy(logLevel = persist.logLevel)
                dirty = true
            }
            if (nextSession.allowLan != persist.allowLan) {
                nextSession = nextSession.copy(allowLan = persist.allowLan)
                dirty = true
            }
            val normalizedBind = persist.bindAddress?.trim()?.takeIf { it.isNotEmpty() }
            if (nextSession.bindAddress?.trim()?.takeIf { it.isNotEmpty() } != normalizedBind) {
                nextSession = nextSession.copy(bindAddress = normalizedBind)
                dirty = true
            }
            if (nextSession.tun.strictRoute != persist.tun.strictRoute) {
                nextSession = nextSession.copy(tun = nextSession.tun.copy(strictRoute = persist.tun.strictRoute))
                dirty = true
            }
            if (nextSession.proxyAdsBlock != persist.proxyAdsBlock) {
                nextSession = nextSession.copy(proxyAdsBlock = persist.proxyAdsBlock)
                dirty = true
            }
            if (nextSession.findProcessMode != persist.findProcessMode) {
                nextSession = nextSession.copy(findProcessMode = persist.findProcessMode)
                dirty = true
            }
            if (!dirty) return
            Clash.patchOverride(Clash.OverrideSlot.Session, nextSession)
        }
    }

    override fun clearOverride(slot: Clash.OverrideSlot) {
        if (slot == Clash.OverrideSlot.Session) {
            synchronized(sessionOverrideLock) {
                Clash.clearOverride(slot)
            }
        } else {
            Clash.clearOverride(slot)
            if (slot == Clash.OverrideSlot.Persist) {
                syncPersistMirroredFieldsToSession(ConfigurationOverride())
            }
        }
        context.sendOverrideChanged()
    }

    override fun addTemporaryRule(rule: TemporaryRule) {
        if (!TemporaryRule.isSafeToApply(rule)) {
            Log.w("Rejected invalid temporary rule type=${rule.ruleType} payload=${rule.payload}")
            return
        }
        updateTemporaryRules { rules ->
            listOf(rule) + rules.filterNot {
                it.ruleType == rule.ruleType && it.payload == rule.payload && it.target == rule.target
            }
        }
    }

    override fun removeTemporaryRule(id: String): Boolean {
        var removed = false
        updateTemporaryRules { rules ->
            val next = rules.filterNot { it.id == id }
            removed = next.size != rules.size
            next
        }
        return removed
    }

    override fun clearTemporaryRules() {
        updateTemporaryRules { emptyList() }
    }

    private fun updateTemporaryRules(transform: (List<TemporaryRule>) -> List<TemporaryRule>) {
        Clash.withPersistOverrideSync {
            val persist = Clash.queryOverride(Clash.OverrideSlot.Persist)
            persist.app.temporaryRules = transform(persist.app.temporaryRules.orEmpty())
            Clash.patchOverride(Clash.OverrideSlot.Persist, persist)
        }
        context.sendOverrideChanged()
    }

    override fun queryActiveConnectionCount(): Int {
        return Clash.queryActiveConnectionCount()
    }

    override fun queryConnections(): ConnectionsSnapshot {
        return queryConnectionsSince(0L, true)
    }

    override fun queryConnectionsSince(sinceRecentSeq: Long, includeActive: Boolean): ConnectionsSnapshot {
        return Clash.queryConnectionsSince(sinceRecentSeq, includeActive)
    }

    override fun queryConnectionsJsonFd(sinceRecentSeq: Long, includeActive: Boolean): ParcelFileDescriptor? {
        val rawJson = Clash.queryConnectionsSinceRawJson(sinceRecentSeq, includeActive)
        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrElse { err ->
            Log.w("Failed to create connections pipe: ${err.message}", err)
            return null
        }
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        launch(Dispatchers.IO) {
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { out ->
                    out.write(rawJson.toByteArray(Charsets.UTF_8))
                }
            }.onFailure { err ->
                Log.w("Failed to stream connections JSON over pipe: ${err.message}", err)
                runCatching { writeEnd.close() }
            }
        }
        return readEnd
    }

    override fun closeConnection(id: String): Boolean {
        return Clash.closeConnection(id)
    }

    override fun closeAllConnections() {
        Clash.closeAllConnections()
    }

    override fun closeConnectionsExcludingDirect() {
        Clash.closeConnectionsExcludingDirect()
    }

    override fun closeConnectionsUsingProxyGroup(group: String) {
        Clash.closeConnectionsUsingProxyGroup(group)
    }

    override fun closeLanConnections() {
        Clash.closeLanConnections()
    }

    override fun flushFakeIpCache() {
        try {
            Clash.flushFakeIpCache()
            Log.i("[$LOG_FLUSH_FAKE_IP] :background cleared Fake-IP cache successfully")
        } catch (e: Exception) {
            Log.i(
                "[$LOG_FLUSH_FAKE_IP] :background failed to clear Fake-IP cache: ${e.message ?: e.javaClass.simpleName}",
                e,
            )
            throw e
        }
    }

    override fun clearProxyConnectivityStats(resetWatermarks: String): Boolean =
        Clash.clearProxyConnectivityStats(resetWatermarks)

    override fun clearProxyConnectivityStatsFor(name: String, resetWatermarks: String): Boolean =
        Clash.clearProxyConnectivityStatsFor(name, resetWatermarks)

    override fun queryProxyConnectivityStats(): String {
        return Clash.queryProxyConnectivityStats()
    }

    override fun exportProxyConnectivityStats(): String {
        return Clash.exportProxyConnectivityStats()
    }

    override fun replaceProxyConnectivityStats(raw: String): Boolean {
        return Clash.replaceProxyConnectivityStats(raw)
    }

    override fun mergeProxyConnectivityStats(
        previousOthers: String,
        remoteOthers: String,
        resetWatermarks: String,
    ): String {
        return Clash.mergeProxyConnectivityStats(previousOthers, remoteOthers, resetWatermarks)
    }

    override fun queryConnectivityMergeStatus(): String =
        ConnectivitySyncStatus.currentJson(context)

    override suspend fun syncConnectivityStatistics(): String {
        val result = ConnectivityStatsSync.merge(context, ConnectivitySyncSettings.from(store))
        return Json.encodeToString(ConnectivitySyncResult.serializer(), result)
    }

    override suspend fun resetConnectivityStatistics(name: String) {
        ConnectivityStatsSync.reset(context, listOf(name))
    }

    override suspend fun clearAllConnectivityStatistics() {
        ConnectivityStatsSync.clearAll(context)
    }

    override fun queryNetworkDiagnostics(): String =
        com.github.kr328.clash.core.bridge.Bridge.nativeQueryNetworkDiagnostics()

    override suspend fun healthCheck(group: String) {
        Clash.healthCheck(group).await()
    }

    override suspend fun healthCheckWithTimeout(group: String, timeoutMs: Int, concurrency: Int): DelayTestResult {
        // A delay test never touches the saved pin.
        return Clash.healthCheckWithTimeout(group, timeoutMs, concurrency)
    }

    override suspend fun healthCheckProxy(group: String, proxy: String, timeoutMs: Int): DelayTestResult {
        return Clash.healthCheckProxy(group, proxy, timeoutMs)
    }

    override suspend fun applyManualConnectivityOrder() {
        val profile = store.activeProfile ?: return
        val selections = SelectionDao().querySelections(profile)
        Clash.mutatePersistOverride { config ->
            config.proxySelections = selections.associate { it.proxy to it.selected }
        }
        // 不在测速后 Load/ApplyConfig。整包重载会挂起隧道、丢掉刚测到的延迟，
        // 并在 VPN 仍运行时重置 DNS/Fake-IP，表现为所有节点报错直到重启应用。
    }

    override suspend fun updateProvider(type: Provider.Type, name: String) {
        return Clash.updateProvider(type, name).await()
    }

    override fun setLogObserver(observer: ILogObserver?) {
        synchronized(this) {
            logReceiver?.apply {
                cancel()
            }
            logReceiver = null

            if (observer != null) {
                logReceiver = Clash.subscribeLogcat().also { c ->
                    launch {
                        try {
                            while (isActive) {
                                observer.newItem(c.receive())
                            }
                        } catch (e: CancellationException) {
                            // intended behavior
                            // ignore
                        } catch (e: Exception) {
                            Log.w("UI crashed", e)
                        } finally {
                            withContext(NonCancellable) {
                                c.cancel()
                            }
                        }
                    }
                }
            }
        }
    }
}
