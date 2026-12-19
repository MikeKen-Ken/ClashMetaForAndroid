package com.github.kr328.clash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.service.StatusProvider
import com.github.kr328.clash.update.AppUpdate
import com.github.kr328.clash.util.startClashService

/**
 * 覆盖安装更新完成后自动恢复代理服务并清理过期的更新缓存 APK。
 * 独立于 [RestartReceiver]，不受「开机自启」开关影响。
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        runCatching {
            AppUpdate.cleanupObsoleteStagedApks(context)
        }.onFailure { err ->
            Log.w("Failed to clean obsolete staged APKs: ${err.message}")
        }

        if (StatusProvider.shouldStartClashOnBoot) {
            val vpnRequest = context.startClashService()
            if (vpnRequest != null) {
                Log.i("VPN permission is required after package replace; skipping auto-restart")
            }
        }
    }
}
