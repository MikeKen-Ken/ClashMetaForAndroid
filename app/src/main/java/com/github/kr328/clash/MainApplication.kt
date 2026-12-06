package com.github.kr328.clash

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.Process
import com.github.kr328.clash.common.Global
import com.github.kr328.clash.common.compat.applySimplifiedChinese
import com.github.kr328.clash.common.compat.currentProcessName
import com.github.kr328.clash.common.compat.wrapSimplifiedChinese
import com.github.kr328.clash.common.log.DiagFileLog
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.remote.Remote
import com.github.kr328.clash.service.util.sendServiceRecreated


@Suppress("unused")
class MainApplication : Application() {
    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base?.wrapSimplifiedChinese())

        Global.init(this)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        val localized = Configuration(newConfig).apply { applySimplifiedChinese() }
        super.onConfigurationChanged(localized)
    }

    override fun onCreate() {
        super.onCreate()

        val processName = currentProcessName

        DiagFileLog.init(this, processName)
        DiagFileLog.installCrashHandler(processName)
        Log.diag("App", "Process started: $processName (pid=${Process.myPid()})")

        if (processName == packageName) {
            Remote.launch()
        } else {
            sendServiceRecreated()
        }
    }

    fun finalize() {
        Global.destroy()
    }
}
