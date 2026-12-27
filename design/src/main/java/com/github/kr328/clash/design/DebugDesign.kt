package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import com.github.kr328.clash.common.log.DebugLog
import com.github.kr328.clash.design.adapter.DebugEntryAdapter
import com.github.kr328.clash.design.databinding.DesignDebugBinding
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.patchDataSet
import com.github.kr328.clash.design.util.root

class DebugDesign(context: Context) : Design<DebugDesign.Request>(context) {

    sealed class Request {
        object Clear : Request()
        object Copy : Request()
    }

    private val binding = DesignDebugBinding
        .inflate(context.layoutInflater, context.root, false)

    private val adapter = DebugEntryAdapter()

    override val root: View
        get() = binding.root

    init {
        binding.self = this
        binding.activityBarLayout.applyFrom(context)
        binding.recyclerList.layoutManager = LinearLayoutManager(context)
        (binding.recyclerList.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.recyclerList.adapter = adapter
    }

    suspend fun patchEntries(entries: List<DebugLog.Entry>) {
        adapter.patchDataSet(adapter::entries, entries) {
            "${it.timeMillis}:${it.level}:${it.tag}:${it.message}"
        }
    }

    fun clearEntries() {
        DebugLog.clear()
        adapter.replaceEntries(emptyList())
    }

    fun requestClear() {
        requests.trySend(Request.Clear)
    }

    fun requestCopy() {
        requests.trySend(Request.Copy)
    }
}
