package com.github.kr328.clash.design.adapter

import android.content.Context
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.common.compat.foreground
import com.github.kr328.clash.design.databinding.AdapterAppBinding
import com.github.kr328.clash.design.model.AppInfo
import com.github.kr328.clash.design.util.AppIconCache
import com.github.kr328.clash.design.util.layoutInflater
import kotlinx.coroutines.CoroutineScope

class AppAdapter(
    private val context: Context,
    private val selected: MutableSet<String>,
    private val scope: CoroutineScope,
    private val onSelectionChanged: () -> Unit = {},
) : RecyclerView.Adapter<AppAdapter.Holder>() {
    class Holder(val binding: AdapterAppBinding) : RecyclerView.ViewHolder(binding.root)

    var apps: List<AppInfo> = emptyList()

    fun rebindAll() {
        notifyItemRangeChanged(0, itemCount)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val holder = Holder(
            AdapterAppBinding
                .inflate(context.layoutInflater, parent, false)
        )
        holder.binding.root.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos !in apps.indices) return@setOnClickListener
            val pkg = apps[pos].packageName
            if (holder.binding.selected) {
                selected.remove(pkg)
                holder.binding.selected = false
            } else {
                selected.add(pkg)
                holder.binding.selected = true
            }
            onSelectionChanged()
        }
        return holder
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val current = apps[position]
        val pkg = current.packageName

        holder.binding.app = current
        holder.binding.selected = pkg in selected
        val iconView = holder.binding.iconView
        iconView.tag = pkg
        val cached = AppIconCache.getCached(pkg)
        if (cached != null) {
            iconView.background = cached.drawable?.constantState?.newDrawable(context.resources)?.foreground()
                ?: cached.drawable?.foreground()
        } else {
            iconView.background = null
            AppIconCache.loadAsync(context, pkg, scope) { drawable ->
                if (iconView.tag == pkg) {
                    iconView.background = drawable?.constantState?.newDrawable(context.resources)?.foreground()
                        ?: drawable?.foreground()
                }
            }
        }
        holder.binding.executePendingBindings()
    }

    override fun getItemCount(): Int {
        return apps.size
    }
}
