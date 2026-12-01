package com.github.kr328.clash.update

import android.util.Log
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.design.ui.ToastDuration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * 应用内「检查更新」交互流程（手动/静默检查 → 确认 → 下载 → 安装）。
 */
object AppUpdateFlow {
    private const val TAG = "AppUpdateFlow"

    private enum class ConfirmAction {
        Download,
        Later,
        IgnoreVersion,
    }

    @Volatile
    private var inProgress: Boolean = false

    @Volatile
    private var lastFailedAttemptAtMs: Long = 0L

    @Volatile
    private var promptedVersionKeyInSession: String? = null

    @Volatile
    private var cachedAvailableKey: String? = null

    fun hasCachedUpdate(uiStore: UiStore): Boolean {
        val cached = cachedAvailableKey ?: return false
        return cached.isNotBlank() && cached != uiStore.ignoredAppUpdateVersion
    }

    suspend fun run(
        activity: AppCompatActivity,
        uiStore: UiStore,
        onUpdateBadgeChanged: (Boolean) -> Unit = {},
        showToast: suspend (text: CharSequence, duration: ToastDuration) -> Unit,
    ) {
        if (inProgress) return
        inProgress = true
        try {
            showToast(activity.getText(R.string.app_update_checking), ToastDuration.Short)

            val result = withContext(Dispatchers.IO) {
                AppUpdate.check(activity)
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
                    promptAndInstall(activity, uiStore, result, key, onUpdateBadgeChanged, showToast)
                }
            }
        } catch (e: Exception) {
            showToast(
                activity.getString(
                    R.string.app_update_failed,
                    e.message ?: e.javaClass.simpleName,
                ),
                ToastDuration.Long,
            )
        } finally {
            inProgress = false
        }
    }

    suspend fun runSilentIfDue(
        activity: AppCompatActivity,
        uiStore: UiStore,
        onUpdateBadgeChanged: (Boolean) -> Unit,
        showToast: suspend (text: CharSequence, duration: ToastDuration) -> Unit,
    ) {
        if (inProgress) return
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

        inProgress = true
        try {
            val result = withContext(Dispatchers.IO) {
                AppUpdate.check(activity)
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
                        return
                    }

                    onUpdateBadgeChanged(true)

                    val canPrompt = !activity.isFinishing && !activity.isDestroyed &&
                        AppUpdatePolicy.shouldShowAutoPrompt(
                            ignoredKey = ignoredKey,
                            promptedInSessionKey = promptedVersionKeyInSession,
                            versionCode = result.remote.versionCode,
                            versionName = result.remote.versionName,
                        )
                    if (!canPrompt) return

                    promptedVersionKeyInSession = key
                    promptAndInstall(activity, uiStore, result, key, onUpdateBadgeChanged, showToast)
                }
            }
        } catch (e: Exception) {
            lastFailedAttemptAtMs = System.currentTimeMillis()
            Log.i(TAG, "Silent update check skipped due to error: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            inProgress = false
        }
    }

    private suspend fun promptAndInstall(
        activity: AppCompatActivity,
        uiStore: UiStore,
        result: AppUpdateCheckResult.Available,
        versionKey: String,
        onUpdateBadgeChanged: (Boolean) -> Unit,
        showToast: suspend (text: CharSequence, duration: ToastDuration) -> Unit,
    ) {
        when (confirmDownload(activity, result)) {
            ConfirmAction.Later -> return
            ConfirmAction.IgnoreVersion -> {
                uiStore.ignoredAppUpdateVersion = versionKey
                onUpdateBadgeChanged(false)
                return
            }
            ConfirmAction.Download -> Unit
        }

        if (!AppUpdate.canInstall(activity)) {
            showToast(
                activity.getText(R.string.app_update_need_permission),
                ToastDuration.Long,
            )
            activity.startActivity(AppUpdate.unknownSourcesSettingsIntent(activity))
            return
        }

        try {
            showToast(
                activity.getText(R.string.app_update_downloading),
                ToastDuration.Long,
            )
            val apk = withContext(Dispatchers.IO) {
                AppUpdate.download(activity, result.remote)
            }
            activity.startActivity(AppUpdate.installIntent(activity, apk))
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

    private suspend fun confirmDownload(
        activity: AppCompatActivity,
        result: AppUpdateCheckResult.Available,
    ): ConfirmAction {
        return withContext(Dispatchers.Main) {
            if (activity.isFinishing || activity.isDestroyed) {
                return@withContext ConfirmAction.Later
            }
            suspendCancellableCoroutine { cont ->
                val dialog = AlertDialog.Builder(activity)
                    .setTitle(R.string.app_update_available_title)
                    .setMessage(
                        activity.getString(
                            R.string.app_update_available_message,
                            result.currentVersionName,
                            result.remote.versionName,
                        ),
                    )
                    .setPositiveButton(R.string.app_update_download_install) { _, _ ->
                        if (cont.isActive) cont.resume(ConfirmAction.Download)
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

                cont.invokeOnCancellation {
                    dialog.dismiss()
                }
                dialog.show()
            }
        }
    }
}
