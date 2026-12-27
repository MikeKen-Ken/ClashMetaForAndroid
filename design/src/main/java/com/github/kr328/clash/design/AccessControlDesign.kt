package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.core.content.getSystemService
import androidx.core.widget.addTextChangedListener
import com.github.kr328.clash.design.adapter.AppAdapter
import com.github.kr328.clash.design.component.AccessControlMenu
import com.github.kr328.clash.design.databinding.DesignAccessControlBinding
import com.github.kr328.clash.design.model.AppInfo
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.applyLinearAdapter
import com.github.kr328.clash.design.util.bindAppBarElevation
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.patchDataSet
import com.github.kr328.clash.design.util.root
import com.github.kr328.clash.service.model.AccessControlMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AccessControlDesign(
    context: Context,
    private val uiStore: UiStore,
    private val selected: MutableSet<String>,
    initialMode: AccessControlMode = AccessControlMode.AcceptAll,
) : Design<AccessControlDesign.Request>(context) {
    sealed class Request {
        object ReloadApps : Request()
        object SelectAll : Request()
        object SelectNone : Request()
        object SelectInvert : Request()
        object Import : Request()
        object Export : Request()
        data class UpdateMode(val mode: AccessControlMode) : Request()
    }

    private val binding = DesignAccessControlBinding
        .inflate(context.layoutInflater, context.root, false)

    private val adapter = AppAdapter(context, selected, this) {
        updateSelectedCount()
        if (selectedOnly) {
            scheduleFilter()
        }
    }

    private val menu: AccessControlMenu by lazy {
        AccessControlMenu(context, binding.menuView, uiStore, requests)
    }

    private var allApps: List<AppInfo> = emptyList()
    private var selectedOnly: Boolean = false
    private var searchQuery: String = ""
    private var filterJob: Job? = null
    private var suppressModeListener: Boolean = false

    val apps: List<AppInfo>
        get() = allApps

    override val root: View
        get() = binding.root

    suspend fun setLoading(loading: Boolean) {
        withContext(Dispatchers.Main) {
            binding.loadingView.visibility = if (loading) View.VISIBLE else View.GONE
            if (loading) {
                binding.emptyView.visibility = View.GONE
            }
        }
    }

    suspend fun patchApps(apps: List<AppInfo>) {
        allApps = apps
        applyFilterNow()
    }

    suspend fun rebindAll() {
        withContext(Dispatchers.Main) {
            updateSelectedCount()
            if (selectedOnly) {
                applyFilterNow()
            } else {
                adapter.rebindAll()
            }
        }
    }

    fun updateSelectedCount() {
        binding.selectedCountView.text =
            context.getString(R.string.access_control_selected_count, selected.size)
    }

    private fun scheduleFilter() {
        filterJob?.cancel()
        filterJob = launch(Dispatchers.Main) {
            delay(FILTER_DEBOUNCE_MS)
            applyFilterNow()
        }
    }

    private suspend fun applyFilterNow() {
        val source = allApps
        val query = searchQuery
        val onlySelected = selectedOnly
        val selectedSnap = selected.toHashSet()
        val filtered = withContext(Dispatchers.Default) {
            source.filter { app ->
                (!onlySelected || app.packageName in selectedSnap) &&
                    (query.isEmpty() ||
                        app.label.contains(query, ignoreCase = true) ||
                        app.packageName.contains(query, ignoreCase = true))
            }
        }
        withContext(Dispatchers.Main) {
            adapter.patchDataSet(adapter::apps, filtered, false, AppInfo::packageName)
            binding.loadingView.visibility = View.GONE
            binding.emptyView.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
            updateSelectedCount()
        }
    }

    init {
        binding.self = this

        binding.activityBarLayout.applyFrom(context)

        binding.mainList.recyclerList.also {
            it.bindAppBarElevation(binding.activityBarLayout)
            it.applyLinearAdapter(context, adapter)
            it.clipToPadding = false
        }

        binding.headerLayout.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val headerHeight = bottom - top
            val rv = binding.mainList.recyclerList
            if (rv.paddingTop != headerHeight) {
                rv.setPaddingRelative(
                    rv.paddingStart,
                    headerHeight,
                    rv.paddingEnd,
                    rv.paddingBottom,
                )
            }
        }

        suppressModeListener = true
        binding.modeToggleGroup.check(
            when (initialMode) {
                AccessControlMode.AcceptSelected -> R.id.mode_allow_btn
                AccessControlMode.DenySelected -> R.id.mode_deny_btn
                AccessControlMode.AcceptAll -> R.id.mode_all_btn
            }
        )
        suppressModeListener = false

        binding.modeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressModeListener || !isChecked) return@addOnButtonCheckedListener
            val nextMode = when (checkedId) {
                R.id.mode_allow_btn -> AccessControlMode.AcceptSelected
                R.id.mode_deny_btn -> AccessControlMode.DenySelected
                R.id.mode_all_btn -> AccessControlMode.AcceptAll
                else -> return@addOnButtonCheckedListener
            }
            requests.trySend(Request.UpdateMode(nextMode))
        }

        binding.filterSelectedOnlyBtn.isChecked = false
        binding.filterSelectedOnlyBtn.addOnCheckedChangeListener { _, isChecked ->
            selectedOnly = isChecked
            scheduleFilter()
        }

        binding.filterSystemAppsBtn.isChecked = uiStore.accessControlSystemApp
        binding.filterSystemAppsBtn.addOnCheckedChangeListener { _, isChecked ->
            if (uiStore.accessControlSystemApp != isChecked) {
                uiStore.accessControlSystemApp = isChecked
                requests.trySend(Request.ReloadApps)
            }
        }

        binding.searchInput.addTextChangedListener { editable ->
            val query = editable?.toString().orEmpty().trim()
            binding.searchClearView.visibility = if (query.isEmpty()) View.GONE else View.VISIBLE
            if (searchQuery != query) {
                searchQuery = query
                scheduleFilter()
            }
        }

        binding.searchClearView.setOnClickListener {
            binding.searchInput.setText("")
        }

        binding.menuView.setOnClickListener {
            menu.show()
        }

        binding.searchView.setOnClickListener {
            binding.searchInput.requestFocus()
            binding.searchInput.post {
                context.getSystemService<InputMethodManager>()
                    ?.showSoftInput(binding.searchInput, InputMethodManager.SHOW_IMPLICIT)
            }
        }

        updateSelectedCount()
    }

    private companion object {
        const val FILTER_DEBOUNCE_MS = 120L
    }
}