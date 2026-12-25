package com.github.kr328.clash.design.adapter

import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.core.model.LogMessage
import com.github.kr328.clash.design.databinding.AdapterLogMessageBinding
import com.github.kr328.clash.design.util.AppIconCache
import com.github.kr328.clash.design.util.layoutInflater
import kotlinx.coroutines.CoroutineScope

private const val LOG_SEPARATOR = " --> "

class LogMessageAdapter(
    private val context: Context,
    private val scope: CoroutineScope? = null,
    private val copy: (LogMessage) -> Unit,
) :
    RecyclerView.Adapter<LogMessageAdapter.Holder>() {
    class Holder(val binding: AdapterLogMessageBinding) : RecyclerView.ViewHolder(binding.root)

    var messages: List<LogMessage> = emptyList()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val holder = Holder(
            AdapterLogMessageBinding
                .inflate(context.layoutInflater, parent, false)
        )
        holder.binding.root.setOnLongClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos !in messages.indices) return@setOnLongClickListener false
            copy(messages[pos])
            true
        }
        return holder
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val current = messages[position]

        holder.binding.message = current

        val packageName = parsePackageFromMessage(current.message)
        val iconView = holder.binding.appIconView
        iconView.tag = packageName
        if (packageName == null) {
            iconView.visibility = View.GONE
            holder.binding.executePendingBindings()
            return
        }
        val cached = AppIconCache.getCached(packageName)
        if (cached != null) {
            val drawable = cached.drawable
            iconView.setImageDrawable(drawable?.constantState?.newDrawable(context.resources) ?: drawable)
            iconView.visibility = if (drawable != null) View.VISIBLE else View.GONE
            holder.binding.executePendingBindings()
            return
        }
        iconView.setImageDrawable(null)
        iconView.visibility = View.GONE
        holder.binding.executePendingBindings()
        val loadScope = scope ?: return
        AppIconCache.loadAsync(context, packageName, loadScope) { drawable ->
            if (iconView.tag == packageName) {
                iconView.setImageDrawable(drawable?.constantState?.newDrawable(context.resources) ?: drawable)
                iconView.visibility = if (drawable != null) View.VISIBLE else View.GONE
            }
        }
    }

    private fun parsePackageFromMessage(message: String): String? {
        val segments = message.split(LOG_SEPARATOR)
        if (segments.size >= 3) {
            val candidate = segments[1].trim()
            if (candidate.isNotEmpty() && '.' in candidate && ':' !in candidate && candidate.none { it.isWhitespace() }) {
                return candidate
            }
        }
        return null
    }

    override fun getItemCount(): Int {
        return messages.size
    }
}
