package com.github.kr328.clash.design

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import androidx.core.content.getSystemService
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.github.kr328.clash.core.model.LogMessage
import com.github.kr328.clash.design.adapter.LogMessageAdapter
import com.github.kr328.clash.design.databinding.DesignLogcatBinding
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 纯函数日志过滤逻辑（不丢失历史缓存，供 UI 与单元测试复用）。 */
object LogcatFilterHelper {
    fun filter(
        messages: List<LogMessage>,
        query: String,
        level: LogMessage.Level?,
    ): List<LogMessage> {
        val trimmed = query.trim()
        if (trimmed.isEmpty() && level == null) return messages
        return messages.filter { msg ->
            (level == null || msg.level == level) &&
                (trimmed.isEmpty() ||
                    msg.message.contains(trimmed, ignoreCase = true) ||
                    msg.level.name.contains(trimmed, ignoreCase = true))
        }
    }
}

class LogcatDesign(
    context: Context,
    private val streaming: Boolean,
) : Design<LogcatDesign.Request>(context) {
    sealed class Request {
        object Close : Request()
        object Delete : Request()
        object Export : Request()
    }

    private val binding = DesignLogcatBinding
        .inflate(context.layoutInflater, context.root, false)

    /** When true, display order is reversed (oldest-first when streaming; newest-first when file). */
    private var reversedOrder = false

    /** 完整历史快照，过滤时不丢弃原始日志。 */
    private var allMessages: List<LogMessage> = emptyList()
    private var searchQuery: String = ""
    private var selectedLevel: LogMessage.Level? = null
    private var searchDebounceJob: Job? = null
    private var filterJob: Job? = null

    private val adapter = LogMessageAdapter(context, this) {
        launch {
            val data = ClipData.newPlainText("log_message", it.message)

            context.getSystemService<ClipboardManager>()?.setPrimaryClip(data)

            showToast(R.string.copied, ToastDuration.Short)
        }
    }

    private val isFiltering: Boolean
        get() = searchQuery.isNotEmpty() || selectedLevel != null

    suspend fun patchMessages(messages: List<LogMessage>, removed: Int, appended: Int) {
        withContext(Dispatchers.Main) {
            allMessages = messages
            val recycler = binding.recyclerList
            val mgr = recycler.layoutManager as? LinearLayoutManager
            val followNewest = streaming && mgr != null && mgr.isFollowingNewest(adapter.itemCount.coerceAtLeast(0))

            if (!isFiltering) {
                val oldSize = adapter.messages.size
                adapter.messages = messages

                val remaining = oldSize - removed
                if (removed > oldSize || remaining < 0 || remaining + appended != messages.size || (oldSize > 0 && removed >= oldSize)) {
                    adapter.notifyDataSetChanged()
                } else {
                    if (removed > 0) {
                        adapter.notifyItemRangeRemoved(0, removed)
                    }
                    if (appended > 0) {
                        adapter.notifyItemRangeInserted(remaining.coerceAtLeast(0), appended)
                    }
                }

                binding.logEmptyView.visibility = View.GONE
                if (followNewest) {
                    mgr.scrollToNewestEnd(messages.size)
                }
            } else {
                val filtered = withContext(Dispatchers.Default) {
                    LogcatFilterHelper.filter(messages, searchQuery, selectedLevel)
                }
                if (allMessages === messages && isFiltering) {
                    adapter.messages = filtered
                    adapter.notifyDataSetChanged()
                    binding.logEmptyView.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
                    if (followNewest && filtered.isNotEmpty()) {
                        mgr?.scrollToNewestEnd(filtered.size)
                    }
                }
            }
        }
    }

    private fun reapplyFilter() {
        filterJob?.cancel()
        val snapshot = allMessages
        val query = searchQuery
        val level = selectedLevel
        filterJob = launch(Dispatchers.Main) {
            val filtered = withContext(Dispatchers.Default) {
                LogcatFilterHelper.filter(snapshot, query, level)
            }
            if (query != searchQuery || level != selectedLevel) return@launch
            adapter.patchDataSet(adapter::messages, filtered) {
                "${it.time.time}:${it.level.name}:${it.message}"
            }
            binding.logEmptyView.visibility =
                if ((query.isNotEmpty() || level != null) && filtered.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    override val root: View
        get() = binding.root

    init {
        binding.self = this
        binding.streaming = streaming

        binding.activityBarLayout.applyFrom(context)

        binding.recyclerList.bindAppBarElevation(binding.activityBarLayout)
        (binding.recyclerList.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false

        binding.recyclerList.layoutManager = LinearLayoutManager(context).apply {
            applySortOrder()
        }
        binding.recyclerList.adapter = adapter

        binding.deleteView.setOnClickListener { requests.trySend(Request.Delete) }
        binding.exportView.setOnClickListener { requests.trySend(Request.Export) }
        binding.sortOrderView.setOnClickListener { toggleSortOrder() }
        binding.closeView.setOnClickListener { requests.trySend(Request.Close) }

        binding.logSearchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val trimmed = s?.toString()?.trim().orEmpty()
                binding.logSearchClearView.visibility =
                    if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                searchDebounceJob?.cancel()
                if (trimmed.isEmpty()) {
                    if (searchQuery.isNotEmpty()) {
                        searchQuery = ""
                        reapplyFilter()
                    }
                } else {
                    searchDebounceJob = launch(Dispatchers.Main) {
                        delay(160L)
                        if (searchQuery != trimmed) {
                            searchQuery = trimmed
                            reapplyFilter()
                        }
                    }
                }
            }
        })
        binding.logSearchClearView.setOnClickListener {
            binding.logSearchInput.setText("")
        }
        binding.logLevelChipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val nextLevel = when (checkedIds.firstOrNull()) {
                R.id.log_level_error -> LogMessage.Level.Error
                R.id.log_level_warn -> LogMessage.Level.Warning
                R.id.log_level_info -> LogMessage.Level.Info
                R.id.log_level_debug -> LogMessage.Level.Debug
                else -> null
            }
            if (selectedLevel != nextLevel) {
                selectedLevel = nextLevel
                reapplyFilter()
            }
        }
    }

    private fun toggleSortOrder() {
        val recycler = binding.recyclerList
        val mgr = recycler.layoutManager as? LinearLayoutManager ?: return
        val count = adapter.itemCount
        val scrollTarget = when {
            mgr.isFollowingNewest(count) -> ScrollTarget.OLDEST
            mgr.isFollowingOldest(count) -> ScrollTarget.NEWEST
            else -> {
                val first = mgr.findFirstVisibleItemPosition()
                if (first == RecyclerView.NO_POSITION) ScrollTarget.NEWEST
                else ScrollTarget.Mirrored((count - 1 - first).coerceIn(0, (count - 1).coerceAtLeast(0)))
            }
        }

        reversedOrder = !reversedOrder
        mgr.applySortOrder()

        if (count > 0) {
            recycler.post {
                val updated = recycler.layoutManager as? LinearLayoutManager ?: return@post
                when (scrollTarget) {
                    ScrollTarget.NEWEST -> updated.scrollToNewestEnd(count)
                    ScrollTarget.OLDEST -> updated.scrollToOldestEnd()
                    is ScrollTarget.Mirrored -> updated.scrollToPositionWithOffset(scrollTarget.position, 0)
                }
            }
        }
    }

    private fun LinearLayoutManager.applySortOrder() {
        reverseLayout = streaming != reversedOrder
        stackFromEnd = reverseLayout
    }

    /** 是否贴在「最新一条」所在端（随 reverseLayout 变化）。 */
    private fun LinearLayoutManager.isFollowingNewest(itemCount: Int): Boolean {
        if (itemCount <= 0) return true
        return if (reverseLayout) {
            findFirstVisibleItemPosition() >= itemCount - 1
        } else {
            findLastVisibleItemPosition() >= itemCount - 1
        }
    }

    /** 是否贴在「最旧一条」所在端。 */
    private fun LinearLayoutManager.isFollowingOldest(itemCount: Int): Boolean {
        if (itemCount <= 0) return false
        return if (reverseLayout) {
            findLastVisibleItemPosition() <= 0
        } else {
            findFirstVisibleItemPosition() <= 0
        }
    }

    private fun LinearLayoutManager.scrollToNewestEnd(itemCount: Int) {
        if (itemCount <= 0) return
        scrollToPositionWithOffset(itemCount - 1, 0)
    }

    private fun LinearLayoutManager.scrollToOldestEnd() {
        scrollToPositionWithOffset(0, 0)
    }

    private sealed class ScrollTarget {
        data object NEWEST : ScrollTarget()
        data object OLDEST : ScrollTarget()
        data class Mirrored(val position: Int) : ScrollTarget()
    }
}
