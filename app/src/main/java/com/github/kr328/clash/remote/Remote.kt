package com.github.kr328.clash.remote

import android.content.Context
import android.content.Intent
import com.github.kr328.clash.ApkBrokenActivity
import com.github.kr328.clash.AppCrashedActivity
import com.github.kr328.clash.BaseActivity
import com.github.kr328.clash.common.Global
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.connectivitysync.ConnectivitySyncSettingsMirror
import com.github.kr328.clash.store.AppStore
import com.github.kr328.clash.util.ApplicationObserver
import com.github.kr328.clash.util.verifyApk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object Remote {
    val broadcasts: Broadcasts = Broadcasts(Global.application)
    val service: Service = Service(Global.application) {
        Global.launch(Dispatchers.Main.immediate) {
            ApplicationObserver.createdActivities.forEach { activity ->
                (activity as? BaseActivity<*>)?.finishImmediate() ?: activity.finish()
            }

            val intent = AppCrashedActivity::class.intent
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

            Global.application.startActivity(intent)
        }
    }

    private val visible = Channel<Boolean>(Channel.CONFLATED)

    fun launch() {
        ApplicationObserver.attach(Global.application)

        ApplicationObserver.onVisibleChanged {
            if(it) {
                Log.diag("Lifecycle", "App becomes visible")
                service.setAppVisible(true)
                broadcasts.register()
            }
            else {
                Log.diag("Lifecycle", "App becomes invisible")
                service.setAppVisible(false)
                broadcasts.unregister()
            }
            ConnectivitySyncSettingsMirror.onAppVisibleChanged(Global.application, it)
        }

        Global.launch(Dispatchers.IO) {
            verifyApp()
        }
    }

    private suspend fun verifyApp() {
        val context = Global.application
        val store = AppStore(context)
        val updatedAt = getLastUpdated(context)

        if (store.updatedAt != updatedAt) {
            if (!context.verifyApk()) {
                withContext(Dispatchers.Main) {
                    ApplicationObserver.createdActivities.forEach { activity ->
                        (activity as? BaseActivity<*>)?.finishImmediate() ?: activity.finish()
                    }

                    val intent = ApkBrokenActivity::class.intent
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

                    context.startActivity(intent)
                }
                return
            } else {
                store.updatedAt = updatedAt
            }
        }
    }

    private fun getLastUpdated(context: Context): Long {
        return context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
    }
}