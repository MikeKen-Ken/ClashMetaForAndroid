package com.github.kr328.clash.design.adapter

import android.content.Context
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.databinding.AdapterConnectivityStatsBinding
import com.github.kr328.clash.design.model.ConnectivityScoreRow
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.patchDataSet
import kotlin.math.abs
import kotlin.math.roundToInt

class ConnectivityStatsAdapter(
    private val context: Context,
    private var rows: List<ConnectivityScoreRow>,
    private val requestClear: (ConnectivityScoreRow) -> Unit,
) : RecyclerView.Adapter<ConnectivityStatsAdapter.Holder>() {

    class Holder(val binding: AdapterConnectivityStatsBinding) : RecyclerView.ViewHolder(binding.root)

    suspend fun replaceAll(newRows: List<ConnectivityScoreRow>) {
        patchDataSet(::rows, newRows, id = ConnectivityScoreRow::name)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        return Holder(
            AdapterConnectivityStatsBinding.inflate(context.layoutInflater, parent, false),
        )
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val row = rows[position]
        holder.binding.row = row
        holder.binding.subtitle = formatSubtitle(context, row)
        holder.binding.clearEnabled = row.hasStats
        holder.binding.clearView.alpha = if (row.hasStats) 1f else 0.3f
        holder.binding.clear = android.view.View.OnClickListener {
            if (row.hasStats) {
                requestClear(row)
            }
        }
        holder.binding.executePendingBindings()
    }

    override fun getItemCount(): Int = rows.size

    companion object {
        fun formatSubtitle(context: Context, row: ConnectivityScoreRow): String {
            if (!row.hasStats) return context.getString(R.string.connectivity_stats_no_stats)
            val success = formatCount(row.weightedSuccess)
            val failure = formatCount(row.weightedFailure)
            val delay = if (row.effectiveAvgDelayMs.isFinite()) {
                "${row.effectiveAvgDelayMs.roundToInt()}ms"
            } else {
                "—"
            }
            val base = context.getString(
                R.string.connectivity_stats_subtitle,
                row.score,
                success,
                failure,
                delay,
            )
            if (!row.costFactor.isFinite() || abs(row.costFactor - 1.0) < 0.01) {
                return base
            }
            val roundedCost = (row.costFactor * 100.0).roundToInt() / 100.0
            val costText = if (roundedCost % 1.0 == 0.0) {
                "${roundedCost.toInt()}x"
            } else {
                "${roundedCost}x"
            }
            return base + context.getString(R.string.connectivity_stats_cost_suffix, costText)
        }

        private fun formatCount(n: Double): String {
            if (!n.isFinite() || n <= 0) return "0"
            return if (n >= 10) "%.0f".format(n) else "%.1f".format(n)
        }
    }
}
