package com.github.kr328.clash

import android.content.ComponentName
import android.content.pm.PackageManager
import com.github.kr328.clash.common.util.componentName
import com.github.kr328.clash.connectivitysync.ConnectivitySyncSettingsMirror
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.ConfigurationOverride
import com.github.kr328.clash.design.AppSettingsDesign
import com.github.kr328.clash.design.model.Behavior
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.util.ApplicationObserver
import com.github.kr328.clash.util.scheduleClashMutation
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select

class AppSettingsActivity : BaseActivity<AppSettingsDesign>(), Behavior {
    private var processLookupEnabled: Boolean = true

    override suspend fun main() {
        val currentMode = runCatching {
            withClash {
                queryOverride(Clash.OverrideSlot.Session).findProcessMode
                    ?: queryOverride(Clash.OverrideSlot.Persist).findProcessMode
            }
        }.getOrNull()
        processLookupEnabled = currentMode != ConfigurationOverride.FindProcessMode.Off

        val design = AppSettingsDesign(
            this,
            uiStore,
            ServiceStore(this),
            this,
            clashRunning,
            ::onHideIconChange,
            processLookupEnabled = processLookupEnabled,
            onProcessLookupChange = ::onProcessLookupChange,
        )

        setContentDesign(design)

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ClashStart, Event.ClashStop, Event.ServiceRecreated ->
                            recreate()
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        AppSettingsDesign.Request.ReCreateAllActivities -> {
                            recreateActivities()
                        }
                        AppSettingsDesign.Request.PushConnectivitySyncSettings -> {
                            ConnectivitySyncSettingsMirror.push(this@AppSettingsActivity)
                        }
                    }
                }
            }
        }
    }

    override var autoRestart: Boolean
        get() {
            val status = packageManager.getComponentEnabledSetting(
                RestartReceiver::class.componentName
            )

            return status == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        set(value) {
            val status = if (value)
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED

            packageManager.setComponentEnabledSetting(
                RestartReceiver::class.componentName,
                status,
                PackageManager.DONT_KILL_APP,
            )
        }

    private fun onProcessLookupChange(enabled: Boolean) {
        processLookupEnabled = enabled
        val mode = if (enabled) {
            ConfigurationOverride.FindProcessMode.Strict
        } else {
            ConfigurationOverride.FindProcessMode.Off
        }
        scheduleClashMutation("设置") {
            val persist = queryOverride(Clash.OverrideSlot.Persist)
            persist.findProcessMode = mode
            patchOverride(Clash.OverrideSlot.Persist, persist)
        }
    }

    private fun onHideIconChange(hide: Boolean) {
        val newState = if (hide) {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        packageManager.setComponentEnabledSetting(
            ComponentName(this, mainActivityAlias),
            newState,
            PackageManager.DONT_KILL_APP
        )
    }

    private fun recreateActivities() {
        ApplicationObserver.createdActivities.toList().forEach {
            if (!it.isFinishing && !it.isDestroyed) {
                it.recreate()
            }
        }
    }
}
