package com.github.kr328.clash.service.clash.module

import android.app.Service
import android.content.Context
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.service.StatusProvider
import com.github.kr328.clash.service.data.Database
import com.github.kr328.clash.service.data.ImportedDao
import com.github.kr328.clash.service.data.Selection
import com.github.kr328.clash.service.data.SelectionDao
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.importedDir
import com.github.kr328.clash.service.util.persistSummaryForDebug
import com.github.kr328.clash.service.config.OverrideRuntimeApplier
import com.github.kr328.clash.service.util.sendDebugUiLog
import com.github.kr328.clash.service.util.sendProfileChanged
import com.github.kr328.clash.service.util.sendProfileLoaded
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import java.util.*

class ConfigurationModule(service: Service) : Module<ConfigurationModule.LoadException>(service) {
    data class LoadException(val message: String)

    private val store = ServiceStore(service)
    private val reload = Channel<Unit>(Channel.CONFLATED)

    override suspend fun run() {
        val broadcasts = receiveBroadcast {
            addAction(Intents.ACTION_PROFILE_CHANGED)
            addAction(Intents.ACTION_OVERRIDE_CHANGED)
        }

        var loaded: UUID? = null
        var hasLoadedSuccessfully = false
        var appliedLanPort: Int? = null
        var lanPortSeen = false

        reload.trySend(Unit)

        while (true) {
            val changed: UUID? = select {
                broadcasts.onReceive {
                    if (it.action == Intents.ACTION_PROFILE_CHANGED)
                        UUID.fromString(it.getStringExtra(Intents.EXTRA_UUID))
                    else
                        null
                }
                reload.onReceive {
                    null
                }
            }

            try {
                val current = store.activeProfile
                    ?: throw NullPointerException("No profile selected")

                if (current == loaded && changed != null && changed != loaded)
                    continue

                Database.awaitMigration()
                val active = ImportedDao().queryByUUID(current)
                    ?: throw NullPointerException("No profile selected")

                // Write current profile's proxy selections to persist override so native
                // can apply them immediately after Load() (no race with UI).
                val selections = SelectionDao().querySelections(active.uuid)
                Clash.mutatePersistOverride { o ->
                    o.proxySelections = selections.associate { it.proxy to it.selected }
                }

                migratePersistedProxyModeIfNeeded(service, store)
                val override = Clash.queryOverride(Clash.OverrideSlot.Persist)
                runCatching {
                    service.sendDebugUiLog(
                        "配置加载",
                        "mutatePersist 后 Persist=${override.persistSummaryForDebug()} selections=${selections.size}",
                    )
                }
                val session = Clash.queryOverride(Clash.OverrideSlot.Session)
                session.mode = store.persistedProxyModeOrDefault()
                session.proxyDelayTestTimeoutMs = resolveProxyDelayTestTimeout(service, store)
                session.proxyDelayTestConcurrency = resolveProxyDelayTestConcurrency(service, store)
                session.autoDelayDetection = resolveAutoDelayDetection(service, store)
                session.autoDelayDetectionIntervalMinutes = resolveAutoDelayDetectionInterval(service, store)
                // 网络/覆写/日志等 UI 主要写 Persist；直接镜像 Persist 值（含 null 重置），避免 Session 残留旧非空值。
                session.logLevel = override.logLevel
                session.allowLan = override.allowLan
                session.bindAddress = override.bindAddress?.trim()?.takeIf { it.isNotEmpty() }
                session.tun.strictRoute = override.tun.strictRoute
                session.proxyAdsBlock = override.proxyAdsBlock
                session.findProcessMode = override.findProcessMode
                session.tailscale.enabled = store.tailscaleCoexistEnabled
                session.tailscale.hostname = store.tailscaleHostname.trim().ifEmpty { "mihomo-client" }
                session.tailscale.authKey = store.tailscaleAuthKey.trim().ifEmpty { null }
                Clash.patchOverride(Clash.OverrideSlot.Session, session)

                Clash.setHealthCheckWorkerLimit(session.proxyDelayTestConcurrency ?: 30)

                val nextLanPort = override.cfaLanPort?.takeIf { it in 1..65535 }
                Clash.load(service.importedDir.resolve(active.uuid.toString())).await()
                if (lanPortSeen && nextLanPort != appliedLanPort) {
                    Clash.closeLanConnections()
                }
                appliedLanPort = nextLanPort
                lanPortSeen = true

                OverrideRuntimeApplier.applyPersistRuntimeLightFieldsAfterFullLoad()

                // Saved pins (select / url-test / fallback) were written into the persist
                // override above and are re-applied by the native Load itself. A saved pin is
                // never deleted here; only the user's explicit unpin removes it.
                syncSelectionsChangedDuringLoad(active.uuid, selections)

                StatusProvider.currentProfile = active.name

                service.sendProfileLoaded(current)
                loaded = current
                hasLoadedSuccessfully = true

                Log.diag("Config", "Profile ${active.name} loaded")
            } catch (e: Exception) {
                if (hasLoadedSuccessfully) {
                    val lastKnownGood = loaded
                    if (lastKnownGood != null && store.activeProfile != lastKnownGood) {
                        store.activeProfile = lastKnownGood
                        service.sendProfileChanged(lastKnownGood)
                    }
                    Log.w("Config reload failed; keeping previous config: ${e.message}", e)
                    continue
                }
                return enqueueEvent(LoadException(e.message ?: "Unknown"))
            }
        }
    }
}

/**
 * The pins handed to the native load were read from the database before the load started.
 * A pin or unpin the user made while the load was running was saved afterwards, so the load
 * did not see it. Apply that difference so the running core matches the saved state.
 */
