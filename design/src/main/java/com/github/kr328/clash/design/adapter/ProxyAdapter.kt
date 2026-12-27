package com.github.kr328.clash.design.adapter

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.design.component.ProxyRegion
import com.github.kr328.clash.design.component.ProxyView
import com.github.kr328.clash.design.component.ProxyViewConfig
import com.github.kr328.clash.design.component.ProxyViewState
import com.github.kr328.clash.design.component.isAlwaysAvailable
import com.github.kr328.clash.design.component.isProxyDelayWithinGroupTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ProxyNodeTap {
    Select,
    TestPinned,
    Unpin,
}

class ProxyAdapter(
    private val config: ProxyViewConfig,
    private val clicked: (String, ProxyNodeTap) -> Unit,
) : RecyclerView.Adapter<ProxyAdapter.Holder>() {
    class Holder(val view: ProxyView) : RecyclerView.ViewHolder(view)

    private val tapHandler = Handler(Looper.getMainLooper())
    private val diffScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var diffVersion = 0L
    private var pendingTapName: String? = null
    private var pendingTapAt = 0L
    private val confirmTap = Runnable {
        val name = pendingTapName ?: return@Runnable
        pendingTapName = null
        clicked(name, ProxyNodeTap.TestPinned)
    }

    private data class RowSnapshot(
        val name: String,
        val isGroup: Boolean,
        val title: String,
        val subtitle: String,
        val delay: Int,
        val effectiveDelay: Int,
        val effectiveScore: Int,
        val parentNow: String,
        val parentNowIsManual: Boolean,
        val linkNow: String?,
        val selectable: Boolean,
        val showDetail: Boolean,
        val showScoreBadge: Boolean,
    )

    var selectable: Boolean = false
    var states: List<ProxyViewState> = emptyList()
    private var visibleSnapshots: List<RowSnapshot> = emptyList()
    private var allStates: List<ProxyViewState> = emptyList()
    private var hideUnavailable: Boolean = false
    private var regionFilter: String = ""
    private var searchQuery: String = ""
    private var delayTimeoutMs: Int = 5000

    /** Stores the group timeout without redrawing. Call before [updateStates]. */
    fun bindDelayTimeout(timeoutMs: Int) {
        delayTimeoutMs = if (timeoutMs > 0) timeoutMs else 5000
    }

    fun proxyNames(): List<String> = allStates.map { it.proxy.name }

    /** Stores the filter without redrawing. Call before [updateStates]. */
    fun bindRegionFilter(flag: String) {
        regionFilter = flag
    }

    /** Stores the node search query without redrawing. Call before [updateStates]. */
    fun bindSearchQuery(query: String) {
        searchQuery = query.trim()
    }

    fun snapshotStatesByName(): Map<String, ProxyViewState> {
        if (allStates.isEmpty()) return emptyMap()
        return allStates.associateBy { it.proxy.name }
    }

    fun updateStates(states: List<ProxyViewState>) {
        allStates = states
        updateVisibleStates()
    }

    fun redraw() {
        diffVersion++
        if (states.isNotEmpty()) {
            visibleSnapshots = states.map(::snapshotOf)
            notifyItemRangeChanged(0, states.size, PAYLOAD_STATE)
        }
    }

    fun setHideUnavailable(enabled: Boolean) {
        if (hideUnavailable == enabled) return

        hideUnavailable = enabled
        updateVisibleStates()
    }

    fun setRegionFilter(flag: String) {
        if (regionFilter == flag) return

        bindRegionFilter(flag)
        updateVisibleStates()
    }

    fun setSearchQuery(query: String) {
        val trimmed = query.trim()
        if (searchQuery == trimmed) return

        searchQuery = trimmed
        updateVisibleStates()
    }

    private data class CandidateRow(
        val state: ProxyViewState,
        val snapshot: RowSnapshot,
        val alwaysAvailable: Boolean,
    )

    private fun filterVisibleRows(
        source: List<CandidateRow>,
        region: String,
        query: String,
        hideDead: Boolean,
        timeoutMs: Int,
    ): List<CandidateRow> {
        var visible = source
        if (region.isNotEmpty()) {
            // 地区筛选只约束可探测的叶子节点；组本身没有地区，不能被地区筛选掉
            visible = visible.filter {
                it.alwaysAvailable ||
                    ProxyRegion.resolve(it.snapshot.name) == region
            }
        }
        if (query.isNotEmpty()) {
            visible = visible.filter {
                it.snapshot.name.contains(query, ignoreCase = true) ||
                    it.snapshot.title.contains(query, ignoreCase = true) ||
                    it.snapshot.subtitle.contains(query, ignoreCase = true)
            }
        }
        if (hideDead) {
            visible = visible.filter {
                // 嵌套组与内置出站没有可探测的延迟，永远不会超时，不能按 delay 隐藏
                it.alwaysAvailable ||
                    it.snapshot.parentNow == it.snapshot.name ||
                    isProxyDelayWithinGroupTimeout(it.snapshot.delay, timeoutMs)
            }
        }
        return visible
    }

    private fun snapshotOf(
        state: ProxyViewState,
        isSelectable: Boolean = selectable,
        showDetail: Boolean = config.showDetail,
        showScoreBadge: Boolean = config.showScoreBadge,
    ): RowSnapshot = RowSnapshot(
        name = state.proxy.name,
        isGroup = state.proxy.type.group,
        title = state.proxy.title,
        subtitle = state.proxy.subtitle,
        delay = state.proxy.delay,
        effectiveDelay = state.proxy.effectiveDelay,
        effectiveScore = state.proxy.effectiveScore,
        parentNow = state.currentGroupNow,
        parentNowIsManual = state.isParentManual,
        linkNow = state.linkNowValue,
        selectable = isSelectable,
        showDetail = showDetail,
        showScoreBadge = showScoreBadge,
    )

    private fun computeDiff(
        oldSnapshots: List<RowSnapshot>,
        newSnapshots: List<RowSnapshot>,
    ): DiffUtil.DiffResult = DiffUtil.calculateDiff(
        object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldSnapshots.size
            override fun getNewListSize(): Int = newSnapshots.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldSnapshots[oldItemPosition].name == newSnapshots[newItemPosition].name
            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldSnapshots[oldItemPosition] == newSnapshots[newItemPosition]
            override fun getChangePayload(oldItemPosition: Int, newItemPosition: Int): Any =
                PAYLOAD_STATE
        },
        newSnapshots.size <= DIFF_DETECT_MOVES_LIMIT,
    )

    private fun applyVisibleResult(
        oldStates: List<ProxyViewState>,
        newStates: List<ProxyViewState>,
        newSnapshots: List<RowSnapshot>,
        diff: DiffUtil.DiffResult?,
    ) {
        states = newStates
        visibleSnapshots = newSnapshots
        if (oldStates.isEmpty() && newStates.isNotEmpty()) {
            notifyItemRangeInserted(0, newStates.size)
        } else if (newStates.isEmpty() && oldStates.isNotEmpty()) {
            notifyItemRangeRemoved(0, oldStates.size)
        } else if (diff != null) {
            diff.dispatchUpdatesTo(this)
        }
    }

    private fun updateVisibleStates() {
        val version = ++diffVersion
        val sourceSnap = allStates
        val oldStatesSnap = states
        val oldSnapshotsSnap = visibleSnapshots
        val regionSnap = regionFilter
        val querySnap = searchQuery
        val hideSnap = hideUnavailable
        val timeoutSnap = delayTimeoutMs
        val selectableSnap = selectable
        val showDetailSnap = config.showDetail
        val showScoreBadgeSnap = config.showScoreBadge

        // 在主线程一次性拍取不可变快照，避免后台 Dispatchers.Default 读取可变的 ProxyViewState 字段。
        val candidates = sourceSnap.map {
            CandidateRow(
                state = it,
                snapshot = snapshotOf(it, selectableSnap, showDetailSnap, showScoreBadgeSnap),
                alwaysAvailable = it.proxy.isAlwaysAvailable(),
            )
        }

        // 空列表或小列表（<= 64）直接在主线程同步更新，避免首帧闪烁与额外协程切换。
        if (sourceSnap.size <= ASYNC_DIFF_THRESHOLD && oldStatesSnap.size <= ASYNC_DIFF_THRESHOLD) {
            val filtered = filterVisibleRows(candidates, regionSnap, querySnap, hideSnap, timeoutSnap)
            val visibleStates = filtered.map { it.state }
            val newSnapshots = filtered.map { it.snapshot }
            val diff = if (oldStatesSnap.isNotEmpty() && visibleStates.isNotEmpty()) {
                computeDiff(oldSnapshotsSnap, newSnapshots)
            } else {
                null
            }
            applyVisibleResult(oldStatesSnap, visibleStates, newSnapshots, diff)
            return
        }

        diffScope.launch {
            val (visibleStates, newSnapshots, diff) = withContext(Dispatchers.Default) {
                val filtered = filterVisibleRows(candidates, regionSnap, querySnap, hideSnap, timeoutSnap)
                val nextStates = filtered.map { it.state }
                val snapshots = filtered.map { it.snapshot }
                val result = if (oldStatesSnap.isNotEmpty() && nextStates.isNotEmpty()) {
                    computeDiff(oldSnapshotsSnap, snapshots)
                } else {
                    null
                }
                Triple(nextStates, snapshots, result)
            }
            if (version != diffVersion) return@launch
            applyVisibleResult(oldStatesSnap, visibleStates, newSnapshots, diff)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = ProxyView(config.context, config)
        view.setOnClickListener {
            if (!this@ProxyAdapter.selectable) return@setOnClickListener
            val bound = view.state ?: return@setOnClickListener
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            // Read the pin at click time. The row is often drawn as pinned
            // before the list rebinds, and the old listener would select again.
            dispatchTap(bound.isManualSelection, bound.proxy.name)
        }
        return Holder(view)
    }

    fun release() {
        diffVersion++
        diffScope.cancel()
        tapHandler.removeCallbacksAndMessages(null)
        pendingTapName = null
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        tapHandler.removeCallbacks(confirmTap)
        pendingTapName = null
        super.onDetachedFromRecyclerView(recyclerView)
    }

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty()) {
            val current = states[position]
            val view = holder.view
            if (view.state === current) {
                val isSelector = selectable
                view.isFocusable = isSelector
                view.isClickable = isSelector
                current.update(true)
                view.updateContentDescription()
                view.invalidate()
                return
            }
        }
        onBindViewHolder(holder, position)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val current = states[position]

        holder.view.apply {
            state = current

            val isSelector = selectable
            isFocusable = isSelector
            isClickable = isSelector
            setOnTouchListener(null)

            current.update(true)
            updateContentDescription()
            invalidate()
        }
    }

    override fun getItemCount(): Int {
        return states.size
    }

    private fun dispatchTap(manual: Boolean, name: String) {
        val now = SystemClock.uptimeMillis()
        val secondTap = pendingTapName == name && now - pendingTapAt <= DOUBLE_TAP_MS
        tapHandler.removeCallbacks(confirmTap)
        if (secondTap) {
            pendingTapName = null
            clicked(name, ProxyNodeTap.Unpin)
            return
        }
        pendingTapName = name
        pendingTapAt = now
        if (manual) {
            tapHandler.postDelayed(confirmTap, DOUBLE_TAP_MS)
        } else {
            clicked(name, ProxyNodeTap.Select)
        }
    }

    private companion object {
        const val ASYNC_DIFF_THRESHOLD = 64
        const val DIFF_DETECT_MOVES_LIMIT = 500
        val DOUBLE_TAP_MS: Long by lazy { ViewConfiguration.getDoubleTapTimeout().toLong() }
        val PAYLOAD_STATE = Any()
    }
}
