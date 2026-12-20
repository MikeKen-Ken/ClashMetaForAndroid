package com.github.kr328.clash.service

import android.content.ComponentCallbacks2
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.service.clash.clashRuntime
import com.github.kr328.clash.service.clash.module.*
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.cancelAndJoinBlocking
import com.github.kr328.clash.service.util.sendClashStarted
import com.github.kr328.clash.service.util.sendClashStopped
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

class ClashService : BaseService() {
    private val self: ClashService
        get() = this

    private var reason: String? = null
    private var selfStarted: Boolean = false
    private val lastTrimGcAtMs = AtomicLong(0L)

    private val runtime = clashRuntime {
        val store = ServiceStore(self)

        val close = install(CloseModule(self))
        val config = install(ConfigurationModule(self))
        val network = install(NetworkObserveModule(self))

        if (store.dynamicNotification)
            install(DynamicNotificationModule(self))
        else
            install(StaticNotificationModule(self))

        install(AppListCacheModule(self))
        install(TimeZoneModule(self))
        install(SuspendModule(self))
        install(HealthCheckNotificationModule(self))
        install(ConnectivityAutoMergeModule(self))
        install(RuntimeYamlAutoDownloadModule(self))

        try {
            while (isActive) {
                val quit = select<Boolean> {
                    close.onEvent {
                        true
                    }
                    config.onEvent {
                        reason = it.message

                        true
                    }
                    network.onEvent { snapshot ->
                        snapshot.notifyCore()
                        false
                    }
                }

                if (quit) break
            }
        } catch (e: Exception) {
            Log.e("Create clash runtime: ${e.message}", e)

            reason = e.message
        } finally {
            withContext(NonCancellable) {
                stopSelf()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        if (StatusProvider.serviceRunning) {
            StaticNotificationModule.createNotificationChannel(this)
            StaticNotificationModule.notifyLoadingNotification(this)
            return stopSelf()
        }

        selfStarted = true
        StatusProvider.serviceRunning = true

        StaticNotificationModule.createNotificationChannel(this)
        StaticNotificationModule.notifyLoadingNotification(this)
        HealthCheckNotificationModule.createNotificationChannel(this)

        runtime.launch()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        sendClashStarted()

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        return Binder()
    }

    override fun onDestroy() {
        if (selfStarted) {
            StatusProvider.serviceRunning = false

            sendClashStopped(reason)

            cancelAndJoinBlocking()

            Log.i("ClashService destroyed: ${reason ?: "successfully"}")
        }

        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)

        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL &&
            level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            val now = SystemClock.elapsedRealtime()
            val last = lastTrimGcAtMs.get()
            if ((last == 0L || now - last >= TRIM_GC_COOLDOWN_MS) &&
                lastTrimGcAtMs.compareAndSet(last, now)
            ) {
                runtime.requestGc()
            }
        }
    }

    companion object {
        private const val TRIM_GC_COOLDOWN_MS = 60_000L
    }
}
