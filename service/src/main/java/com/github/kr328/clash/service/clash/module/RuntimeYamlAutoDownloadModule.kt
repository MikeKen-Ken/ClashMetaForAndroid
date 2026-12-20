package com.github.kr328.clash.service.clash.module

import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.service.PreferenceProvider
import com.github.kr328.clash.service.ProfileManager
import com.github.kr328.clash.service.runtimeyaml.RuntimeYamlAutoDownload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val RUNTIME_YAML_WATCH_KEYS = setOf(
    "connectivity_webdav_url",
    "connectivity_webdav_username",
    "connectivity_webdav_password",
    "runtime_yaml_auto_download_interval_hours",
    "connectivity_sync_settings_ready",
)

/** Downloads the shared runtime YAML on its interval for as long as this service is running. */
class RuntimeYamlAutoDownloadModule(service: Service) : Module<Unit>(service) {
    override suspend fun run() {
        val profiles = ProfileManager(service)
        val prefs = PreferenceProvider.createSharedPreferencesFromContext(service)
        val configChanged = Channel<Unit>(Channel.CONFLATED)
        val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key in RUNTIME_YAML_WATCH_KEYS) {
                configChanged.trySend(Unit)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        val screenToggle = receiveBroadcast(requireSelf = false, capacity = Channel.CONFLATED) {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        val powerManager = service.getSystemService<PowerManager>()
        var screenInteractive = powerManager?.isInteractive ?: true
        try {
            while (true) {
                val nextDelayMs = runOnce(profiles)
                screenInteractive = awaitScheduledWakeup(
                    delayMs = nextDelayMs,
                    screenInteractive = powerManager?.isInteractive ?: screenInteractive,
                    configChanged = configChanged,
                    screenToggle = screenToggle,
                )
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { prefs.unregisterOnSharedPreferenceChangeListener(prefListener) }
                configChanged.close()
                profiles.cancel()
            }
        }
    }

    private suspend fun runOnce(profiles: ProfileManager): Long? {
        return try {
            RuntimeYamlAutoDownload.runOnce(service, profiles)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Log.w("Automatic runtime YAML download failed: ${error.message}", error)
            60_000L
        }
    }
}

internal suspend fun awaitScheduledWakeup(
    delayMs: Long?,
    screenInteractive: Boolean,
    configChanged: ReceiveChannel<Unit>,
    screenToggle: ReceiveChannel<Intent>,
): Boolean {
    var interactive = screenInteractive
    // Disabled/unconfigured, or paused while screen is off and not overdue: wait without a timer.
    if (delayMs == null || (delayMs > 0L && !interactive)) {
        while (true) {
            val wake = select<Boolean> {
                configChanged.onReceive { true }
                screenToggle.onReceive { intent ->
                    interactive = intent.action != Intent.ACTION_SCREEN_OFF
                    interactive
                }
            }
            if (wake) return interactive
        }
    }

    var remaining = delayMs.coerceAtLeast(1_000L)
    while (remaining > 0L) {
        if (!interactive) {
            while (true) {
                val wake = select<Boolean> {
                    configChanged.onReceive { true }
                    screenToggle.onReceive { intent ->
                        interactive = intent.action != Intent.ACTION_SCREEN_OFF
                        interactive
                    }
                }
                if (wake) return interactive
            }
        }
        val startedAt = SystemClock.elapsedRealtime()
        val event = withTimeoutOrNull(remaining) {
            select<Int> {
                configChanged.onReceive { 1 }
                screenToggle.onReceive { intent ->
                    interactive = intent.action != Intent.ACTION_SCREEN_OFF
                    if (interactive) 2 else 3
                }
            }
        }
        when (event) {
            null, 1, 2 -> return interactive
            3 -> remaining = (remaining - (SystemClock.elapsedRealtime() - startedAt)).coerceAtLeast(0L)
        }
    }
    return interactive
}
