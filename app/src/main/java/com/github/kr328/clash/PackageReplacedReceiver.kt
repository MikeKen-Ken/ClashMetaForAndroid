package com.github.kr328.clash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.github.kr328.clash.common.Global
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.service.StatusProvider
import com.github.kr328.clash.update.AppUpdate
import com.github.kr328.clash.util.startClashService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 覆盖安装更新完成后自动恢复代理服务并异步清理过期的更新缓存 APK。
 * 独立于 [RestartReceiver]，不受「开机自启」开关影响。
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        val appContext = context.applicationContext

        // 在广播豁免窗口内立即拉起服务，并捕获 Android 12+ / OEM 后台拉起 FGS 限制异常
        if (StatusProvider.shouldStartClashOnBoot) {
            try {
                val vpnRequest = appContext.startClashService()
                if (vpnRequest != null) {
                    Log.i("VPN permission is required after package replace; skipping auto-restart")
                }
            } catch (err: Exception) {
                Log.w("Failed to restart Clash service after package replace: ${err.message}", err)
            }
        }

        // 将磁盘清理与 APK 签名解析移出主线程，避免广播超时或主线程卡顿
        val pendingResult: PendingResult? = goAsync()
        Global.launch(Dispatchers.IO) {
            try {
                AppUpdate.cleanupObsoleteStagedApks(appContext)
            } catch (err: Exception) {
                Log.w("Failed to clean obsolete staged APKs: ${err.message}", err)
            } finally {
                runCatching { pendingResult?.finish() }
            }
        }
    }
}
