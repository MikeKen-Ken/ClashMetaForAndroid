package com.github.kr328.clash.design

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.getSystemService
import androidx.databinding.Observable
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.github.kr328.clash.core.model.Proxy
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.design.adapter.ProxyAdapter
import com.github.kr328.clash.design.adapter.ProxyNodeTap
import com.github.kr328.clash.design.adapter.ProxyPageAdapter
import com.github.kr328.clash.design.component.ProxyPageFactory
import com.github.kr328.clash.design.component.ProxyRegionBar
import com.github.kr328.clash.design.component.ProxyToolsDrawer
import com.github.kr328.clash.design.component.ProxyViewConfig
import com.github.kr328.clash.design.databinding.DesignProxyBinding
import com.github.kr328.clash.design.model.ProxyState
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.getPixels
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.resolveThemedColor
import com.github.kr328.clash.design.util.root
import com.google.android.material.tabs.TabLayoutMediator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ProxyDesign(
    context: Context,
    overrideMode: TunnelState.Mode?,
    proxyAdsBlock: Boolean,
    private val groupNames: List<String>,
    private val uiStore: UiStore,
) : Design<ProxyDesign.Request>(context) {

    sealed class Request {
        object ReloadAll : Request()
        object ReLaunch : Request()
        object FlushFakeIpCache : Request()
        object ClearConnectivityStats : Request()

        data class PatchMode(val mode: TunnelState.Mode?) : Request()
        data class PatchAdsBlock(val enabled: Boolean) : Request()
        data class PatchTimeout(val timeoutMs: Int) : Request()
        data class PatchConcurrency(val concurrency: Int) : Request()
        data class PatchAutoDelay(val enabled: Boolean, val intervalMinutes: Int) : Request()
        data class Reload(val index: Int) : Request()
        data class Select(
            val index: Int,
            val name: String,
            val clearManualSelection: Boolean = false,
        ) : Request()
        data class TestPinned(val index: Int, val name: String) : Request()
        data class UrlTest(val index: Int) : Request()
    }

    private val binding = DesignProxyBinding
        .inflate(context.layoutInflater, context.root, false)

    private var config = ProxyViewConfig(context, uiStore.proxyLine).also {
        it.showDetail = uiStore.proxyShowDetail
        it.showScoreBadge = uiStore.proxyBadgeShowScore
    }

    private val adapter: ProxyPageAdapter
        get() = binding.pagesView.adapter!! as ProxyPageAdapter

    private var urlTesting: Boolean
        get() = adapter.states[binding.pagesView.currentItem].urlTesting
        set(value) {
            adapter.states[binding.pagesView.currentItem].urlTesting = value
        }

    private val toolsDrawer = ProxyToolsDrawer(
        binding.modeButton,
        binding.toolsButton,
        uiStore,
        overrideMode,
        proxyAdsBlock,
        onBadgeModeChanged = { showScore ->
            config.showScoreBadge = showScore
            adapter.redrawAllProxies()
        },
        onLineChanged = { line ->
            if (groupNames.isNotEmpty()) adapter.updateProxyLine(line)
            else config.proxyLine = line
        },
        onSortChanged = {
            if (groupNames.isNotEmpty()) requests.trySend(Request.ReloadAll)
        },
    ) { requests.trySend(it) }

    private val regionBar = ProxyRegionBar(
        binding.regionFilterButton,
        context.getString(R.string.proxy_region_all),
    ) { flag ->
        if (uiStore.proxyRegionFilter == flag) return@ProxyRegionBar
        uiStore.proxyRegionFilter = flag
        if (groupNames.isNotEmpty()) adapter.setRegionFilter(flag)
    }

    override val root: View = binding.root

    private val lastRegionGroupNames = mutableMapOf<Int, Set<String>>()
    private var regionBarRefreshJob: Job? = null
    private var searchDebounceJob: Job? = null

    suspend fun updateGroup(
        position: Int,
        proxies: List<Proxy>,
        selectable: Boolean,
        parent: ProxyState,
        links: Map<String, ProxyState>,
        delayTimeoutMs: Int,
    ) {
        adapter.updateAdapter(position, proxies, selectable, parent, links, delayTimeoutMs)
        val newNames = proxies.mapTo(HashSet(proxies.size)) { it.name }

        withContext(Dispatchers.Main) {
            adapter.states[position].urlTesting = false
            binding.tabLayoutView.getTabAt(position)?.text =
                formatGroupName(groupNames[position], parent)
            updateUrlTestButtonStatus()
            if (lastRegionGroupNames[position] != newNames) {
                lastRegionGroupNames[position] = newNames
                scheduleRefreshRegionBar()
            }
        }
    }

    suspend fun requestRedrawVisible() {
        withContext(Dispatchers.Main) {
            adapter.requestRedrawVisible(binding.pagesView.currentItem)
        }
    }

    suspend fun showModeSwitchTips() {
        showNativeToast(R.string.mode_switch_tips, Toast.LENGTH_LONG)
    }

    /** VPN 重启或从主进程恢复后，与 [com.github.kr328.clash.design.store.UiStore.proxyUiMode] 对齐模式按钮，不触发 PatchMode。 */
    suspend fun syncModeToggle(mode: TunnelState.Mode) {
        withContext(Dispatchers.Main) {
            toolsDrawer.syncMode(mode)
        }
    }

    init {
        binding.self = this

        coroutineContext[Job]?.invokeOnCompletion {
            binding.root.post {
                toolsDrawer.dismiss()
                if (binding.pagesView.adapter != null) {
                    adapter.releaseAll()
                }
            }
        }

        applyHideUnavailableButton()
        applyShowDetailButton()

        binding.activityBarLayout.applyFrom(context)

        val fabBaseBottomMargin =
            (binding.scrollToCurrentFab.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin
                ?: context.getPixels(R.dimen.page_bottom_padding)
        val applyFabBottomInset = {
            val lp = binding.scrollToCurrentFab.layoutParams as? ViewGroup.MarginLayoutParams
            if (lp != null) {
                val targetBottom = surface.insets.bottom + fabBaseBottomMargin
                if (lp.bottomMargin != targetBottom) {
                    lp.bottomMargin = targetBottom
                    binding.scrollToCurrentFab.layoutParams = lp
                }
            }
        }
        surface.addOnPropertyChangedCallback(object : Observable.OnPropertyChangedCallback() {
            override fun onPropertyChanged(sender: Observable?, propertyId: Int) {
                if (propertyId == BR.insets) {
                    applyFabBottomInset()
                }
            }
        })
        applyFabBottomInset()
        val headerBg = context.resolveThemedColor(android.R.attr.windowBackground)
        binding.searchBarLayout.setBackgroundColor(headerBg)
        binding.controlsBarLayout.setBackgroundColor(headerBg)
        binding.tabLayoutView.setBackgroundColor(headerBg)
        binding.elevationView.setBackgroundColor(headerBg)

        TooltipCompat.setTooltipText(binding.urlTestView, context.getString(R.string.delay_test))
        TooltipCompat.setTooltipText(binding.searchView, context.getString(R.string.search))

        binding.searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString().orEmpty()
                binding.searchClearView.visibility = if (query.isEmpty()) View.GONE else View.VISIBLE
                searchDebounceJob?.cancel()
                if (groupNames.isEmpty()) return
                if (query.isEmpty()) {
                    adapter.setSearchQuery("")
                } else {
                    searchDebounceJob = launch(Dispatchers.Main) {
                        delay(SEARCH_DEBOUNCE_MS)
                        adapter.setSearchQuery(query)
                    }
                }
            }
        })
        binding.searchClearView.setOnClickListener {
            binding.searchInput.setText("")
        }

        if (groupNames.isEmpty()) {
            binding.emptyView.visibility = View.VISIBLE
            binding.scrollToCurrentFab.visibility = View.GONE
            binding.urlTestView.visibility = View.GONE
            binding.searchView.visibility = View.GONE
            binding.hideUnavailableView.visibility = View.GONE
            binding.showDetailView.visibility = View.GONE
            binding.searchBarLayout.visibility = View.GONE
            binding.controlsBarLayout.visibility = View.GONE
            binding.tabLayoutView.visibility = View.GONE
            binding.elevationView.visibility = View.GONE
            binding.pagesView.visibility = View.GONE
        } else {
            binding.scrollToCurrentFab.visibility = View.VISIBLE
            binding.pagesView.apply {
                adapter = ProxyPageAdapter(
                    surface,
                    config,
                    List(groupNames.size) { index ->
                        ProxyAdapter(config) { name, tap ->
                            val request = when (tap) {
                                ProxyNodeTap.Select -> Request.Select(index, name)
                                ProxyNodeTap.Unpin -> Request.Select(index, name, clearManualSelection = true)
                                ProxyNodeTap.TestPinned -> Request.TestPinned(index, name)
                            }
                            requests.trySend(request)
                        }
                    }
                ) {
                    if (it == currentItem)
                        updateUrlTestButtonStatus()
                }
                this@ProxyDesign.adapter.setHideUnavailable(uiStore.proxyHideUnavailable)
                this@ProxyDesign.adapter.setRegionFilter(uiStore.proxyRegionFilter)

                registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                    override fun onPageScrollStateChanged(state: Int) {
                        updateUrlTestButtonStatus()
                    }

                    override fun onPageSelected(position: Int) {
                        uiStore.proxyLastGroup = groupNames[position]
                    }
                })
            }

            // 节点网格在半透明头部下方滚动，顶部留白取头部实测高度（随字体缩放/控制条变化）
            binding.headerLayout.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
                adapter.listTopInset = bottom - top
            }

            TabLayoutMediator(binding.tabLayoutView, binding.pagesView) { tab, index ->
                tab.text = groupNames[index]
            }.attach()

            val initialPosition = groupNames.indexOf(uiStore.proxyLastGroup)

            if (initialPosition > 0) {
                binding.pagesView.post {
                    binding.pagesView.setCurrentItem(initialPosition, false)
                }
            }
        }
    }

    fun requestUrlTesting() {
        urlTesting = true

        requests.trySend(Request.UrlTest(binding.pagesView.currentItem))

        updateUrlTestButtonStatus()
    }

    fun requestFlushFakeIpCache() {
        requests.trySend(Request.FlushFakeIpCache)
    }

    fun requestClearConnectivityStats() {
        requests.trySend(Request.ClearConnectivityStats)
    }

    fun handleBackPressed(): Boolean {
        if (binding.searchBarLayout.visibility == View.VISIBLE) {
            toggleSearch()
            return true
        }
        return false
    }

    fun toggleSearch() {
        val visible = binding.searchBarLayout.visibility == View.VISIBLE
        if (visible) {
            binding.searchBarLayout.visibility = View.GONE
            binding.searchView.alpha = 0.72f
            binding.searchInput.setText("")
            binding.searchInput.clearFocus()
            context.getSystemService<InputMethodManager>()
                ?.hideSoftInputFromWindow(binding.searchInput.windowToken, 0)
        } else {
            binding.searchBarLayout.visibility = View.VISIBLE
            binding.searchView.alpha = 1f
            binding.searchInput.requestFocus()
            binding.searchInput.post {
                context.getSystemService<InputMethodManager>()
                    ?.showSoftInput(binding.searchInput, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    fun toggleShowDetail() {
        val showDetail = !uiStore.proxyShowDetail
        uiStore.proxyShowDetail = showDetail
        config.showDetail = showDetail
        applyShowDetailButton()
        adapter.redrawAllProxies()
    }

    fun toggleHideUnavailable() {
        val hideUnavailable = !uiStore.proxyHideUnavailable
        uiStore.proxyHideUnavailable = hideUnavailable
        adapter.setHideUnavailable(hideUnavailable)
        applyHideUnavailableButton()
    }

    private fun applyHideUnavailableButton() {
        val hideUnavailable = uiStore.proxyHideUnavailable
        val label = context.getString(
            if (hideUnavailable) R.string.show_unavailable_proxies
            else R.string.hide_unavailable_proxies
        )
        binding.hideUnavailableView.apply {
            isActivated = hideUnavailable
            alpha = if (hideUnavailable) 1f else 0.55f
            contentDescription = label
            TooltipCompat.setTooltipText(this, label)
        }
    }

    suspend fun showFlushFakeIpDone() {
        showNativeToast(R.string.flush_fake_ip_done, Toast.LENGTH_SHORT)
    }

    fun onScrollToCurrentClick() {
        val position = binding.pagesView.currentItem
        val proxyAdapter = adapter.getProxyAdapter(position)
        val currentNow = proxyAdapter.states.firstOrNull()?.currentGroupNow
        if (currentNow == null) {
            Toast.makeText(context, R.string.proxy_current_node_hidden, Toast.LENGTH_SHORT).show()
            return
        }
        val index = proxyAdapter.states.indexOfFirst { it.proxy.name == currentNow }
        if (index < 0) {
            Toast.makeText(context, R.string.proxy_current_node_hidden, Toast.LENGTH_SHORT).show()
            return
        }
        val innerRv = binding.pagesView.getChildAt(0) as? RecyclerView ?: return
        val pageHolder = innerRv.findViewHolderForAdapterPosition(position) as? ProxyPageFactory.Holder ?: return
        pageHolder.recyclerView.smoothScrollToPosition(index)
    }

    private fun applyShowDetailButton() {
        val showDetail = uiStore.proxyShowDetail
        val label = context.getString(
            if (showDetail) R.string.hide_proxy_detail
            else R.string.show_proxy_detail
        )
        binding.showDetailView.apply {
            setImageResource(
                if (showDetail) R.drawable.ic_baseline_visibility
                else R.drawable.ic_baseline_hide
            )
            alpha = if (showDetail) 1f else 0.55f
            contentDescription = label
            TooltipCompat.setTooltipText(this, label)
        }
    }

    private fun updateUrlTestButtonStatus() {
        if (urlTesting) {
            binding.urlTestView.visibility = View.GONE
            binding.urlTestProgressView.visibility = View.VISIBLE
        } else {
            binding.urlTestView.visibility = View.VISIBLE
            binding.urlTestProgressView.visibility = View.GONE
        }
    }

    private fun scheduleRefreshRegionBar() {
        regionBarRefreshJob?.cancel()
        regionBarRefreshJob = launch(Dispatchers.Main) {
            delay(REGION_BAR_REFRESH_DEBOUNCE_MS)
            refreshRegionBar()
        }
    }

    private fun refreshRegionBar() {
        val regions = adapter.availableRegions()
        val selected = uiStore.proxyRegionFilter
        if (
            selected.isNotEmpty() &&
            adapter.allGroupsLoaded() &&
            regions.none { it.flag == selected }
        ) {
            uiStore.proxyRegionFilter = ""
            adapter.setRegionFilter("")
            regionBar.render(regions, "")
            return
        }
        regionBar.render(regions, selected)
    }

    private fun formatGroupName(name: String, state: ProxyState): String {
        return if (state.maxConnectTimes > 0) {
            "$name (${state.connectTimes}/${state.maxConnectTimes})"
        } else {
            name
        }
    }

    private companion object {
        const val REGION_BAR_REFRESH_DEBOUNCE_MS = 150L
        const val SEARCH_DEBOUNCE_MS = 160L
    }
}
