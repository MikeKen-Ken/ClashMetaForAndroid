package com.github.kr328.clash.update

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import android.util.Log
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.github.kr328.clash.MainActivity
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.design.ui.ToastDuration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * 应用内「检查更新」交互流程：
 * - 后台静默检查 → Wi-Fi 下自动静默预下载并验签 → 红点 + 低打扰通知
 * - 点击通知或「检查更新」命中缓存时直接调起系统安装器（免等待下载）
 * - 覆盖安装完成后由 PackageReplacedReceiver 自动恢复代理服务
 */
object AppUpdateFlow {
    private const val TAG = "AppUpdateFlow"
    private const val READY_NOTIFICATION_CHANNEL_ID = "app_update_ready"
    private const val READY_NOTIFICATION_ID = 0x554450
    const val EXTRA_INSTALL_STAGED_UPDATE = "com.github.kr328.clash.EXTRA_INSTALL_STAGED_UPDATE"

    private enum class ConfirmAction {
        DownloadOrInstall,
        Later,
        IgnoreVersion,
    }

    private val flowMutex = Mutex()
    private val manualPendingCount = AtomicInteger(0)

    @Volatile
    private var silentJob: Job? = null

    @Volatile
    private var lastFailedAttemptAtMs: Long = 0L

    @Volatile
    private var cachedAvailableKey: String? = null

    fun hasCachedUpdate(uiStore: UiStore): Boolean {
        val cached = cachedAvailableKey ?: return false
        return cached.isNotBlank() && cached != uiStore.ignoredAppUpdateVersion
    }

    suspend fun refreshHasCachedUpdate(context: Context, uiStore: UiStore): Boolean {
        if (hasCachedUpdate(uiStore)) return true
        val staged = withContext(Dispatchers.IO) {
            AppUpdate.findAnyNewerStagedApk(context)?.first
        } ?: return false
        val key = AppUpdatePolicy.versionKey(staged.versionCode, staged.versionName)
        if (AppUpdatePolicy.isIgnored(uiStore.ignoredAppUpdateVersion, staged.versionCode, staged.versionName)) {
            return false
        }
        cachedAvailableKey = key
        return true
    }

    private fun isMeteredNetwork(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        return cm.isActiveNetworkMetered
    }

    private fun notifyStagedUpdateReady(context: Context, versionName: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val sysManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                val channel = NotificationChannel(
                    READY_NOTIFICATION_CHANNEL_ID,
                    context.getString(R.string.app_update_ready_notification_channel),
                    NotificationManager.IMPORTANCE_DEFAULT,
                )
                sysManager?.createNotificationChannel(channel)
            }

