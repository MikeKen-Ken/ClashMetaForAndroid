package com.github.kr328.clash

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.design.MainDesign
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.util.startClashService
import com.github.kr328.clash.util.stopClashService
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import com.github.kr328.clash.core.bridge.*
import com.github.kr328.clash.update.AppUpdateFlow
import com.github.kr328.clash.update.AppUpdatePolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import com.github.kr328.clash.design.R

class MainActivity : BaseActivity<MainDesign>() {
    /** 主界面大开关触发开启后，等待 [Event.ClashStart] 以弹出系统 Toast 反馈 */
    private var awaitingProxyStartFeedback: Boolean = false

    /** 主界面大开关触发关闭后，等待 [Event.ClashStop] 以弹出系统 Toast 反馈 */
    private var awaitingProxyStopFeedback: Boolean = false

    /** 通知点击带入的安装预下载 APK 请求 */
    @Volatile
    private var pendingInstallStagedUpdate: Boolean = false

    /** 冷启首帧已完成 fetch 的单调时间戳，避免紧接而来的 Event.ActivityStart 重复双拉取。 */
    private var lastStartupFetchAtMs: Long = 0L

    internal object StartupFetchGate {
        const val DUPLICATE_WINDOW_MS = 800L

        fun shouldSkipActivityStartFetch(lastFetchAtMs: Long, nowMs: Long): Boolean {
            return lastFetchAtMs > 0L && nowMs >= lastFetchAtMs && (nowMs - lastFetchAtMs) < DUPLICATE_WINDOW_MS
        }
    }