private suspend fun syncSelectionsChangedDuringLoad(uuid: UUID, applied: List<Selection>) {
    val appliedByGroup = applied.associate { it.proxy to it.selected }
    val latest = SelectionDao().querySelections(uuid)
    val latestByGroup = latest.associate { it.proxy to it.selected }

    latestByGroup.forEach { (group, name) ->
        if (appliedByGroup[group] != name) {
            Clash.patchSelector(group, name)
        }
    }
    appliedByGroup.keys.forEach { group ->
        if (group !in latestByGroup) {
            Clash.clearManualSelectionForGroup(group)
        }
    }
}
private const val UI_PREF_NAME = "ui"
private const val UI_PREF_KEY_PROXY_MODE = "proxy_ui_mode"
private const val UI_PREF_KEY_PROXY_DELAY_TEST_TIMEOUT_MS = "proxy_delay_test_timeout_ms"
private const val UI_PREF_KEY_PROXY_DELAY_TEST_CONCURRENCY = "proxy_delay_test_concurrency"
private const val UI_PREF_KEY_AUTO_DELAY_DETECTION = "auto_delay_detection"
private const val UI_PREF_KEY_AUTO_DELAY_DETECTION_INTERVAL = "auto_delay_detection_interval_minutes"

/** 与代理页安全档位一致：10 / 20 / 30 / 50 / 100；其他历史值迁入为 30。 */
private fun normalizeProxyDelayTestConcurrency(raw: Int): Int = when (raw) {
    10, 20, 30, 50, 100 -> raw
    else -> 30
}

/** 与代理页测速超时档位一致：500 / 1000 / 2000 / 3000 / 5000；其他历史值迁入为 2000。 */
private fun normalizeProxyDelayTestTimeout(raw: Int): Int = when (raw) {
    500, 1000, 2000, 3000, 5000 -> raw
    else -> 2000
}

/** 首次将主进程 UiStore 中的模式迁入 service 偏好（与 UiStore 的 key 保持一致）。 */
private fun migratePersistedProxyModeIfNeeded(context: Context, store: ServiceStore) {
    if (store.persistedProxyUiMode.isNotEmpty()) return
    val mode = readProxyUiModeFromMainProcessPreferences(context) ?: TunnelState.Mode.Rule
    store.persistedProxyUiMode = mode.name
}

@Suppress("DEPRECATION")
private fun readProxyUiModeFromMainProcessPreferences(context: Context): TunnelState.Mode? {
    val prefs = context.applicationContext.getSharedPreferences(UI_PREF_NAME, Context.MODE_MULTI_PROCESS)
    val name = prefs.getString(UI_PREF_KEY_PROXY_MODE, null) ?: return null
    return TunnelState.Mode.values().find { it.name == name }
}

@Suppress("DEPRECATION")
private fun resolveProxyDelayTestTimeout(context: Context, store: ServiceStore): Int? {
    if (store.persistedProxyDelayTestTimeoutMs > 0) {
        val normalized = normalizeProxyDelayTestTimeout(store.persistedProxyDelayTestTimeoutMs)
        if (normalized != store.persistedProxyDelayTestTimeoutMs) {
            store.persistedProxyDelayTestTimeoutMs = normalized
        }
        return normalized
    }
    val prefs = context.applicationContext.getSharedPreferences(UI_PREF_NAME, Context.MODE_MULTI_PROCESS)
    val timeout = prefs.getInt(UI_PREF_KEY_PROXY_DELAY_TEST_TIMEOUT_MS, 0)
    return if (timeout > 0) {
        val normalized = normalizeProxyDelayTestTimeout(timeout)
        store.persistedProxyDelayTestTimeoutMs = normalized
        normalized
    } else {
        null
    }
}

@Suppress("DEPRECATION")
private fun resolveAutoDelayDetection(context: Context, store: ServiceStore): Boolean {
    if (store.persistedAutoDelayDetectionSet) {
        return store.persistedAutoDelayDetection
    }
    val prefs = context.applicationContext.getSharedPreferences(UI_PREF_NAME, Context.MODE_MULTI_PROCESS)
    val enabled = prefs.getBoolean(UI_PREF_KEY_AUTO_DELAY_DETECTION, false)
    store.persistedAutoDelayDetection = enabled
    store.persistedAutoDelayDetectionSet = true
    return enabled
}

@Suppress("DEPRECATION")
private fun resolveAutoDelayDetectionInterval(context: Context, store: ServiceStore): Int {
    if (store.persistedAutoDelayDetectionIntervalMinutes > 0) {
        return store.persistedAutoDelayDetectionIntervalMinutes
    }
    val prefs = context.applicationContext.getSharedPreferences(UI_PREF_NAME, Context.MODE_MULTI_PROCESS)
    val minutes = prefs.getInt(UI_PREF_KEY_AUTO_DELAY_DETECTION_INTERVAL, 5).let { if (it > 0) it else 5 }
    store.persistedAutoDelayDetectionIntervalMinutes = minutes
    return minutes
}

@Suppress("DEPRECATION")
private fun resolveProxyDelayTestConcurrency(context: Context, store: ServiceStore): Int {
    if (store.persistedProxyDelayTestConcurrency > 0) {
        return normalizeProxyDelayTestConcurrency(store.persistedProxyDelayTestConcurrency)
    }
    val prefs = context.applicationContext.getSharedPreferences(UI_PREF_NAME, Context.MODE_MULTI_PROCESS)
    val normalized = normalizeProxyDelayTestConcurrency(prefs.getInt(UI_PREF_KEY_PROXY_DELAY_TEST_CONCURRENCY, 30))
    store.persistedProxyDelayTestConcurrency = normalized
    return normalized
}
