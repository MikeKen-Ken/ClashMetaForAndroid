package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.TooltipCompat
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.core.util.trafficTotal
import com.github.kr328.clash.design.databinding.DesignAboutBinding
import com.github.kr328.clash.design.databinding.DesignMainBinding
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.resolveThemedColor
import com.github.kr328.clash.design.util.root
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainDesign(context: Context) : Design<MainDesign.Request>(context) {
    enum class Request {
        ToggleStatus,
        OpenRunningConfig,
        CheckAppUpdate,
        OpenConnections,
        OpenProxy,
        OpenProfiles,
        OpenProviders,
        OpenLogs,
        OpenDebug,
        OpenNetwork,
        OpenNetworkHealth,
        OpenApp,
        OpenAbout,
    }

    private val binding = DesignMainBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    suspend fun setProfileName(name: String?) {
        withContext(Dispatchers.Main) {
            binding.profileName = name
        }
    }

    suspend fun setClashRunning(running: Boolean) {
        withContext(Dispatchers.Main) {
            binding.clashRunning = running
            val strokePx = context.resources.displayMetrics.density.toInt().coerceAtLeast(1)
            binding.statusCard.strokeWidth = if (running) 0 else strokePx
        }
    }

    suspend fun setForwarded(value: Long) {
        withContext(Dispatchers.Main) {
            binding.forwarded = value.trafficTotal()
        }
    }

    suspend fun setMode(mode: TunnelState.Mode) {
        withContext(Dispatchers.Main) {
            binding.mode = when (mode) {
                TunnelState.Mode.Direct -> context.getString(R.string.direct_mode)
                TunnelState.Mode.Global -> context.getString(R.string.global_mode)
                TunnelState.Mode.Rule -> context.getString(R.string.rule_mode)
                TunnelState.Mode.Offline -> context.getString(R.string.offline_mode)
                else -> context.getString(R.string.rule_mode)
            }
        }
    }

    suspend fun setHasProviders(has: Boolean) {
        withContext(Dispatchers.Main) {
            binding.hasProviders = has
        }
    }

    suspend fun setHasAppUpdate(hasUpdate: Boolean) {
        withContext(Dispatchers.Main) {
            binding.hasAppUpdate = hasUpdate
        }
    }

    suspend fun setActiveConnectionsCount(count: Int) {
        withContext(Dispatchers.Main) {
            binding.connectionsSummary = context.getString(R.string.format_connections_active, count)
        }
    }

    suspend fun showAbout(versionName: String, coreVersion: String) {
        withContext(Dispatchers.Main) {
            val binding = DesignAboutBinding.inflate(context.layoutInflater).apply {
                this.versionName = versionName
                this.coreVersion = coreVersion
            }

            showManagedDialog(
                AlertDialog.Builder(context)
                    .setView(binding.root)
                    .create()
            )
        }
    }

    init {
        binding.self = this

        binding.colorClashStarted = context.resolveThemedColor(com.google.android.material.R.attr.colorPrimary)
        binding.colorClashStopped = context.resolveThemedColor(R.attr.colorClashStopped)

        TooltipCompat.setTooltipText(
            binding.runningConfigView,
            context.getString(R.string.view_running_config),
        )
        TooltipCompat.setTooltipText(
            binding.checkUpdateView,
            context.getString(R.string.check_app_update),
        )
    }

    fun request(request: Request) {
        requests.trySend(request)
    }
}