    override suspend fun main() {
        val createdAt = android.os.SystemClock.elapsedRealtime()
        val design = MainDesign(this)

        setContentDesign(design)

        design.fetch()
        lastStartupFetchAtMs = android.os.SystemClock.elapsedRealtime()
        design.setHasAppUpdate(AppUpdateFlow.hasCachedUpdate(uiStore))
        launch {
            design.setHasAppUpdate(AppUpdateFlow.refreshHasCachedUpdate(this@MainActivity, uiStore))
        }

        if (consumeStagedInstallExtra(intent) || pendingInstallStagedUpdate) {
            pendingInstallStagedUpdate = false
            launch {
                AppUpdateFlow.installStagedIfReady(
                    activity = this@MainActivity,
                    uiStore = uiStore,
                    onUpdateBadgeChanged = { hasUpdate ->
                        launch { design.setHasAppUpdate(hasUpdate) }
                    },
                    showToast = { text, duration ->
                        design.showToast(text, duration)
                    },
                )
            }
        }

        launch {
            delay(AppUpdatePolicy.AUTO_CHECK_STARTUP_DELAY_MS)
            AppUpdateFlow.runSilentIfDue(
                activity = this@MainActivity,
                uiStore = uiStore,
                onUpdateBadgeChanged = { hasUpdate ->
                    launch { design.setHasAppUpdate(hasUpdate) }
                },
                showToast = { text, duration ->
                    design.showToast(text, duration)
                },
            )
        }

        val ticker = ticker(TimeUnit.SECONDS.toMillis(1))

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ClashStart -> {
                            if (awaitingProxyStartFeedback) {
                                awaitingProxyStartFeedback = false
                                launch {
                                    design.showNativeToast(R.string.feedback_proxy_started)
                                }
                            }
                            design.fetch()
                        }
                        Event.ClashStop -> {
                            if (awaitingProxyStopFeedback) {
                                awaitingProxyStopFeedback = false
                                launch {
                                    design.showNativeToast(R.string.feedback_proxy_stopped)
                                }
                            }
                            design.fetch()
                        }
                        Event.ActivityStart -> {
                            val nowMs = android.os.SystemClock.elapsedRealtime()
                            if (!StartupFetchGate.shouldSkipActivityStartFetch(lastStartupFetchAtMs, nowMs)) {
                                design.fetch()
                                lastStartupFetchAtMs = nowMs
                                design.setHasAppUpdate(AppUpdateFlow.hasCachedUpdate(uiStore))
                                launch {
                                    design.setHasAppUpdate(AppUpdateFlow.refreshHasCachedUpdate(this@MainActivity, uiStore))
                                }
                            }
                            if (pendingInstallStagedUpdate) {
                                pendingInstallStagedUpdate = false
                                launch {
                                    AppUpdateFlow.installStagedIfReady(
                                        activity = this@MainActivity,
                                        uiStore = uiStore,
                                        onUpdateBadgeChanged = { hasUpdate ->
                                            launch { design.setHasAppUpdate(hasUpdate) }
                                        },
                                        showToast = { text, duration ->
                                            design.showToast(text, duration)
                                        },
                                    )
                                }
                            }
                            if (nowMs - createdAt >= AppUpdatePolicy.AUTO_CHECK_STARTUP_DELAY_MS) {
                                launch {
                                    AppUpdateFlow.runSilentIfDue(
                                        activity = this@MainActivity,
                                        uiStore = uiStore,
                                        onUpdateBadgeChanged = { hasUpdate ->
                                            launch { design.setHasAppUpdate(hasUpdate) }
                                        },
                                        showToast = { text, duration ->
                                            design.showToast(text, duration)
                                        },
                                    )
                                }
                            }
                        }
                        Event.ServiceRecreated,
                        Event.ProfileLoaded, Event.ProfileChanged -> design.fetch()
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        MainDesign.Request.ToggleStatus -> {
                            if (clashRunning) {
                                awaitingProxyStopFeedback = true
                                stopClashService()
                            } else {
                                awaitingProxyStartFeedback = true
                                if (!design.startClash()) {
                                    awaitingProxyStartFeedback = false
                                }
                            }
                        }
                        MainDesign.Request.OpenRunningConfig ->
                            startActivity(RunningConfigActivity::class.intent)
                        MainDesign.Request.CheckAppUpdate ->
                            launch {
                                AppUpdateFlow.run(
                                    activity = this@MainActivity,
                                    uiStore = uiStore,
                                    onUpdateBadgeChanged = { hasUpdate ->
                                        launch { design.setHasAppUpdate(hasUpdate) }
                                    },
                                ) { text, duration ->
                                    design.showToast(text, duration)
                                }
                            }
                        MainDesign.Request.OpenConnections ->
                            startActivity(ConnectionsActivity::class.intent)
                        MainDesign.Request.OpenProxy ->
                            startActivity(ProxyActivity::class.intent)
                        MainDesign.Request.OpenProfiles ->
                            startActivity(ProfilesActivity::class.intent)
                        MainDesign.Request.OpenProviders ->
                            startActivity(ProvidersActivity::class.intent)
                        MainDesign.Request.OpenLogs -> {
                            if (LogcatService.running) {
                                startActivity(LogcatActivity::class.intent)
                            } else {
                                startActivity(LogsActivity::class.intent)
                            }
                        }
                        MainDesign.Request.OpenDebug ->
                            startActivity(DebugActivity::class.intent)
                        MainDesign.Request.OpenNetwork ->
                            startActivity(NetworkSettingsActivity::class.intent)
                        MainDesign.Request.OpenNetworkHealth -> launch {
                            com.github.kr328.clash.diagnostics.showNetworkHealth(this@MainActivity) {
                                withClash { queryNetworkDiagnostics() }
                            }
                        }
                        MainDesign.Request.OpenApp ->
                            startActivity(AppSettingsActivity::class.intent)
                        MainDesign.Request.OpenAbout ->
                            design.showAbout(queryAppVersionName(), queryCoreVersion())
                    }
                }
                if (clashRunning && activityStarted) {
                    ticker.onReceive {
                        design.fetchTraffic()
                    }
                }
            }
        }
    }

    private suspend fun MainDesign.fetch() {
        setClashRunning(clashRunning)

        val (providers, activeConnCount) = withClash {
            queryProviders() to (if (clashRunning) queryActiveConnectionCount() else 0)
        }

        // 全局/直连在 core 侧通过规则覆盖实现，tunnel 查询到的 mode 恒为 rule；与代理页一致使用 UiStore
        setMode(uiStore.proxyUiMode)
        setHasProviders(providers.isNotEmpty())
        setActiveConnectionsCount(activeConnCount)

        withProfile {
            setProfileName(queryActive()?.name)
        }
    }

    private suspend fun MainDesign.fetchTraffic() {
        val (traffic, activeConnCount) = withClash {
            queryTrafficTotal() to queryActiveConnectionCount()
        }
        setForwarded(traffic)
        setActiveConnectionsCount(activeConnCount)
    }

    /**
     * @return 是否已成功发起启动（将随后收到 [Event.ClashStart]）；未选择配置、用户取消 VPN 授权或异常时为 false
     */
    private suspend fun MainDesign.startClash(): Boolean {
        val active = withProfile { queryActive() }

        if (active == null || !active.imported) {
            showToast(R.string.no_profile_selected, ToastDuration.Long) {
                setAction(R.string.profiles) {
                    startActivity(ProfilesActivity::class.intent)
                }
            }

            return false
        }

        val vpnRequest = startClashService()

        try {
            if (vpnRequest != null) {
                val result = startActivityForResult(
                    ActivityResultContracts.StartActivityForResult(),
                    vpnRequest
                )

                if (result.resultCode == RESULT_OK) {
                    startClashService()
                    return true
                }
                return false
            }
            return true
        } catch (e: Exception) {
            showToast(R.string.unable_to_start_vpn, ToastDuration.Long)
            return false
        }
    }

    private suspend fun queryAppVersionName(): String {
        return withContext(Dispatchers.IO) {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        }
    }

    private suspend fun queryCoreVersion(): String {
        return withContext(Dispatchers.IO) {
            getString(com.github.kr328.clash.design.R.string.mihomo_core_version, Bridge.nativeCoreVersion().replace("_", "-"))
        }
    }

    private fun consumeStagedInstallExtra(targetIntent: android.content.Intent?): Boolean {
        if (targetIntent == null) return false
        val requested = targetIntent.getBooleanExtra(AppUpdateFlow.EXTRA_INSTALL_STAGED_UPDATE, false)
        if (requested) {
            targetIntent.removeExtra(AppUpdateFlow.EXTRA_INSTALL_STAGED_UPDATE)
        }
        return requested
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (consumeStagedInstallExtra(intent)) {
            pendingInstallStagedUpdate = true
            val currentDesign = design
            if (currentDesign != null) {
                pendingInstallStagedUpdate = false
                launch {
                    AppUpdateFlow.installStagedIfReady(
                        activity = this@MainActivity,
                        uiStore = uiStore,
                        onUpdateBadgeChanged = { hasUpdate ->
                            launch { currentDesign.setHasAppUpdate(hasUpdate) }
                        },
                        showToast = { text, duration ->
                            currentDesign.showToast(text, duration)
                        },
                    )
                }
            }
        }
    }

    override fun shouldSkipPanelRestore(): Boolean {
        if (pendingInstallStagedUpdate) return true
        val currentIntent = intent ?: return false
        if (currentIntent.getBooleanExtra(AppUpdateFlow.EXTRA_INSTALL_STAGED_UPDATE, false)) return true
        return when (currentIntent.action) {
            Intent.ACTION_APPLICATION_PREFERENCES,
            "android.service.quicksettings.action.QS_TILE_PREFERENCES",
            -> true
            else -> false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val requestPermissionLauncher =
                registerForActivityResult(RequestPermission()
                ) { isGranted: Boolean ->
                }
            if (ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED) {
                requestPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}

val mainActivityAlias = "${MainActivity::class.java.name}Alias"
