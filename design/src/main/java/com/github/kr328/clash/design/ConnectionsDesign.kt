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
import com.github.kr328.clash.design.connections.rejectDedupeKey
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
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
    private val activeRows = ActiveConnectionRows()

    /** 已关闭连接（带时间戳）；内存与 [ClosedConnectionsStorage] 同步，持久化保留 24 小时 */
    private val closedEntries = mutableListOf<ClosedEntry>()
    private var closedPersistJob: Job? = null
    private var tabMode: TabMode = TabMode.Active
    private var searchQuery: String = ""
    var mergeByDomain: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (tabMode == TabMode.Closed) launch { refreshDisplayItems() }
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
            if (closedEntries.size != before) schedulePersistClosedEntries()
            launch {
                if (tabMode == TabMode.Closed) refreshDisplayItems()
                withContext(Dispatchers.Main) { updateTabLabels() }
            }
        }

    val activeCount: Int get() = lastSnapshot?.connections?.size ?: 0
    val closedCount: Int get() = closedEntries.size

    override val root: View
        get() = binding.root

    /** 进入连接页时从磁盘恢复已关闭列表（与桌面端 IndexedDB 恢复一致） */
    suspend fun loadPersistedClosedEntries() {
        val loaded = ClosedConnectionsStorage.load(context, closedLimit).compactRejectClosedEntries()
        closedEntries.clear()
        closedEntries.addAll(ClosedConnectionsStorage.trimToMaxCount(loaded, closedLimit))
        withContext(Dispatchers.Main) { updateTabLabels() }
    }

    suspend fun patchConnections(snapshot: ConnectionsSnapshot) {
        var previous = lastSnapshot
        val nowMs = System.currentTimeMillis()

        if (previous == null) {
            previous = LastConnectionsSnapshotStorage.load(context)
        }

        var closedPersistChanged = false
        val currentIds = snapshot.connections.map { it.id }.toSet()
        val existingClosedIds = closedEntries.map { it.connection.id }.toSet()
        if (previous != null) {
            previous.connections
                .filter { it.id !in currentIds && it.id !in existingClosedIds }
                .forEach { conn ->
                    if (closedEntries.upsertClosedEntry(ClosedEntry(conn, nowMs))) {
                        closedPersistChanged = true
                    }
                }
        }

        if (mergeRecentClosedFromSnapshot(snapshot, existingClosedIds, currentIds)) {
            closedPersistChanged = true
        }

        val beforePrune = closedEntries.size
        trimClosedEntriesToLimit()
        if (closedEntries.size != beforePrune) closedPersistChanged = true
        if (closedPersistChanged) schedulePersistClosedEntries()

        lastSnapshot = snapshot
        activeRows.update(snapshot.connections, nowMs)
        withContext(Dispatchers.Main) {
            updateTabLabels()
            if (tabMode != TabMode.Closed || closedPersistChanged) {
                refreshDisplayItems()
            }
        }
    }

    private suspend fun refreshDisplayItems() {
        withContext(Dispatchers.Main) {
            val rawItems = when (tabMode) {
                TabMode.Active -> buildActiveDisplayItems()
                TabMode.Closed -> buildClosedDisplayItems()
                TabMode.Devices -> buildDeviceDisplayItems()
            }
            val q = searchQuery
            val items = if (q.isEmpty()) {
                rawItems
            } else {
                rawItems.filter { matchesSearchQuery(it, q) }
            }
            adapter.patchDataSet(adapter::displayItems, items, detectMove = true) { it.connection.id }
            if (items.isEmpty()) {
                binding.emptyView.setText(
                    when {
                        q.isNotEmpty() -> R.string.connections_empty_search
                        tabMode == TabMode.Active -> R.string.connections_empty_active
                        tabMode == TabMode.Closed -> R.string.connections_empty_closed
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

    private fun buildActiveDisplayItems(): List<ConnectionDisplayItem> =
        activeRows.build(sortNewestFirst)

    private fun buildClosedDisplayItems(): List<ConnectionDisplayItem> {
        var conns = closedEntries.map { it.connection }
        if (mergeByDomain && conns.isNotEmpty()) {
            conns = mergeConnectionsByHost(conns)
        }
        val sorted = conns.sortedBy { it.start }.let { list ->
            if (sortNewestFirst) list.asReversed() else list
        }
        return sorted.map { conn ->
            val trafficLine = "↓ ${conn.download.toBytesString()} ↑ ${conn.upload.toBytesString()}"
            ConnectionDisplayItem(conn, trafficLine, conn.start.formatConnectionStartTime(), isClosed = true)
        }
    }

    private fun buildDeviceDisplayItems(): List<ConnectionDisplayItem> {
        val snapshot = lastSnapshot ?: return emptyList()
        val localIps = LanRemoteDeviceFilter.collectLocalInterfaceIps()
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
        val blockedItems = uiStore.lanBlockedSourceIps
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
        existingClosedIds: Set<String>,
        currentIds: Set<String>,
    ): Boolean {
        if (snapshot.recentClosed.isEmpty()) return false
        var changed = false
        val knownIds = existingClosedIds.toMutableSet()
        for (recent in snapshot.recentClosed) {
            if (recent.id in currentIds) continue
            if (recent.id in knownIds && recent.toConnection().rejectDedupeKey() == null) continue
            if (closedEntries.upsertClosedEntry(ClosedEntry(recent.toConnection(), recent.closedAt))) {
                knownIds.add(recent.id)
                changed = true
            }
        }
        return changed
    }

    fun clearClosedConnections() {
        closedPersistJob?.cancel()
        closedPersistJob = null
        closedEntries.clear()
        launch { ClosedConnectionsStorage.save(context, emptyList(), closedLimit) }
        launch {
            if (tabMode == TabMode.Closed) refreshDisplayItems()
            withContext(Dispatchers.Main) { updateTabLabels() }
        }
    }

    /** 仅按条数上限裁剪，保留 closedAt 最新的条目 */
    private fun trimClosedEntriesToLimit() {
        val max = closedLimit
        if (closedEntries.size <= max) return
        closedEntries.sortByDescending { it.closedAt }
        while (closedEntries.size > max) {
            closedEntries.removeAt(closedEntries.lastIndex)
        }
    }

    /** 节流写盘：已有定时任务时不重置，连续变更时最多约每 30 秒落盘一次 */
    private fun schedulePersistClosedEntries() {
        if (closedPersistJob?.isActive == true) return
        closedPersistJob = launch {
            delay(CLOSED_PERSIST_THROTTLE_MS)
            ClosedConnectionsStorage.save(context, closedEntries.toList(), closedLimit)
        }
    }

    fun onTabActiveClick() {
        tabMode = TabMode.Active
        launch { refreshDisplayItems() }
        updateTabAndToolbarVisibility()
    }

    fun onTabClosedClick() {
        tabMode = TabMode.Closed
        launch { refreshDisplayItems() }
        updateTabAndToolbarVisibility()
    }

    fun onTabDeviceClick() {
        tabMode = TabMode.Devices
        launch { refreshDisplayItems() }
        updateTabAndToolbarVisibility()
    }

    fun onMergeByDomainClick() {
        mergeByDomain = !mergeByDomain
        binding.mergeByDomainButton?.text = context.getString(
            if (mergeByDomain) R.string.connections_cancel_merge else R.string.connections_merge_by_domain
        )
    }

    fun onClearClosedClick() {
        requests.trySend(Request.ClearClosedConnections)
    }

    fun onCloseAllConnectionsClick() {
        if (activeCount <= 0) return
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.connections_close_all)
            .setMessage(R.string.connections_close_all_confirm)
            .setPositiveButton(R.string.connections_close_all) { _, _ ->
                requests.trySend(Request.CloseAllConnections)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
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
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.temporary_rules)
                .setMessage(R.string.temporary_rules_empty)
                .setPositiveButton(R.string.ok, null)
                .show()
            return
        }
        val labels = rules.map { "${it.ruleType}, ${it.payload} → ${it.target}" }.toTypedArray()
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.temporary_rules)
            .setItems(labels) { _, index -> requests.trySend(Request.RemoveTemporaryRule(rules[index].id)) }
            .setNeutralButton(R.string.temporary_rules_clear) { _, _ ->
                requests.trySend(Request.ClearTemporaryRules)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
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
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.temporary_rules_rule_type)
            .setItems(candidates.map { "${it.ruleType}: ${it.label}" }.toTypedArray()) { _, index ->
                showTemporaryRuleTargetDialog(candidates[index], connection.id)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showTemporaryRuleTargetDialog(candidate: TemporaryRuleCandidate, connectionId: String) {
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
            .show()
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

    /** 离开连接页时持久化活跃快照与已关闭列表（与桌面端 setConnectionSnapshot 一致） */
    suspend fun persistState() {
        closedPersistJob?.cancel()
        closedPersistJob = null
        lastSnapshot?.let { LastConnectionsSnapshotStorage.save(context, it) }
        ClosedConnectionsStorage.save(context, closedEntries.toList(), closedLimit)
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
        binding.activeToolbar?.visibility = if (tabMode == TabMode.Closed) View.GONE else View.VISIBLE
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
        binding.sortOrderView.setOnClickListener { toggleSortOrder() }
        TooltipCompat.setTooltipText(
            binding.temporaryRulesView,
            context.getString(R.string.temporary_rules),
        )
        TooltipCompat.setTooltipText(
            binding.sortOrderView,
            context.getString(R.string.connections_sort_order),
        )
        binding.searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val trimmed = s?.toString()?.trim().orEmpty()
                binding.searchClearView.visibility =
                    if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                if (searchQuery != trimmed) {
                    searchQuery = trimmed
                    launch { refreshDisplayItems() }
                }
            }
        })
        binding.searchClearView.setOnClickListener {
            binding.searchInput.setText("")
        }
        updateTabAndToolbarVisibility()
        updateRetentionButtonText()
        binding.mergeByDomainButton?.text = context.getString(
            if (mergeByDomain) R.string.connections_cancel_merge else R.string.connections_merge_by_domain
        )
    }

    fun onRetentionButtonClick() {
        val labels = closedLimitOptions.map { retentionLabel(it) }.toTypedArray()
        val currentIndex = closedLimitOptions.indexOf(closedLimit).coerceAtLeast(0)
        MaterialAlertDialogBuilder(context)
            .setSingleChoiceItems(labels, currentIndex) { dialog, which ->
                closedLimit = closedLimitOptions.getOrNull(which) ?: closedLimit
                updateRetentionButtonText()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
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
        lastSnapshot?.let {
            launch {
                refreshDisplayItems()
                withContext(Dispatchers.Main) {
                    binding.recyclerList.scrollToPosition(0)
                }
            }
        }
    }

    private suspend fun showDeviceActionDialog(): DeviceAction {
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { ctx ->
                MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.connections_device_action_title)
                    .setPositiveButton(R.string.connections_disconnect_device) { _, _ ->
                        ctx.resume(DeviceAction.Disconnect)
                    }
                    .setNeutralButton(R.string.connections_disable_device) { _, _ ->
                        ctx.resume(DeviceAction.Disable)
                    }
                    .setNegativeButton(R.string.cancel) { _, _ ->
                        ctx.resume(DeviceAction.Cancel)
                    }
                    .setOnDismissListener {
                        if (!ctx.isCompleted) ctx.resume(DeviceAction.Cancel)
                    }
                    .show()
            }
        }
    }
}
