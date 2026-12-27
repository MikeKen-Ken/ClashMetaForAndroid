package com.github.kr328.clash.design.adapter

import android.content.Context
import android.graphics.Typeface
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.databinding.AdapterProfileBinding
import com.github.kr328.clash.design.model.ProfilePageState
import com.github.kr328.clash.design.ui.ObservableCurrentTime
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.resolveThemedColor
import com.github.kr328.clash.service.model.Profile
import java.util.UUID

class ProfileAdapter(
    private val context: Context,
    private val onClicked: (Profile) -> Unit,
    private val onMenuClicked: (Profile) -> Unit,
    private val onRetryClicked: ((Profile) -> Unit)? = null,
    private val onCopyErrorClicked: ((String) -> Unit)? = null,
) : RecyclerView.Adapter<ProfileAdapter.Holder>() {
    class Holder(val binding: AdapterProfileBinding) : RecyclerView.ViewHolder(binding.root)

    private val currentTime = ObservableCurrentTime()
    private val primaryColor = context.resolveThemedColor(com.google.android.material.R.attr.colorPrimary)
    private val normalTitleColor = context.resolveThemedColor(com.google.android.material.R.attr.colorOnSurface)
    private val defaultStrokeColor = context.resolveThemedColor(R.attr.colorCardStroke)
    private var updateErrors: Map<UUID, String> = emptyMap()

    var profiles: List<Profile> = emptyList()
    val states = ProfilePageState()

    fun updateElapsed() {
        currentTime.update()
    }

    fun setUpdateErrors(errors: Map<UUID, String>) {
        val previous = updateErrors
        if (previous == errors) return
        updateErrors = errors
        profiles.forEachIndexed { index, profile ->
            if (previous[profile.uuid] != errors[profile.uuid]) {
                notifyItemChanged(index)
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        return Holder(
            AdapterProfileBinding
                .inflate(context.layoutInflater, parent, false)
                .also { binding ->
                    binding.currentTime = currentTime
                }
        )
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val current = profiles[position]
        val errorMsg = updateErrors[current.uuid]
        val binding = holder.binding

        if (current == binding.profile && errorMsg == binding.errorMessage)
            return

        binding.profile = current
        binding.errorMessage = errorMsg
        binding.rootView.strokeColor = if (current.active) primaryColor else defaultStrokeColor
        binding.titleView.setTextColor(if (current.active) primaryColor else normalTitleColor)
        binding.titleView.setTypeface(null, if (current.active) Typeface.BOLD else Typeface.NORMAL)
        binding.setClicked {
            onClicked(current)
        }
        binding.setMenu {
            onMenuClicked(current)
        }
        binding.setRetryClicked {
            onRetryClicked?.invoke(current)
        }
        binding.setCopyErrorClicked {
            if (!errorMsg.isNullOrBlank()) {
                onCopyErrorClicked?.invoke(errorMsg)
            }
        }
    }

    override fun getItemCount(): Int {
        return profiles.size
    }
}
