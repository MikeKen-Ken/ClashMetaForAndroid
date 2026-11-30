package com.github.kr328.clash.design.adapter

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.design.component.ProxyRegion
import com.github.kr328.clash.design.component.ProxyView
import com.github.kr328.clash.design.component.ProxyViewConfig
import com.github.kr328.clash.design.component.ProxyViewState
import com.github.kr328.clash.design.component.isAlwaysAvailable
import com.github.kr328.clash.design.component.isProxyDelayWithinGroupTimeout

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
    private var pendingTapName: String? = null
    private var pendingTapAt = 0L
    private val confirmTap = Runnable {
        val name = pendingTapName ?: return@Runnable
        pendingTapName = null
        clicked(name, ProxyNodeTap.TestPinned)
    }

    var selectable: Boolean = false
    var states: List<ProxyViewState> = emptyList()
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
        if (states.isNotEmpty()) notifyItemRangeChanged(0, states.size)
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

    private fun updateVisibleStates() {
        var visibleStates = allStates
        if (regionFilter.isNotEmpty()) {
            // 地区筛选只约束可探测的叶子节点；组本身没有地区，不能被地区筛选掉
            visibleStates = visibleStates.filter {
                it.proxy.isAlwaysAvailable() ||
                    ProxyRegion.resolve(it.proxy.name) == regionFilter
            }
        }
        if (searchQuery.isNotEmpty()) {
            visibleStates = visibleStates.filter {
                it.proxy.name.contains(searchQuery, ignoreCase = true) ||
                    it.proxy.title.contains(searchQuery, ignoreCase = true) ||
                    it.proxy.subtitle.contains(searchQuery, ignoreCase = true)
            }
        }
        if (hideUnavailable) {
            visibleStates = visibleStates.filter {
                // 嵌套组与内置出站没有可探测的延迟，永远不会超时，不能按 delay 隐藏
                it.proxy.isAlwaysAvailable() ||
                    it.currentGroupNow == it.proxy.name ||
                    isProxyDelayWithinGroupTimeout(it.proxy.delay, delayTimeoutMs)
            }
        }

        val old = states
        states = visibleStates
        if (old.size != visibleStates.size || old.zip(visibleStates).any { it.first !== it.second }) {
            notifyDataSetChanged()
        } else if (visibleStates.isNotEmpty()) {
            notifyItemRangeChanged(0, visibleStates.size)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        return Holder(ProxyView(config.context, config))
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val current = states[position]

        holder.view.apply {
            state = current

            val isSelector = selectable
            isFocusable = isSelector
            isClickable = isSelector
            setOnTouchListener(null)
            setOnClickListener {
                if (!isSelector) return@setOnClickListener
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                // Read the pin at click time. The row is often drawn as pinned
                // before the list rebinds, and the old listener would select again.
                dispatchTap(current.isManualSelection, current.proxy.name)
            }

            current.update(true)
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
        const val DOUBLE_TAP_MS = 500L
    }
}
