package com.github.kr328.clash.core.bridge

import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.annotation.Keep
import com.github.kr328.clash.common.Global
import com.github.kr328.clash.common.log.Log
import kotlinx.coroutines.CompletableDeferred
import java.io.File

@Keep
object Bridge {
    external fun nativeReset()
    external fun nativeForceGc()
    external fun nativeSuspend(suspend: Boolean)
    external fun nativeQueryTunnelState(): String
    external fun nativeQueryNetworkDiagnostics(): String
    external fun nativeQueryTrafficNow(): Long
    external fun nativeQueryTrafficTotal(): Long
    external fun nativeNotifyNetworkChanged(dnsList: String)
    external fun nativeNotifyDnsChanged(dnsList: String)
    external fun nativeNotifyTimeZoneChanged(name: String, offset: Int)
    external fun nativeNotifyInstalledAppChanged(uidList: String)
    external fun nativeStartTun(fd: Int, stack: String, gateway: String, portal: String, dns: String, cb: TunInterface)
    external fun nativeStopTun()
    external fun nativeStartHttp(listenAt: String): String?
    external fun nativeStopHttp()
    external fun nativeQueryGroupNames(excludeNotSelectable: Boolean): String
    external fun nativeQueryGroup(name: String, sort: String): String?
    external fun nativeHealthCheck(completable: CompletableDeferred<Unit>, name: String)
    external fun nativeHealthCheckAll()
    external fun nativeSetHealthCheckWorkerLimit(limit: Int)
    external fun nativeHealthCheckWithTimeout(completable: CompletableDeferred<String>, name: String, timeoutMs: Int, concurrency: Int)
    external fun nativeHealthCheckProxy(completable: CompletableDeferred<String>, group: String, proxy: String, timeoutMs: Int)
    external fun nativePatchSelector(selector: String, name: String): Boolean
    /** 仅更新运行时日志级别，不落整库 reload */
    external fun nativePatchRuntimeLogLevel(levelKeyLowercaseOrYamlName: String): Boolean
    /** 仅更新运行时进程识别模式（off / strict / always），不落整库 reload */
    external fun nativePatchRuntimeFindProcessMode(mode: String): Boolean
    /** 等价于 PATCH /configs 子集（allow-lan / bind-address） */
    external fun nativePatchConnectivityJson(jsonPayload: String): Boolean
    external fun nativeClearManualSelectionForGroup(group: String): Boolean
    external fun nativeFetchAndValid(
        completable: FetchCallback,
        path: String,
        url: String,
        force: Boolean
    )

    external fun nativeLoad(completable: CompletableDeferred<Unit>, path: String)
    external fun nativeLoadWithManualConnectivityOrder(completable: CompletableDeferred<Unit>, path: String)
    external fun nativeQueryProviders(): String
    external fun nativeUpdateProvider(
        completable: CompletableDeferred<Unit>,
        type: String,
        name: String
    )

    external fun nativeReadOverride(slot: Int): String
    external fun nativeWriteOverride(slot: Int, content: String)
    external fun nativeClearOverride(slot: Int)
    external fun nativeQueryConfiguration(): String
    external fun nativeQueryRuntimeYamlByProfile(profilePath: String): String
    external fun nativeQueryActiveConnectionCount(): Int
    external fun nativeQueryConnections(): String
    external fun nativeQueryConnectionsSince(sinceRecentSeq: Long, includeActive: Boolean): String
    external fun nativeCloseConnection(id: String): Boolean
    external fun nativeCloseAllConnections()
    external fun nativeCloseConnectionsExcludingDirect()
    external fun nativeCloseConnectionsUsingProxyGroup(group: String)
    external fun nativeCloseLanConnections()
    external fun nativeFlushFakeIpCache(): String?
    external fun nativeClearProxyConnectivityStats(resetWatermarks: String): Boolean
    external fun nativeClearProxyConnectivityStatsFor(name: String, resetWatermarks: String): Boolean
    external fun nativeQueryProxyConnectivityStats(): String
    external fun nativeExportProxyConnectivityStats(): String
    external fun nativeReplaceProxyConnectivityStats(raw: String): Boolean
    external fun nativeMergeProxyConnectivityStats(
        previousOthers: String,
        remoteOthers: String,
        resetWatermarks: String,
    ): String
    external fun nativeSubscribeLogcat(callback: LogcatInterface)
    external fun nativeUnsubscribeLogcat()
    external fun nativeSubscribeHealthCheck(callback: HealthCheckCallback)
    external fun nativeCoreVersion(): String

    private external fun nativeInit(home: String, versionName: String, sdkVersion: Int)
    private external fun nativeSetDiagLogDir(dir: String)

    init {
        System.loadLibrary("bridge")

        val ctx = Global.application

        ParcelFileDescriptor.open(File(ctx.packageCodePath), ParcelFileDescriptor.MODE_READ_ONLY)
            .detachFd()

        val home = ctx.filesDir.resolve("clash").apply { mkdirs() }.absolutePath
        val versionName = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "unknown"
        val sdkVersion = Build.VERSION.SDK_INT

        Log.d("Home = $home")

        nativeInit(home, versionName, sdkVersion)

        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            android.app.Application.getProcessName().orEmpty()
        } else {
            runCatching {
                File("/proc/self/cmdline").readBytes()
                    .takeWhile { it != 0.toByte() }
                    .toByteArray()
                    .toString(Charsets.UTF_8)
            }.getOrDefault("")
        }
        if (processName.endsWith(":background")) {
            val diagDir = (runCatching { ctx.getExternalFilesDir("logs") }.getOrNull() ?: File(ctx.filesDir, "logs"))
                .apply { mkdirs() }
                .absolutePath
            nativeSetDiagLogDir(diagDir)
        }
    }
}
