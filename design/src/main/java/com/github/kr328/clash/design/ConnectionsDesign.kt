package com.github.kr328.clash.design

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.getSystemService
import com.github.kr328.clash.core.model.Connection
import com.github.kr328.clash.core.model.ConnectionsSnapshot
import com.github.kr328.clash.core.model.TemporaryRule
import com.github.kr328.clash.design.adapter.ClosedEntry
import com.github.kr328.clash.design.adapter.ConnectionAdapter
import com.github.kr328.clash.design.adapter.ConnectionDisplayItem
import com.github.kr328.clash.design.connections.ActiveConnectionRows
import com.github.kr328.clash.design.connections.compactRejectClosedEntries
import com.github.kr328.clash.design.connections.rebuildClosedIndexes
import com.github.kr328.clash.design.connections.trimClosedEntriesToMax
import com.github.kr328.clash.design.connections.upsertClosedEntry
import com.github.kr328.clash.design.databinding.DesignConnectionsBinding
import com.github.kr328.clash.design.store.ClosedConnectionsStorage
import com.github.kr328.clash.design.store.LastConnectionsSnapshotStorage
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.applyLinearAdapter
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.patchDataSet
import com.github.kr328.clash.design.util.root
import com.github.kr328.clash.design.util.formatConnectionStartTime
import com.github.kr328.clash.design.util.toBytesString
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.landevices.LanRemoteDeviceFilter
import androidx.recyclerview.widget.SimpleItemAnimator
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

private val CLOSED_LIMIT_OPTIONS = listOf(1000, 5000, 10000, 20000)

/** 已关闭列表落盘节流间隔，与桌面端 CONNECTION_PERSIST_THROTTLE_MS 对齐 */
private const val CLOSED_PERSIST_THROTTLE_MS = 30_000L

