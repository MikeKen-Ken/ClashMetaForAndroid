package com.github.kr328.clash

import android.os.ParcelFileDescriptor
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.model.ConnectionsSnapshot
import com.github.kr328.clash.design.ConnectionsDesign
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.store.ClosedConnectionsStorage
import com.github.kr328.clash.design.store.LastConnectionsSnapshotStorage
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.util.scheduleClashMutation
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.concurrent.TimeUnit

class ConnectionsActivity : BaseActivity<ConnectionsDesign>() {
    private val blockedIps = linkedSetOf<String>()
    private val pendingCloseAfterRule = linkedSetOf<String>()
    private var lastRecentClosedSeq: Long = 0L

    companion object {
        const val EXTRA_INITIAL_TAB = "extra_initial_tab"
        const val TAB_DEVICES = "devices"
        private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val connectionsJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }
    }

    private var lastErrorToastAtMs: Long = 0L

    override fun onStop() {
        (design as? ConnectionsDesign)?.capturePersistSnapshot()?.let { snap ->
            if (snap.saveLastSnapshot || snap.saveClosedEntries) {
                persistScope.launch {
                    if (snap.saveLastSnapshot) {
                        snap.lastSnapshot?.let {
                            LastConnectionsSnapshotStorage.save(snap.appContext, it)
                        }
                    }
                    if (snap.saveClosedEntries) {
                        ClosedConnectionsStorage.save(snap.appContext, snap.closedEntries, snap.closedLimit)
                    }
                }
            }
        }
        super.onStop()
    }

    override suspend fun main() {
        val design = ConnectionsDesign(this, uiStore)
        setContentDesign(design)
        if (intent?.getStringExtra(EXTRA_INITIAL_TAB) == TAB_DEVICES) {
            design.onTabDeviceClick()
        }
        design.loadPersistedClosedEntries()
        design.setTemporaryRuleTargets(
            withClash { queryProxyGroupNames(excludeNotSelectable = false) }
        )
        val initialFindProcessMode = withClash {
            queryOverride(com.github.kr328.clash.core.Clash.OverrideSlot.Session).findProcessMode
                ?: queryOverride(com.github.kr328.clash.core.Clash.OverrideSlot.Persist).findProcessMode
        }
        design.processLookupEnabled =
            initialFindProcessMode != com.github.kr328.clash.core.model.ConfigurationOverride.FindProcessMode.Off

        blockedIps.clear()
        blockedIps.addAll(
            withClash {
                queryOverride(com.github.kr328.clash.core.Clash.OverrideSlot.Persist)
                    .app
                    .lanBlockedDevices
                    .orEmpty()
            }
        )
        uiStore.lanBlockedSourceIps = blockedIps.toSet()

        var refreshJob: Job? = null
        var refreshPending = false
        fun requestRefresh() {
            if (!activityStarted) return
            if (refreshJob?.isActive == true) {
                refreshPending = true
                return
            }
            refreshJob = launch {
                do {
                    refreshPending = false
                    refreshConnections(design)
                } while (refreshPending && isActive && activityStarted)
            }
        }

        var pollingJob: Job? = null
        fun startPolling() {
            if (pollingJob?.isActive == true) return
            requestRefresh()
            pollingJob = launch {
                while (isActive && activityStarted) {
                    delay(TimeUnit.SECONDS.toMillis(1))
                    requestRefresh()
                }
            }
        }
        if (activityStarted) startPolling()

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart -> startPolling()
                        Event.ActivityStop -> {
                            pollingJob?.cancel()
                            pollingJob = null
                            refreshPending = false
                            refreshJob?.cancel()
                        }
                        Event.ClashStop, Event.ServiceRecreated -> {
                            lastRecentClosedSeq = 0L
                        }
                        Event.ProfileLoaded -> {
                            val ids = pendingCloseAfterRule.toList()
                            pendingCloseAfterRule.clear()
                            if (ids.isNotEmpty()) {
                                withClash {
                                    ids.forEach { id -> closeConnection(id) }
                                }
                            }
                            requestRefresh()
                        }
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        is ConnectionsDesign.Request.CloseConnection -> {
                            withClash { closeConnection(it.connection.id) }
                            requestRefresh()
                        }
                        is ConnectionsDesign.Request.DisconnectDevice -> {
                            withClash {
                                queryConnections().connections
                                    .filter { conn -> conn.metadata?.sourceIP == it.sourceIp }
                                    .forEach { conn -> closeConnection(conn.id) }
                            }
                            requestRefresh()
                        }
                        is ConnectionsDesign.Request.DisableDevice -> {
                            blockedIps.add(it.sourceIp)
                            uiStore.lanBlockedSourceIps = blockedIps.toSet()
                            scheduleClashMutation("连接管理") {
                                val persist = queryOverride(com.github.kr328.clash.core.Clash.OverrideSlot.Persist)
                                persist.app.lanBlockedDevices = blockedIps.toList()
                                patchOverride(com.github.kr328.clash.core.Clash.OverrideSlot.Persist, persist)
                            }
                            requestRefresh()
                        }
                        is ConnectionsDesign.Request.EnableDevice -> {
                            blockedIps.remove(it.sourceIp)
                            uiStore.lanBlockedSourceIps = blockedIps.toSet()
                            scheduleClashMutation("连接管理") {
                                val persist = queryOverride(com.github.kr328.clash.core.Clash.OverrideSlot.Persist)
                                persist.app.lanBlockedDevices = blockedIps.toList()
                                patchOverride(com.github.kr328.clash.core.Clash.OverrideSlot.Persist, persist)
                            }
                            requestRefresh()
                        }
                        ConnectionsDesign.Request.ShowTemporaryRules -> {
                            design.showTemporaryRules(
                                withClash {
                                    queryOverride(com.github.kr328.clash.core.Clash.OverrideSlot.Persist)
                                        .app
                                        .temporaryRules
                                        .orEmpty()
                                }
                            )
                        }
                        is ConnectionsDesign.Request.AddTemporaryRule -> {
                            if (it.connectionId.isNotBlank()) {
                                pendingCloseAfterRule.add(it.connectionId)
                            }
                            withClash { addTemporaryRule(it.rule) }
                            requestRefresh()
                        }
                        is ConnectionsDesign.Request.RemoveTemporaryRule -> {
                            withClash { removeTemporaryRule(it.id) }
                            requestRefresh()
                        }
                        ConnectionsDesign.Request.ClearTemporaryRules -> {
                            withClash { clearTemporaryRules() }
                            requestRefresh()
                        }
                        ConnectionsDesign.Request.ClearClosedConnections -> {
                            design.clearClosedConnections()
                        }
                        ConnectionsDesign.Request.CloseAllConnections -> {
                            withClash { closeAllConnections() }
                            requestRefresh()
                        }
                        ConnectionsDesign.Request.CloseConnectionsExcludingDirect -> {
                            withClash { closeConnectionsExcludingDirect() }
                            requestRefresh()
                        }
                        is ConnectionsDesign.Request.ToggleProcessLookup -> {
                            val mode = if (it.enabled) {
                                com.github.kr328.clash.core.model.ConfigurationOverride.FindProcessMode.Strict
                            } else {
                                com.github.kr328.clash.core.model.ConfigurationOverride.FindProcessMode.Off
                            }
                            scheduleClashMutation("连接管理") {
                                val persist = queryOverride(com.github.kr328.clash.core.Clash.OverrideSlot.Persist)
                                persist.findProcessMode = mode
                                patchOverride(com.github.kr328.clash.core.Clash.OverrideSlot.Persist, persist)
                            }
                            requestRefresh()
                        }
                    }
                }
            }
        }
    }

    private suspend fun refreshConnections(design: ConnectionsDesign) {
        try {
            val includeActive = design.needsActiveConnections()
            val snapshot = fetchConnectionsSnapshot(lastRecentClosedSeq, includeActive)
            if (snapshot.recentClosedSeq > lastRecentClosedSeq) {
                lastRecentClosedSeq = snapshot.recentClosedSeq
            }
            if (!includeActive) {
                design.patchConnections(snapshot, activeIncluded = false)
                return
            }
            val blockedToClose = if (blockedIps.isEmpty()) {
                emptyList()
            } else {
                snapshot.connections.filter { conn -> conn.metadata?.sourceIP in blockedIps }
            }
            if (blockedToClose.isNotEmpty()) {
                withClash {
                    blockedToClose.forEach { conn -> closeConnection(conn.id) }
                }
            }
            val filtered = if (blockedToClose.isEmpty()) {
                snapshot
            } else {
                snapshot.copy(
                    connections = snapshot.connections.filterNot { conn ->
                        conn.metadata?.sourceIP in blockedIps
                    }
                )
            }
            design.patchConnections(filtered, activeIncluded = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            if (!clashRunning) {
                lastRecentClosedSeq = 0L
                design.patchConnections(
                    ConnectionsSnapshot(connections = emptyList()),
                    activeIncluded = true,
                )
            } else {
                Log.w("Failed to refresh connections: ${err.message}", err)
                val now = System.currentTimeMillis()
                if (now - lastErrorToastAtMs >= 10_000L) {
                    lastErrorToastAtMs = now
                    design.showToast(
                        err.message?.takeIf { it.isNotBlank() } ?: "连接列表读取失败，请重试",
                        ToastDuration.Short,
                    )
                }
            }
        }
    }

    private suspend fun fetchConnectionsSnapshot(
        sinceRecentSeq: Long,
        includeActive: Boolean,
    ): ConnectionsSnapshot {
        val pfd = runCatching {
            withClash { queryConnectionsJsonFd(sinceRecentSeq, includeActive) }
        }.onFailure { err ->
            Log.w("queryConnectionsJsonFd failed, falling back to Binder snapshot: ${err.message}")
        }.getOrNull()
        if (pfd != null) {
            val raw = withContext(Dispatchers.IO) {
                ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader(Charsets.UTF_8).use {
                    it.readText()
                }
            }
            return withContext(Dispatchers.Default) {
                connectionsJson.decodeFromString(ConnectionsSnapshot.serializer(), raw)
            }
        }
        return withClash { queryConnectionsSince(sinceRecentSeq, includeActive) }
    }
}