            val launchIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_INSTALL_STAGED_UPDATE, true)
            }
            val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            val pendingIntent = PendingIntent.getActivity(context, READY_NOTIFICATION_ID, launchIntent, pendingFlags)

            val notification = NotificationCompat.Builder(context, READY_NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_baseline_update)
                .setContentTitle(context.getString(R.string.app_update_ready_title))
                .setContentText(context.getString(R.string.app_update_ready_notification_body, versionName))
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            manager.notify(READY_NOTIFICATION_ID, notification)
        }.onFailure { err ->
            Log.i(TAG, "Failed to post staged update notification: ${err.message ?: err.javaClass.simpleName}")
        }
    }

    suspend fun installStagedIfReady(
        activity: AppCompatActivity,
        uiStore: UiStore,
        onUpdateBadgeChanged: (Boolean) -> Unit = {},
        showToast: suspend (text: CharSequence, duration: ToastDuration) -> Unit,
    ): Boolean {
        val appContext = activity.applicationContext
        val staged = withContext(Dispatchers.IO) {
            AppUpdate.findAnyNewerStagedApk(appContext)
        } ?: return false
        val (meta, apkFile) = staged
        val key = AppUpdatePolicy.versionKey(meta.versionCode, meta.versionName)
        if (AppUpdatePolicy.isIgnored(uiStore.ignoredAppUpdateVersion, meta.versionCode, meta.versionName)) {
            onUpdateBadgeChanged(false)
            return false
        }
        onUpdateBadgeChanged(true)
        cachedAvailableKey = key

        if (!AppUpdate.canInstall(appContext)) {
            showToast(
                activity.getText(R.string.app_update_need_permission),
                ToastDuration.Long,
            )
            if (!activity.isFinishing && !activity.isDestroyed) {
                activity.startActivity(AppUpdate.unknownSourcesSettingsIntent(appContext))
            }
            return true
        }
        if (!activity.isFinishing && !activity.isDestroyed) {
            activity.startActivity(AppUpdate.installIntent(appContext, apkFile))
        }
        return true
    }

    suspend fun run(
        activity: AppCompatActivity,
        uiStore: UiStore,
        onUpdateBadgeChanged: (Boolean) -> Unit = {},
        showToast: suspend (text: CharSequence, duration: ToastDuration) -> Unit,
    ) {
        val appContext = activity.applicationContext
        manualPendingCount.incrementAndGet()
        try {
            silentJob?.let { activeSilent ->
                if (activeSilent.isActive) {
                    activeSilent.cancel()
                }
            }
            flowMutex.withLock {
                try {
                    showToast(activity.getText(R.string.app_update_checking), ToastDuration.Short)

                    val result = withContext(Dispatchers.IO) {
                        AppUpdate.cleanupObsoleteStagedApks(appContext)
                        AppUpdate.check(appContext)
                    }
                    uiStore.lastAppUpdateCheckAt = System.currentTimeMillis()
                    lastFailedAttemptAtMs = 0L

                    when (result) {
                        is AppUpdateCheckResult.UpToDate -> {
                            cachedAvailableKey = null
                            onUpdateBadgeChanged(false)
                            showToast(activity.getText(R.string.app_update_latest), ToastDuration.Long)
                        }
                        is AppUpdateCheckResult.Available -> {
                            val key = AppUpdatePolicy.versionKey(result.remote.versionCode, result.remote.versionName)
                            cachedAvailableKey = key
                            onUpdateBadgeChanged(true)
                            val stagedApk = withContext(Dispatchers.IO) {
                                AppUpdate.findStagedApk(appContext, result.remote)
                            }
                            promptAndInstall(activity, uiStore, result, key, stagedApk, onUpdateBadgeChanged, showToast)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    showToast(
                        activity.getString(
                            R.string.app_update_failed,
                            e.message ?: e.javaClass.simpleName,
                        ),
                        ToastDuration.Long,
                    )
                }
            }
        } finally {
            manualPendingCount.decrementAndGet()
        }
    }

    suspend fun runSilentIfDue(
        activity: AppCompatActivity,
        uiStore: UiStore,
        onUpdateBadgeChanged: (Boolean) -> Unit,
        showToast: suspend (text: CharSequence, duration: ToastDuration) -> Unit,
    ) {
        if (manualPendingCount.get() > 0 || !flowMutex.tryLock()) return
        val appContext = activity.applicationContext
        try {
            if (manualPendingCount.get() > 0) return

            // Clean any obsolete APK caches left over from an earlier upgrade.
            withContext(Dispatchers.IO) {
                AppUpdate.cleanupObsoleteStagedApks(appContext)
            }

            // Re-light badge if a valid newer APK is already staged on disk.
            val existingStaged = withContext(Dispatchers.IO) {
                AppUpdate.findAnyNewerStagedApk(appContext)
            }
            if (existingStaged != null) {
                val (meta, _) = existingStaged
                if (!AppUpdatePolicy.isIgnored(uiStore.ignoredAppUpdateVersion, meta.versionCode, meta.versionName)) {
                    cachedAvailableKey = AppUpdatePolicy.versionKey(meta.versionCode, meta.versionName)
                    onUpdateBadgeChanged(true)
                }
            }

            val nowMs = System.currentTimeMillis()
            if (!AppUpdatePolicy.shouldRunAutoCheck(
                    enabled = uiStore.autoCheckAppUpdate,
                    lastSuccessAtMs = uiStore.lastAppUpdateCheckAt,
                    lastFailureAtMs = lastFailedAttemptAtMs,
                    nowMs = nowMs,
                )
            ) {
                return
            }

            coroutineScope {
                silentJob = coroutineContext[Job]
                val result = withContext(Dispatchers.IO) {
                    AppUpdate.check(appContext)
                }
                uiStore.lastAppUpdateCheckAt = System.currentTimeMillis()
                lastFailedAttemptAtMs = 0L

                when (result) {
                    is AppUpdateCheckResult.UpToDate -> {
                        cachedAvailableKey = null
                        onUpdateBadgeChanged(false)
                    }
                    is AppUpdateCheckResult.Available -> {
                        val key = AppUpdatePolicy.versionKey(result.remote.versionCode, result.remote.versionName)
                        cachedAvailableKey = key

                        val ignoredKey = uiStore.ignoredAppUpdateVersion
                        if (AppUpdatePolicy.isIgnored(ignoredKey, result.remote.versionCode, result.remote.versionName)) {
                            onUpdateBadgeChanged(false)
                            return@coroutineScope
                        }

                        onUpdateBadgeChanged(true)

                        val canPrefetch = AppUpdatePolicy.shouldAutoPrefetch(
                            autoCheckEnabled = uiStore.autoCheckAppUpdate,
                            autoDownloadEnabled = uiStore.autoDownloadAppUpdate,
                            isMeteredNetwork = isMeteredNetwork(appContext),
                            ignoredKey = ignoredKey,
                            remoteVersionCode = result.remote.versionCode,
                            remoteVersionName = result.remote.versionName,
                        )
                        if (!canPrefetch) {
                            return@coroutineScope
                        }

                        val stagedApk = withContext(Dispatchers.IO) {
                            AppUpdate.findStagedApk(appContext, result.remote)
                                ?: AppUpdate.download(appContext, result.remote)
                        }
                        if (stagedApk.exists() && uiStore.promptedReadyAppUpdateVersion != key) {
                            uiStore.promptedReadyAppUpdateVersion = key
                            notifyStagedUpdateReady(appContext, result.remote.versionName)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lastFailedAttemptAtMs = System.currentTimeMillis()
            Log.i(TAG, "Silent update check/prefetch skipped due to error: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            silentJob = null
            flowMutex.unlock()
        }
    }

    private suspend fun promptAndInstall(
        activity: AppCompatActivity,
        uiStore: UiStore,
        result: AppUpdateCheckResult.Available,
        versionKey: String,
        stagedApk: File?,
        onUpdateBadgeChanged: (Boolean) -> Unit,
        showToast: suspend (text: CharSequence, duration: ToastDuration) -> Unit,
    ) {
        when (confirmDownloadOrInstall(activity, result, stagedApk != null)) {
            ConfirmAction.Later -> return
            ConfirmAction.IgnoreVersion -> {
                uiStore.ignoredAppUpdateVersion = versionKey
                onUpdateBadgeChanged(false)
                return
            }
            ConfirmAction.DownloadOrInstall -> Unit
        }

        if (!AppUpdate.canInstall(activity)) {
            showToast(
                activity.getText(R.string.app_update_need_permission),
                ToastDuration.Long,
            )
            activity.startActivity(AppUpdate.unknownSourcesSettingsIntent(activity))
            return
        }

        val appContext = activity.applicationContext
        try {
            val apk = if (stagedApk != null && stagedApk.exists()) {
                stagedApk
            } else {
                showToast(
                    activity.getText(R.string.app_update_downloading),
                    ToastDuration.Long,
                )
                withContext(Dispatchers.IO) {
                    AppUpdate.download(appContext, result.remote)
                }
            }
            if (!activity.isFinishing && !activity.isDestroyed) {
                activity.startActivity(AppUpdate.installIntent(appContext, apk))
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            showToast(
                activity.getString(
                    R.string.app_update_failed,
                    e.message ?: e.javaClass.simpleName,
                ),
                ToastDuration.Long,
            )
        }
    }

    private suspend fun confirmDownloadOrInstall(
        activity: AppCompatActivity,
        result: AppUpdateCheckResult.Available,
        alreadyStaged: Boolean,
    ): ConfirmAction {
        return withContext(Dispatchers.Main) {
            if (activity.isFinishing || activity.isDestroyed) {
                return@withContext ConfirmAction.Later
            }
            suspendCancellableCoroutine { cont ->
                val titleRes = if (alreadyStaged) {
                    R.string.app_update_ready_title
                } else {
                    R.string.app_update_available_title
                }
                val messageRes = if (alreadyStaged) {
                    R.string.app_update_ready_message
                } else {
                    R.string.app_update_available_message
                }
                val positiveRes = if (alreadyStaged) {
                    R.string.app_update_install_now
                } else {
                    R.string.app_update_download_install
                }
                val dialog = AlertDialog.Builder(activity)
                    .setTitle(titleRes)
                    .setMessage(
                        activity.getString(
                            messageRes,
                            result.currentVersionName,
                            result.remote.versionName,
                        ),
                    )
                    .setPositiveButton(positiveRes) { _, _ ->
                        if (cont.isActive) cont.resume(ConfirmAction.DownloadOrInstall)
                    }
                    .setNegativeButton(R.string.app_update_later) { _, _ ->
                        if (cont.isActive) cont.resume(ConfirmAction.Later)
                    }
                    .setNeutralButton(R.string.app_update_ignore_version) { _, _ ->
                        if (cont.isActive) cont.resume(ConfirmAction.IgnoreVersion)
                    }
                    .setOnCancelListener {
                        if (cont.isActive) cont.resume(ConfirmAction.Later)
                    }
                    .create()

                dialog.setOnDismissListener {
                    if (cont.isActive) cont.resume(ConfirmAction.Later)
                }
                cont.invokeOnCancellation {
                    runCatching { dialog.dismiss() }
                }
                dialog.show()
            }
        }
    }
}