class ConnectionsDesign(
    context: Context,
    private val uiStore: UiStore,
) : Design<ConnectionsDesign.Request>(context) {
    sealed class Request {
        data class CloseConnection(val connection: Connection) : Request()
        data class DisconnectDevice(val sourceIp: String) : Request()
        data class DisableDevice(val sourceIp: String) : Request()
        data class EnableDevice(val sourceIp: String) : Request()
        object ShowTemporaryRules : Request()
        data class AddTemporaryRule(val rule: TemporaryRule, val connectionId: String) : Request()
        data class RemoveTemporaryRule(val id: String) : Request()
        object ClearTemporaryRules : Request()
        object ClearClosedConnections : Request()
        object CloseAllConnections : Request()
        object CloseConnectionsExcludingDirect : Request()
        data class ToggleProcessLookup(val enabled: Boolean) : Request()
    }

    private enum class TabMode {
        Active,
        Closed,
        Devices,
    }

    private enum class DeviceAction {
        Disconnect,
        Disable,
        Cancel,
    }

    private val binding = DesignConnectionsBinding
        .inflate(context.layoutInflater, context.root, false)
    private val adapter = ConnectionAdapter(
        context,
        scope = this,
        onClose = { conn ->
            val sourceIp = conn.metadata?.sourceIP.orEmpty()
            if (conn.id.startsWith("blocked-device:") && sourceIp.isNotEmpty()) {
                requests.trySend(Request.EnableDevice(sourceIp))
            } else if (conn.id.startsWith("device:") && sourceIp.isNotEmpty()) {
                launch {
                    when (showDeviceActionDialog()) {
                        DeviceAction.Disconnect -> requests.trySend(Request.DisconnectDevice(sourceIp))
                        DeviceAction.Disable -> requests.trySend(Request.DisableDevice(sourceIp))
                        DeviceAction.Cancel -> Unit
                    }
                }
            } else {
                requests.trySend(Request.CloseConnection(conn))
            }
        },
        onClick = { item ->
            launch { showConnectionDetailDialog(item) }
        },
        onCopy = { displayText ->
            launch {
                context.getSystemService<ClipboardManager>()?.setPrimaryClip(
                    ClipData.newPlainText("connection", displayText)
                )
                showToast(R.string.copied, ToastDuration.Short)
            }
        },
        onAddTemporaryRule = { connection -> showTemporaryRuleTypeDialog(connection) },
    )

    private var temporaryRuleTargets: List<String> = listOf("DIRECT", "REJECT")

    /** When true, newest connections first (descending by start time). */
    private var sortNewestFirst = true
    private var lastSnapshot: ConnectionsSnapshot? = null
    private var snapshotVersion: Long = 0L
    private var persistedSnapshotVersion: Long = 0L
    private var closedVersion: Long = 0L
    private var persistedClosedVersion: Long = 0L
    private val activeRows = ActiveConnectionRows()

    /** 已关闭连接（带时间戳）；内存与 [ClosedConnectionsStorage] 同步，持久化保留 24 小时 */
    private val closedEntries = mutableListOf<ClosedEntry>()
    private val closedIds = HashSet<String>()
    private val closedRejectIndexByKey = HashMap<String, Int>()
    private val closedStartLabels = linkedMapOf<String, String>()
    private var closedPersistJob: Job? = null
    private val refreshMutex = Mutex()
    private var refreshDisplayJob: Job? = null
    private var refreshDisplayPending = false
    private var scrollToTopAfterRefresh = false
    private var tabMode: TabMode = TabMode.Active
    private var searchQuery: String = ""
    private var searchDebounceJob: Job? = null
    var mergeByDomain: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (tabMode == TabMode.Closed) requestRefreshDisplayItems()
        }

    val closedLimitOptions: List<Int> get() = CLOSED_LIMIT_OPTIONS
    var closedLimit: Int
        get() {
            val v = uiStore.connectionsClosedLimit
            return if (v in CLOSED_LIMIT_OPTIONS) v else ClosedConnectionsStorage.DEFAULT_MAX_CLOSED_COUNT
        }
        set(value) {
            if (value !in CLOSED_LIMIT_OPTIONS) return
            uiStore.connectionsClosedLimit = value
            val before = closedEntries.size
            trimClosedEntriesToLimit()
            if (closedEntries.size != before) {
                closedVersion++
                schedulePersistClosedEntries()
            }
            if (tabMode == TabMode.Closed) requestRefreshDisplayItems()
            updateTabLabels()
        }

    val activeCount: Int get() = lastSnapshot?.connections?.size ?: 0
    val closedCount: Int get() = closedEntries.size

    override val root: View
        get() = binding.root

    fun needsActiveConnections(): Boolean = tabMode != TabMode.Closed

    /** 进入连接页时从磁盘恢复已关闭列表（与桌面端 IndexedDB 恢复一致） */
    suspend fun loadPersistedClosedEntries() {
        val loaded = ClosedConnectionsStorage.load(context, closedLimit).compactRejectClosedEntries()
        val trimmed = ClosedConnectionsStorage.trimToMaxCount(loaded, closedLimit)
        withContext(Dispatchers.Main) {
            closedEntries.clear()
            closedEntries.addAll(trimmed)
            closedEntries.rebuildClosedIndexes(closedRejectIndexByKey, closedIds)
            persistedClosedVersion = closedVersion
            updateTabLabels()
        }
    }

    suspend fun patchConnections(snapshot: ConnectionsSnapshot, activeIncluded: Boolean = true) {
        if (!activeIncluded) {
            withContext(Dispatchers.Main) {
                var closedPersistChanged = mergeRecentClosedFromSnapshot(snapshot, emptySet())
                if (closedPersistChanged) {
                    trimClosedEntriesToLimit()
                    closedVersion++
                    schedulePersistClosedEntries()
                    updateTabLabels()
                    requestRefreshDisplayItems()
                }
            }
            return
        }
        val previous = lastSnapshot ?: LastConnectionsSnapshotStorage.load(context)
        val currentIds = withContext(Dispatchers.Default) {
            snapshot.connections.mapTo(HashSet(snapshot.connections.size)) { it.id }
        }
        withContext(Dispatchers.Main) {
            val nowMs = System.currentTimeMillis()
            var closedPersistChanged = false
            if (previous != null) {
                for (conn in previous.connections) {
                    if (conn.id !in currentIds && conn.id !in closedIds) {
                        if (closedEntries.upsertClosedEntry(ClosedEntry(conn, nowMs), closedRejectIndexByKey, closedIds)) {
                            closedPersistChanged = true
                        }
                    }
                }
            }

            if (mergeRecentClosedFromSnapshot(snapshot, currentIds)) {
                closedPersistChanged = true
            }

            val beforePrune = closedEntries.size
            val limit = closedLimit
            if (beforePrune > limit) {
                val snapshotToPrune = closedEntries.toList()
                val versionBeforePrune = closedVersion
                val pruned = withContext(Dispatchers.Default) {
                    trimClosedEntriesToMax(snapshotToPrune, limit)
                }
                if (pruned != null) {
                    if (closedVersion == versionBeforePrune && closedEntries.size == snapshotToPrune.size) {
                        closedEntries.clear()
                        closedEntries.addAll(pruned)
                        closedEntries.rebuildClosedIndexes(closedRejectIndexByKey, closedIds)
                    } else {
                        trimClosedEntriesToLimit()
                    }
                }
            }
            if (closedEntries.size != beforePrune) closedPersistChanged = true
            if (closedPersistChanged) {
                closedVersion++
                schedulePersistClosedEntries()
            }

            if (lastSnapshot == null || lastSnapshot?.connections != snapshot.connections) {
                snapshotVersion++
            }
            lastSnapshot = snapshot
            activeRows.update(snapshot.connections, nowMs)
            updateTabLabels()
            if (tabMode != TabMode.Closed || closedPersistChanged) {
                requestRefreshDisplayItems()
            }
        }
    }

    private fun requestRefreshDisplayItems(scrollToTop: Boolean = false) {
        if (scrollToTop) scrollToTopAfterRefresh = true
        if (refreshDisplayJob?.isActive == true) {
            refreshDisplayPending = true
            return
        }
        refreshDisplayJob = launch(Dispatchers.Main) {
            do {
                refreshDisplayPending = false
                val shouldScrollTop = scrollToTopAfterRefresh
                scrollToTopAfterRefresh = false
                refreshDisplayItems()
                if (shouldScrollTop) {
                    binding.recyclerList.scrollToPosition(0)
                }
            } while (refreshDisplayPending && isActive)
        }
    }

    private suspend fun refreshDisplayItems() {
        refreshMutex.withLock {
            val mode = tabMode
            val query = searchQuery
            val newestFirst = sortNewestFirst
            val mergeDomain = mergeByDomain
            val rawItems = when (mode) {
                TabMode.Active -> buildActiveDisplayItems(newestFirst)
                TabMode.Closed -> {
                    val closedSnapshot = closedEntries.toList()
                    withContext(Dispatchers.Default) {
                        buildClosedDisplayItems(closedSnapshot, mergeDomain, newestFirst)
                    }
                }
                TabMode.Devices -> {
                    val snapshot = lastSnapshot
                    val blockedIps = uiStore.lanBlockedSourceIps
                    withContext(Dispatchers.IO) {
                        val localIps = LanRemoteDeviceFilter.collectLocalInterfaceIps()
                        buildDeviceDisplayItems(snapshot, localIps, blockedIps)
                    }
                }
            }
            val items = if (query.isEmpty()) {
                rawItems
            } else {
                withContext(Dispatchers.Default) {
                    rawItems.filter { matchesSearchQuery(it, query) }
                }
            }
            adapter.patchDataSet(
                adapter::displayItems,
                items,
                detectMove = items.size <= 1500,
                getChangePayload = { oldItem, newItem ->
                    if (oldItem.isClosed == newItem.isClosed &&
                        oldItem.startTimeDisplayText == newItem.startTimeDisplayText &&
                        oldItem.connection.copy(
                            upload = newItem.connection.upload,
                            download = newItem.connection.download,
                        ) == newItem.connection
                    ) {
                        ConnectionAdapter.PAYLOAD_TRAFFIC
                    } else {
                        null
                    }
                },
            ) { it.connection.id }
            if (items.isEmpty()) {
                binding.emptyView.setText(
                    when {
                        query.isNotEmpty() -> R.string.connections_empty_search
                        mode == TabMode.Active -> R.string.connections_empty_active
                        mode == TabMode.Closed -> R.string.connections_empty_closed
                        else -> R.string.connections_empty_devices
                    }
                )
                binding.emptyView.visibility = View.VISIBLE
            } else {
                binding.emptyView.visibility = View.GONE
            }
        }
    }

    private fun matchesSearchQuery(item: ConnectionDisplayItem, query: String): Boolean {
        val conn = item.connection
        val meta = conn.metadata
        return (meta?.host?.contains(query, ignoreCase = true) == true) ||
            (meta?.process?.contains(query, ignoreCase = true) == true) ||
            (meta?.sourceIP?.contains(query, ignoreCase = true) == true) ||
            conn.chains.contains(query, ignoreCase = true) ||
            conn.rule.contains(query, ignoreCase = true) ||
            conn.rulePayload.contains(query, ignoreCase = true) ||
            item.startTimeDisplayText.contains(query, ignoreCase = true)
    }

    private fun buildActiveDisplayItems(newestFirst: Boolean): List<ConnectionDisplayItem> =
        activeRows.build(newestFirst)

    private fun buildClosedDisplayItems(
        entries: List<ClosedEntry>,
        mergeDomain: Boolean,
        newestFirst: Boolean,
    ): List<ConnectionDisplayItem> {
        var conns = entries.map { it.connection }
        if (mergeDomain && conns.isNotEmpty()) {
            conns = mergeConnectionsByHost(conns)
        }
        val sorted = conns.sortedBy { it.start }.let { list ->
            if (newestFirst) list.asReversed() else list
        }
        return sorted.map { conn ->
            val startLabel = synchronized(closedStartLabels) { closedStartLabels[conn.start] }
                ?: conn.start.formatConnectionStartTime().also { formatted ->
                    synchronized(closedStartLabels) {
                        val maxCacheSize = maxOf(4096, closedLimit)
                        if (closedStartLabels.size >= maxCacheSize && !closedStartLabels.containsKey(conn.start)) {
                            val it = closedStartLabels.keys.iterator()
                            if (it.hasNext()) {
                                it.next()
                                it.remove()
                            }
                        }
                        closedStartLabels[conn.start] = formatted
                    }
                }
            val trafficLine = "↓ ${conn.download.toBytesString()} ↑ ${conn.upload.toBytesString()}"
            ConnectionDisplayItem(conn, trafficLine, startLabel, isClosed = true)
        }
    }

    private fun buildDeviceDisplayItems(
        snapshot: ConnectionsSnapshot?,
        localIps: Set<String>,
        blockedIps: Set<String>,
    ): List<ConnectionDisplayItem> {
        snapshot ?: return emptyList()
        val remoteLanConnections = snapshot.connections.filter {
            LanRemoteDeviceFilter.isRemoteLanClient(it, localIps)
        }
        val groups = remoteLanConnections
            .filter { !it.metadata?.sourceIP.isNullOrEmpty() }
            .groupBy { it.metadata?.sourceIP ?: "" }
        val activeItems = groups.entries
            .sortedByDescending { it.value.size }
            .map { (sourceIp, group) ->
                val latest = group.maxByOrNull { it.start } ?: group.first()
                val latestHostPort = formatHostPort(
                    latest.metadata?.host.orEmpty(),
                    latest.metadata?.destinationPort.orEmpty(),
                )
                val merged = latest.copy(
                    id = "device:$sourceIp",
                    upload = group.sumOf { it.upload },
                    download = group.sumOf { it.download },
                    metadata = latest.metadata?.copy(host = latestHostPort),
                )
                val trafficLine = context.getString(
                    R.string.connections_device_conn_count,
                    group.size,
                )
                ConnectionDisplayItem(
                    connection = merged,
                    trafficDisplayText = trafficLine,
                    startTimeDisplayText = sourceIp,
                    isClosed = false,
                )
            }
        val blockedItems = blockedIps
            .filter { blockedIp -> blockedIp.isNotBlank() && blockedIp !in groups.keys }
            .sorted()
            .map { blockedIp ->
                val blockedConn = Connection(
                    id = "blocked-device:$blockedIp",
                    metadata = com.github.kr328.clash.core.model.ConnectionMetadata(sourceIP = blockedIp),
                )
                ConnectionDisplayItem(
                    connection = blockedConn,
                    trafficDisplayText = context.getString(R.string.connections_device_blocked),
                    startTimeDisplayText = blockedIp,
                    isClosed = false,
                )
            }
        return activeItems + blockedItems
    }

    private fun formatHostPort(host: String, destinationPort: String): String {
        val h = host.trim()
        val p = destinationPort.trim()
        if (h.isEmpty()) return h
        if (p.isEmpty()) return h
        return "$h:$p"
    }

    private fun mergeConnectionsByHost(connections: List<Connection>): List<Connection> {
        val byHost = connections.groupBy { it.metadata?.host?.takeIf { h -> h.isNotEmpty() } ?: it.id }
        return byHost.values.map { group ->
            val first = group.first()
            val upload = group.sumOf { it.upload }
            val download = group.sumOf { it.download }
            val latest = group.maxByOrNull { it.start } ?: first
            first.copy(upload = upload, download = download, start = latest.start)
        }
    }

    /** 合并内核 REJECT 短时缓冲，避免连接存活时间短于轮询间隔而漏记 */
    private fun mergeRecentClosedFromSnapshot(
        snapshot: ConnectionsSnapshot,
        currentIds: Set<String>,
    ): Boolean {
        if (snapshot.recentClosed.isEmpty()) return false
        var changed = false
        for (recent in snapshot.recentClosed) {
            if (recent.id in currentIds || recent.id in closedIds) continue
            val conn = recent.toConnection()
            if (closedEntries.upsertClosedEntry(ClosedEntry(conn, recent.closedAt), closedRejectIndexByKey, closedIds)) {
                changed = true
            }
        }
        return changed
    }

    fun clearClosedConnections() {
        closedPersistJob?.cancel()
        closedPersistJob = null
        closedEntries.clear()
        closedIds.clear()
        closedRejectIndexByKey.clear()
        synchronized(closedStartLabels) { closedStartLabels.clear() }
        val appContext = context.applicationContext
        val limit = closedLimit
        closedVersion++
        val version = closedVersion
        launch(Dispatchers.Main) {
            ClosedConnectionsStorage.save(appContext, emptyList(), limit)
            if (closedVersion == version) persistedClosedVersion = version
        }
        if (tabMode == TabMode.Closed) requestRefreshDisplayItems()
        updateTabLabels()
    }

    /** 仅按条数上限裁剪，保持按 closedAt 升序（最旧在前、最新在尾）以兼容增量追加，淘汰头部最旧条目 */
    private fun trimClosedEntriesToLimit() {
        val max = closedLimit
        val excess = closedEntries.size - max
        if (excess <= 0) return
        var monotonic = true
        for (i in 1 until closedEntries.size) {
            if (closedEntries[i].closedAt < closedEntries[i - 1].closedAt) {
                monotonic = false
                break
            }
        }
        if (!monotonic) {
            closedEntries.sortBy { it.closedAt }
        }
        closedEntries.subList(0, excess).clear()
        closedEntries.rebuildClosedIndexes(closedRejectIndexByKey, closedIds)
    }

    /** 节流写盘：已有定时任务时不重置，连续变更时最多约每 30 秒落盘一次 */
    private fun schedulePersistClosedEntries() {
        if (closedPersistJob?.isActive == true) return
        val appContext = context.applicationContext
        closedPersistJob = launch(Dispatchers.Main) {
            delay(CLOSED_PERSIST_THROTTLE_MS)
            val entriesSnapshot = closedEntries.toList()
            val limit = closedLimit
            val version = closedVersion
            ClosedConnectionsStorage.save(appContext, entriesSnapshot, limit)
            if (closedVersion == version) persistedClosedVersion = version
        }
    }

    fun onTabActiveClick() {
        tabMode = TabMode.Active
        requestRefreshDisplayItems()
        updateTabAndToolbarVisibility()
    }

    fun onTabClosedClick() {
        tabMode = TabMode.Closed
        requestRefreshDisplayItems()
        updateTabAndToolbarVisibility()
    }

    fun onTabDeviceClick() {
        tabMode = TabMode.Devices
        requestRefreshDisplayItems()
        updateTabAndToolbarVisibility()
    }

    fun onMergeByDomainClick() {
        mergeByDomain = !mergeByDomain
        binding.mergeByDomainButton?.text = context.getString(
            if (mergeByDomain) R.string.connections_cancel_merge else R.string.connections_merge_by_domain
        )
    }

    fun onClearClosedClick() {
        if (closedCount <= 0) return
        showManagedDialog(
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.connections_clear_closed)
                .setMessage(R.string.connections_clear_closed_confirm)
                .setPositiveButton(R.string.ok) { _, _ ->
                    requests.trySend(Request.ClearClosedConnections)
                }
                .setNegativeButton(R.string.cancel, null)
        )
    }

    fun onCloseAllConnectionsClick() {
        if (activeCount <= 0) return
        showManagedDialog(
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.connections_close_all)
                .setMessage(R.string.connections_close_all_confirm)
                .setPositiveButton(R.string.connections_close_all) { _, _ ->
                    requests.trySend(Request.CloseAllConnections)
                }
                .setNegativeButton(R.string.cancel, null)
        )
    }

    fun onCloseConnectionsExcludingDirectClick() {
        requests.trySend(Request.CloseConnectionsExcludingDirect)
    }

    fun onTemporaryRulesClick() {
        requests.trySend(Request.ShowTemporaryRules)
    }

    fun setTemporaryRuleTargets(groupNames: List<String>) {
        temporaryRuleTargets = (listOf("DIRECT", "REJECT") + groupNames)
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
    }

    fun showTemporaryRules(rules: List<TemporaryRule>) {
        if (rules.isEmpty()) {
            showManagedDialog(
                MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.temporary_rules)
                    .setMessage(R.string.temporary_rules_empty)
                    .setPositiveButton(R.string.ok, null)
            )
            return
        }
        val labels = rules.map { "${it.ruleType}, ${it.payload} → ${it.target}" }.toTypedArray()
        showManagedDialog(
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.temporary_rules)
                .setItems(labels) { _, index -> requests.trySend(Request.RemoveTemporaryRule(rules[index].id)) }
                .setNeutralButton(R.string.temporary_rules_clear) { _, _ ->
                    requests.trySend(Request.ClearTemporaryRules)
                }
                .setNegativeButton(R.string.cancel, null)
        )
    }

    private fun showTemporaryRuleTypeDialog(connection: Connection) {
        val metadata = connection.metadata ?: return
        val candidates = buildList {
            metadata.process.trim().takeIf(::isSafeTemporaryRulePayload)?.let {
                add(TemporaryRuleCandidate("PROCESS-NAME", it, it))
            }
            metadata.host.trim().takeIf(::isSafeTemporaryRulePayload)?.let {
                add(TemporaryRuleCandidate("DOMAIN-SUFFIX", it, it))
            }
            metadata.sourceIP.trim().takeIf { isPrivateIpv4(it) && isSafeTemporaryRulePayload("$it/32") }?.let {
                add(TemporaryRuleCandidate("SRC-IP-CIDR", "$it/32", it))
            }
        }
        if (candidates.isEmpty()) return
        showManagedDialog(
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.temporary_rules_rule_type)
                .setItems(candidates.map { "${it.ruleType}: ${it.label}" }.toTypedArray()) { _, index ->
                    showTemporaryRuleTargetDialog(candidates[index], connection.id)
                }
                .setNegativeButton(R.string.cancel, null)
        )
    }

    private fun showTemporaryRuleTargetDialog(candidate: TemporaryRuleCandidate, connectionId: String) {
        showManagedDialog(
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.temporary_rules_target)
                .setItems(temporaryRuleTargets.toTypedArray()) { _, index ->
                    val target = temporaryRuleTargets[index]
                    if (target.any { it == ',' || it == '\n' || it == '\r' }) {
                        return@setItems
                    }
                    requests.trySend(
                        Request.AddTemporaryRule(
                            TemporaryRule(
                                id = java.util.UUID.randomUUID().toString(),
                                ruleType = candidate.ruleType,
                                payload = candidate.payload,
                                target = target,
                                label = candidate.label,
                                createdAt = System.currentTimeMillis(),
                            ),
                            connectionId,
                        )
                    )
                }
                .setNegativeButton(R.string.cancel, null)
        )
    }

    private fun isSafeTemporaryRulePayload(value: String): Boolean {
        return value.isNotEmpty() && value.none { it == ',' || it == '\n' || it == '\r' }
    }

    private fun isPrivateIpv4(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        return octets[0] == 10 || octets[0] == 127 ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 192 && octets[1] == 168)
    }

    private data class TemporaryRuleCandidate(val ruleType: String, val payload: String, val label: String)

    data class PersistSnapshot(
        val lastSnapshot: ConnectionsSnapshot?,
        val closedEntries: List<ClosedEntry>,
        val closedLimit: Int,
        val appContext: Context,
        val saveLastSnapshot: Boolean,
        val saveClosedEntries: Boolean,
    )

    /** 在主线程同步捕获不可变持久化快照并取消节流任务，供后台 IO 落盘使用。 */
    fun capturePersistSnapshot(): PersistSnapshot {
        closedPersistJob?.cancel()
        closedPersistJob = null
        val saveLast = lastSnapshot != null && snapshotVersion != persistedSnapshotVersion
        val saveClosed = closedVersion != persistedClosedVersion
        if (saveLast) persistedSnapshotVersion = snapshotVersion
        if (saveClosed) persistedClosedVersion = closedVersion
        return PersistSnapshot(
            lastSnapshot = if (saveLast) lastSnapshot else null,
            closedEntries = if (saveClosed) closedEntries.toList() else emptyList(),
            closedLimit = closedLimit,
            appContext = context.applicationContext,
            saveLastSnapshot = saveLast,
            saveClosedEntries = saveClosed,
        )
    }

    /** 离开连接页时持久化活跃快照与已关闭列表（与桌面端 setConnectionSnapshot 一致） */
    suspend fun persistState() {
        val snap = capturePersistSnapshot()
        if (snap.saveLastSnapshot) {
            snap.lastSnapshot?.let { LastConnectionsSnapshotStorage.save(snap.appContext, it) }
        }
        if (snap.saveClosedEntries) {
            ClosedConnectionsStorage.save(snap.appContext, snap.closedEntries, snap.closedLimit)
        }
    }

    private fun updateTabAndToolbarVisibility() {
        val checkedId = when (tabMode) {
            TabMode.Active -> R.id.tab_active_button
            TabMode.Closed -> R.id.tab_closed_button
            TabMode.Devices -> R.id.tab_device_button
        }
        binding.tabToggleGroup?.check(checkedId)
        binding.tabActiveButton?.isSelected = tabMode == TabMode.Active
        binding.tabClosedButton?.isSelected = tabMode == TabMode.Closed
        binding.tabDeviceButton?.isSelected = tabMode == TabMode.Devices
        binding.closedToolbar?.visibility = if (tabMode == TabMode.Closed) View.VISIBLE else View.GONE
        binding.activeToolbar?.visibility = if (tabMode == TabMode.Active) View.VISIBLE else View.GONE
        updateTabLabels()
    }

    private fun updateTabLabels() {
        binding.tabActiveButton?.text =
            "${context.getString(R.string.connections_active)} $activeCount"
        binding.tabClosedButton?.text =
            "${context.getString(R.string.connections_closed)} $closedCount"
    }

    init {
        binding.self = this
        binding.activityBarLayout.applyFrom(context)
        binding.recyclerList.applyLinearAdapter(context, adapter)
        (binding.recyclerList.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.sortOrderView.setOnClickListener { toggleSortOrder() }
        TooltipCompat.setTooltipText(
            binding.temporaryRulesView,
            context.getString(R.string.temporary_rules),
        )
        updateSortOrderButtonTooltip()
        binding.searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val trimmed = s?.toString()?.trim().orEmpty()
                binding.searchClearView.visibility =
                    if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                searchDebounceJob?.cancel()
                if (trimmed.isEmpty()) {
                    if (searchQuery != "") {
                        searchQuery = ""
                        requestRefreshDisplayItems()
                    }
                } else {
                    searchDebounceJob = launch(Dispatchers.Main) {
                        delay(160L)
                        if (searchQuery != trimmed) {
                            searchQuery = trimmed
                            requestRefreshDisplayItems()
                        }
                    }
                }
            }
        })
        binding.searchClearView.setOnClickListener {
            binding.searchInput.setText("")
        }
        updateTabAndToolbarVisibility()
        updateRetentionButtonText()
        updateProcessLookupButtonText()
        binding.mergeByDomainButton?.text = context.getString(
            if (mergeByDomain) R.string.connections_cancel_merge else R.string.connections_merge_by_domain
        )
    }

    var processLookupEnabled: Boolean = true
        set(value) {
            field = value
            updateProcessLookupButtonText()
        }

    fun onToggleProcessLookupClick() {
        val next = !processLookupEnabled
        processLookupEnabled = next
        requests.trySend(Request.ToggleProcessLookup(next))
    }

    private fun updateProcessLookupButtonText() {
        binding.processLookupToggleButton?.text = context.getString(
            if (processLookupEnabled) R.string.connections_process_lookup_on
            else R.string.connections_process_lookup_off
        )
    }

    fun onRetentionButtonClick() {
        val labels = closedLimitOptions.map { retentionLabel(it) }.toTypedArray()
        val currentIndex = closedLimitOptions.indexOf(closedLimit).coerceAtLeast(0)
        showManagedDialog(
            MaterialAlertDialogBuilder(context)
                .setSingleChoiceItems(labels, currentIndex) { dialog, which ->
                    closedLimit = closedLimitOptions.getOrNull(which) ?: closedLimit
                    updateRetentionButtonText()
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
        )
    }

    private fun updateRetentionButtonText() {
        binding.retentionButton.text = retentionLabel(closedLimit)
    }

    private fun retentionLabel(limit: Int): String = context.getString(
        when (limit) {
            1000 -> R.string.connections_limit_1000
            5000 -> R.string.connections_limit_5000
            10000 -> R.string.connections_limit_10000
            20000 -> R.string.connections_limit_20000
            else -> R.string.connections_limit_5000
        }
    )

    private fun toggleSortOrder() {
        sortNewestFirst = !sortNewestFirst
        updateSortOrderButtonTooltip()
        lastSnapshot?.let {
            requestRefreshDisplayItems(scrollToTop = true)
        }
    }

    private fun updateSortOrderButtonTooltip() {
        val label = context.getString(
            if (sortNewestFirst) R.string.connections_sort_newest_first
            else R.string.connections_sort_oldest_first
        )
        binding.sortOrderView.contentDescription = label
        TooltipCompat.setTooltipText(binding.sortOrderView, label)
    }

    private suspend fun showConnectionDetailDialog(item: ConnectionDisplayItem) {
        val conn = item.connection
        val meta = conn.metadata
        val isDeviceItem = conn.id.startsWith("device:") || conn.id.startsWith("blocked-device:")
        val ruleText = buildString {
            if (conn.rule.isNotEmpty()) {
                append(conn.rule)
                if (conn.rulePayload.isNotEmpty()) append(", ").append(conn.rulePayload)
                if (conn.ruleDetail.isNotEmpty()) append(" [").append(conn.ruleDetail).append("]")
            }
        }
        val hostLine = buildString {
            append(meta?.host.orEmpty())
            val port = meta?.destinationPort.orEmpty()
            if (isNotEmpty() && port.isNotEmpty()) append(':').append(port)
            else if (isEmpty() && port.isNotEmpty()) append(':').append(port)
        }
        val srcLine = meta?.sourceIP.orEmpty()
        val detailLines = buildList {
            fun addField(labelRes: Int, value: String?) {
                val clean = value?.trim().orEmpty()
                if (clean.isNotEmpty()) add("${context.getString(labelRes)}: $clean")
            }
            addField(R.string.connections_detail_host, hostLine)
            addField(R.string.connections_detail_network, meta?.network?.uppercase())
            addField(R.string.connections_detail_process, meta?.process)
            addField(R.string.connections_detail_source, srcLine)
            addField(R.string.connections_detail_start_time, item.startTimeDisplayText)
            addField(R.string.connections_detail_traffic, item.trafficDisplayText)
            addField(R.string.connections_detail_chain, conn.chains)
            addField(R.string.connections_detail_rule, ruleText)
        }
        val message = detailLines.joinToString("\n")
        val canAddRule = !item.isClosed && !isDeviceItem && meta != null

        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Unit> { ctx ->
                val builder = MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.connections_detail_title)
                    .setMessage(message)
                    .setPositiveButton(R.string.connections_detail_copy) { _, _ ->
                        context.getSystemService<ClipboardManager>()?.setPrimaryClip(
                            ClipData.newPlainText("connection_detail", message)
                        )
                        launch { showToast(R.string.copied, ToastDuration.Short) }
                    }
                    .setNegativeButton(R.string.ok, null)
                    .setOnDismissListener {
                        if (ctx.isActive) ctx.resume(Unit)
                    }
                if (canAddRule) {
                    builder.setNeutralButton(R.string.connections_detail_add_rule) { _, _ ->
                        showTemporaryRuleTypeDialog(conn)
                    }
                }
                val dialog = showManagedDialog(builder)
                ctx.invokeOnCancellation {
                    dialog.dismiss()
                }
            }
        }
    }

    private suspend fun showDeviceActionDialog(): DeviceAction {
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { ctx ->
                val dialog = showManagedDialog(
                    MaterialAlertDialogBuilder(context)
                        .setTitle(R.string.connections_device_action_title)
                        .setMessage(R.string.connections_device_action_message)
                        .setPositiveButton(R.string.connections_disconnect_device) { _, _ ->
                            if (ctx.isActive) ctx.resume(DeviceAction.Disconnect)
                        }
                        .setNeutralButton(R.string.connections_disable_device) { _, _ ->
                            if (ctx.isActive) ctx.resume(DeviceAction.Disable)
                        }
                        .setNegativeButton(R.string.cancel) { _, _ ->
                            if (ctx.isActive) ctx.resume(DeviceAction.Cancel)
                        }
                        .setOnDismissListener {
                            if (ctx.isActive) ctx.resume(DeviceAction.Cancel)
                        }
                )
                ctx.invokeOnCancellation {
                    dialog.dismiss()
                }
            }
        }
    }
}
