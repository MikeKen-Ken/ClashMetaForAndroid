package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import androidx.recyclerview.widget.ConcatAdapter
import com.github.kr328.clash.design.adapter.ConnectivityMergeHeaderAdapter
import com.github.kr328.clash.design.adapter.ConnectivityStatsAdapter
import com.github.kr328.clash.design.databinding.DesignConnectivityStatsBinding
import com.github.kr328.clash.design.model.ConnectivityMergeStatus
import com.github.kr328.clash.design.model.ConnectivityScoreRow
import com.github.kr328.clash.design.util.*

class ConnectivityStatsDesign(
    context: Context,
    rows: List<ConnectivityScoreRow>,
    intervalHours: Int,
    lastMergeAt: Long,
) : Design<ConnectivityStatsDesign.Request>(context) {
    sealed class Request {
        data class ClearOne(val name: String) : Request()
        object ClearAll : Request()
        object Sync : Request()
        object ChooseSyncInterval : Request()
    }

    val syncIntervalLabel: String = formatIntervalLabel(intervalHours)

    private val binding = DesignConnectivityStatsBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    private val header = ConnectivityMergeHeaderAdapter(context, lastMergeAt)

    private val adapter = ConnectivityStatsAdapter(context, rows) { row ->
        requests.trySend(Request.ClearOne(row.name))
    }

    init {
        binding.self = this
        binding.activityBarLayout.applyFrom(context)
        binding.mainList.recyclerList.bindAppBarElevation(binding.activityBarLayout)
        binding.mainList.recyclerList.applyLinearAdapter(context, ConcatAdapter(header, adapter))
    }

    fun requestClearAll() {
        requests.trySend(Request.ClearAll)
    }

    fun requestSync() {
        requests.trySend(Request.Sync)
    }

    fun requestChooseSyncInterval() {
        requests.trySend(Request.ChooseSyncInterval)
    }

    fun setSyncIntervalHours(hours: Int) {
        binding.syncIntervalView.text = formatIntervalLabel(hours)
    }

    fun setSyncing(syncing: Boolean) {
        val enabled = !syncing
        val alpha = if (syncing) 0.4f else 1f
        binding.syncView.isEnabled = enabled
        binding.syncView.isClickable = enabled
        binding.syncView.alpha = alpha
        binding.clearAllView.isEnabled = enabled
        binding.clearAllView.isClickable = enabled
        binding.clearAllView.alpha = alpha
    }

    suspend fun replaceRows(rows: List<ConnectivityScoreRow>) {
        adapter.replaceAll(rows)
    }

    fun setLastMergeAt(value: Long) {
        header.setLastMergeAt(value)
    }

    fun setMergeStatus(status: ConnectivityMergeStatus) {
        header.setStatus(status)
    }

    companion object {
        private fun formatIntervalLabel(hours: Int): String =
            if (hours == 168) "7d" else "${hours}h"
    }
}
