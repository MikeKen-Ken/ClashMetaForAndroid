package com.github.kr328.clash.connectivitysync

import android.content.Context
import com.github.kr328.clash.common.Global
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.service.connectivitysync.publishConnectivitySyncSettings
import com.github.kr328.clash.service.runtimeyaml.publishRuntimeYamlAutoDownloadInterval
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Copies WebDAV settings into the VPN process. The background service cannot trust the UI
 * preference file, and the connectivity merge and runtime YAML timers live in that process.
 */
object ConnectivitySyncSettingsMirror {
    private const val PUSH_INTERVAL_MS = 15_000L

    private data class Snapshot(
        val url: String,
        val username: String,
        val password: String,
        val syncIntervalHours: Int,
        val runtimeYamlIntervalHours: Int,
        val runtimeYamlFilterUdp: Boolean,
    )

    @Volatile
    private var visible = false
    private var job: Job? = null
    private val pushMutex = Mutex()
    @Volatile
    private var lastPushed: Snapshot? = null

    fun onAppVisibleChanged(context: Context, visible: Boolean) {
        this.visible = visible
        if (!visible) {
            job?.cancel()
            job = null
            return
        }
        if (job?.isActive == true) return
        val appContext = context.applicationContext
        job = Global.launch(Dispatchers.IO) {
            while (isActive && this@ConnectivitySyncSettingsMirror.visible) {
                pushSync(appContext)
                delay(PUSH_INTERVAL_MS)
            }
        }
    }

    fun push(context: Context) {
        val appContext = context.applicationContext
        Global.launch(Dispatchers.IO) {
            pushSync(appContext)
        }
    }

    suspend fun pushNow(context: Context) {
        val appContext = context.applicationContext
        withContext(Dispatchers.IO) {
            pushSync(appContext)
        }
    }

    private suspend fun pushSync(context: Context) {
        pushMutex.withLock {
            val ui = UiStore(context)
            val current = Snapshot(
                url = ui.webdavUrl,
                username = ui.webdavUsername,
                password = ui.webdavPassword,
                syncIntervalHours = ui.connectivitySyncIntervalHours,
                runtimeYamlIntervalHours = ui.runtimeYamlAutoDownloadIntervalHours,
                runtimeYamlFilterUdp = ui.runtimeYamlFilterUdp,
            )
            if (current == lastPushed) return
            val service = ServiceStore(context)
            service.publishConnectivitySyncSettings(
                url = current.url,
                username = current.username,
                password = current.password,
                intervalHours = current.syncIntervalHours,
            )
            service.publishRuntimeYamlAutoDownloadInterval(current.runtimeYamlIntervalHours)
            service.runtimeYamlFilterUdp = current.runtimeYamlFilterUdp
            lastPushed = current
        }
    }
}
