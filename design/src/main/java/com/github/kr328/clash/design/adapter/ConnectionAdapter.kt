package com.github.kr328.clash.design.adapter

import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.core.model.Connection
import com.github.kr328.clash.design.databinding.AdapterConnectionItemBinding
import com.github.kr328.clash.design.util.AppIconCache
import com.github.kr328.clash.design.util.layoutInflater
import kotlinx.coroutines.CoroutineScope

class ConnectionAdapter(
    private val context: Context,
    private val scope: CoroutineScope? = null,
    private val onClose: (Connection) -> Unit,
    private val onClick: ((ConnectionDisplayItem) -> Unit)? = null,
    private val onCopy: ((String) -> Unit)? = null,
    private val onAddTemporaryRule: ((Connection) -> Unit)? = null,
) : RecyclerView.Adapter<ConnectionAdapter.Holder>() {
    companion object {
        val PAYLOAD_TRAFFIC = Any()
    }

    class Holder(val binding: AdapterConnectionItemBinding) : RecyclerView.ViewHolder(binding.root) {
        var item: ConnectionDisplayItem? = null
    }

    var displayItems: List<ConnectionDisplayItem> = emptyList()

    init {
        setHasStableIds(true)
    }

    private fun stableIdHash64(id: String): Long {
        var h = -0x340d631b7bdddcdbL // FNV-1a 64-bit offset basis
        for (i in id.indices) {
            h = (h xor id[i].code.toLong()) * 0x100000001b3L
        }
        return h
    }

    override fun getItemId(position: Int): Long = stableIdHash64(displayItems[position].connection.id)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        return Holder(
            AdapterConnectionItemBinding.inflate(context.layoutInflater, parent, false)
        ).also { holder ->
            holder.binding.closeView.setOnClickListener { holder.item?.let { onClose(it.connection) } }
            holder.binding.temporaryRuleView.setOnClickListener {
                holder.item?.let { onAddTemporaryRule?.invoke(it.connection) }
            }
            holder.binding.root.setOnClickListener {
                holder.item?.let { onClick?.invoke(it) }
            }
            holder.binding.root.setOnLongClickListener {
                holder.item?.let { onCopy?.invoke(formatCopyText(it)) }
                true
            }
        }
    }

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it === PAYLOAD_TRAFFIC }) {
            val item = displayItems[position]
            holder.item = item
            holder.binding.trafficDisplayText = item.trafficDisplayText
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = displayItems[position]
        val conn = item.connection
        val previous = holder.item
        holder.item = item
        if (previous != null && previous.isClosed == item.isClosed &&
            previous.startTimeDisplayText == item.startTimeDisplayText &&
            previous.connection.copy(upload = conn.upload, download = conn.download) == conn
        ) {
            holder.binding.trafficDisplayText = item.trafficDisplayText
            return
        }
        holder.binding.connection = conn
        holder.binding.networkDisplayText = conn.metadata?.network?.takeIf { it.isNotEmpty() }?.uppercase()
        holder.binding.trafficDisplayText = item.trafficDisplayText
        holder.binding.trafficDisplayView.visibility = View.VISIBLE
        holder.binding.startTimeDisplayText = item.startTimeDisplayText
        val ruleText = ruleDisplayText(conn)
        holder.binding.ruleDisplayText = ruleText
        holder.binding.ruleDisplayView.visibility = if (ruleText.isNotEmpty()) View.VISIBLE else View.GONE
        val processView = holder.binding.processView
        val process = conn.metadata?.process?.takeIf { it.isNotEmpty() }
        processView.text = process
        processView.visibility = if (process != null) View.VISIBLE else View.GONE
        val iconView = holder.binding.appIconView
        iconView.tag = process
        if (process != null) {
            val cached = AppIconCache.getCached(process)
            if (cached != null) {
                val drawable = cached.drawable
                iconView.setImageDrawable(drawable?.constantState?.newDrawable(context.resources) ?: drawable)
                iconView.visibility = if (drawable != null) View.VISIBLE else View.GONE
            } else {
                iconView.setImageDrawable(null)
                iconView.visibility = View.GONE
                val loadScope = scope
                if (loadScope != null) {
                    AppIconCache.loadAsync(context, process, loadScope) { drawable ->
                        if (iconView.tag == process) {
                            iconView.setImageDrawable(drawable?.constantState?.newDrawable(context.resources) ?: drawable)
                            iconView.visibility = if (drawable != null) View.VISIBLE else View.GONE
                        }
                    }
                }
            }
        } else {
            iconView.visibility = View.GONE
        }
        holder.binding.closeView.visibility = if (item.isClosed) View.GONE else View.VISIBLE
        holder.binding.temporaryRuleView.visibility = if (item.isClosed) View.GONE else View.VISIBLE
    }

    override fun getItemCount(): Int = displayItems.size

    /** 与列表 item 可见内容一致，供长按复制 */
    private fun formatCopyText(item: ConnectionDisplayItem): String {
        val conn = item.connection
        val meta = conn.metadata
        return buildString {
            val title = meta?.host?.takeIf { it.isNotEmpty() } ?: conn.chains
            if (title.isNotEmpty()) {
                append(title)
                appendLine()
            }
            meta?.network?.takeIf { it.isNotEmpty() }?.let {
                append(it.uppercase())
                appendLine()
            }
            if (item.startTimeDisplayText.isNotEmpty()) {
                append(item.startTimeDisplayText)
                appendLine()
            }
            meta?.process?.takeIf { it.isNotEmpty() }?.let {
                append(it)
                appendLine()
            }
            if (item.trafficDisplayText.isNotEmpty()) {
                append(item.trafficDisplayText)
                appendLine()
            }
            val ruleText = ruleDisplayText(conn)
            if (ruleText.isNotEmpty()) {
                append(ruleText)
            }
        }.trimEnd()
    }

    private fun ruleDisplayText(conn: Connection): String {
        if (conn.id.startsWith("blocked-device:")) {
            return context.getString(com.github.kr328.clash.design.R.string.connections_enable_device)
        }
        if (conn.id.startsWith("device:")) {
            return context.getString(com.github.kr328.clash.design.R.string.connections_disable_device)
        }
        return formatRuleDisplay(conn)
    }

    private fun formatRuleDisplay(conn: Connection): String {
        return buildString {
            append(conn.chains)
            if (conn.rule.isNotEmpty()) {
                append(" --> [")
                append(ruleDisplayName(conn))
                if (conn.ruleDetail.isNotEmpty()) append(",").append(conn.ruleDetail)
                append("]")
            }
        }
    }

    /** For RuleSet, show rulePayload (e.g. proxy, cn) instead of generic "RuleSet". */
    private fun ruleDisplayName(conn: Connection): String {
        if (conn.rule.equals("RuleSet", ignoreCase = true) && conn.rulePayload.isNotEmpty()) {
            return conn.rulePayload
        }
        return conn.rule
    }
}
