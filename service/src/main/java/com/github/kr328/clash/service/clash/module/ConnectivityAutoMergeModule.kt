package com.github.kr328.clash.service.clash.module

import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.os.PowerManager
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.service.PreferenceProvider
import com.github.kr328.clash.service.connectivitysync.ConnectivityStatsSync
import com.github.kr328.clash.service.connectivitysync.ConnectivitySyncBackoff
import com.github.kr328.clash.service.connectivitysync.ConnectivitySyncSettings
import com.github.kr328.clash.service.connectivitysync.ConnectivitySyncStatus
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext

private val CONNECTIVITY_MERGE_WATCH_KEYS = setOf(
    "connectivity_webdav_url",
    "connectivity_webdav_username",
    "connectivity_webdav_password",
    "connectivity_sync_interval_hours",
    "connectivity_sync_settings_ready",
)

/** Merges connectivity statistics on the saved interval for as long as this service is running. */
class ConnectivityAutoMergeModule(service: Service) : Module<Unit>(service) {
    override suspend fun run() {
        ConnectivitySyncStatus.currentJson(service)
        val prefs = PreferenceProvider.createSharedPreferencesFromContext(service)
        val configChanged = Channel<Unit>(Channel.CONFLATED)
        val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key in CONNECTIVITY_MERGE_WATCH_KEYS) {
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
                val nextDelayMs = runOnce()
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
            }
        }
    }

    private suspend fun runOnce(): Long? {
        return try {
            val store = ServiceStore(service)
            ConnectivitySyncSettings.ensureMigrated(service, store)
            val url = store.connectivityWebdavUrl
            val username = store.connectivityWebdavUsername
            val passwordStored = store.connectivityWebdavPasswordStored
            val intervalHours = store.connectivitySyncIntervalHours.coerceIn(1, 168)
            ConnectivitySyncBackoff.rememberRaw(url, username, passwordStored, intervalHours)
            if (!ConnectivityStatsSync.isConfiguredRaw(url, username, passwordStored)) return null
            val now = System.currentTimeMillis()
            val lastSync = ConnectivityStatsSync.lastSyncAt(service)
            val dueDelayMs = ConnectivityStatsSync.remainingDelayMs(lastSync, intervalHours, now)
            if (dueDelayMs > 0L) return dueDelayMs
            val backoffDelayMs = ConnectivitySyncBackoff.remainingDelayMs(now)
            if (backoffDelayMs > 0L) return backoffDelayMs
            val settings = ConnectivitySyncSettings.from(store)
            if (!ConnectivityStatsSync.isConfigured(settings)) return null
            val result = ConnectivityStatsSync.merge(service, settings)
            Log.diag(
                "Sync",
                "auto merge ok: pulled=${result.pulled.size}, skipped=${result.skipped.size}, proxies=${result.proxyCount}",
            )
            intervalHours.toLong() * 60L * 60L * 1000L
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w("Automatic connectivity merge failed: ${error.message}", error)
            val now = System.currentTimeMillis()
            ConnectivitySyncBackoff.noteFailure(now)
            ConnectivitySyncBackoff.remainingDelayMs(now).coerceAtLeast(1_000L)
        }
    }
}
