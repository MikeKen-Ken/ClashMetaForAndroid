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
import com.github.kr328.clash.common.log.RollingLogSink
import com.github.kr328.clash.remote.Remote
import com.github.kr328.clash.service.util.sendServiceRecreated
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean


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
        val appContext = applicationContext
        val startupMessage = "Process started: $processName (pid=${Process.myPid()})"
        val initLatch = CountDownLatch(1)
        val diagInitialized = AtomicBoolean(false)

        installEarlyCrashHandler(appContext, processName, initLatch, diagInitialized)
        Log.i("[App] $startupMessage")

        Thread(
            {
                try {
                    DiagFileLog.init(appContext, processName)
                    diagInitialized.set(true)
                    DiagFileLog.record('I', "App", startupMessage)
                } catch (_: Throwable) {
                    // Never let diagnostic logging break startup
                } finally {
                    initLatch.countDown()
                }
            },
            "DiagLogInit-${DiagFileLog.sanitizeProcessSuffix(processName)}",
        ).apply {
            isDaemon = true
            start()
        }

        if (processName == packageName) {
            Remote.launch()
        } else {
            sendServiceRecreated()
        }
    }

    private fun installEarlyCrashHandler(
        appContext: Context,
        processName: String,
        initLatch: CountDownLatch,
        diagInitialized: AtomicBoolean,
    ) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val ready = initLatch.await(DIAG_INIT_CRASH_WAIT_MS, TimeUnit.MILLISECONDS) &&
                    diagInitialized.get()
                if (ready) {
                    DiagFileLog.flushPendingAndWriteSync(
                        level = 'F',
                        tag = "UncaughtException",
                        message = "Process=$processName thread=${thread.name}",
                        throwable = throwable,
                    )
                } else {
                    writeFallbackCrashLog(appContext, processName, thread, throwable)
                }
            } catch (_: Throwable) {
                runCatching { writeFallbackCrashLog(appContext, processName, thread, throwable) }
            } finally {
                previous?.uncaughtException(thread, throwable)
            }
        }
    }

    private fun writeFallbackCrashLog(
        appContext: Context,
        processName: String,
        thread: Thread,
        throwable: Throwable,
    ) {
        val suffix = DiagFileLog.sanitizeProcessSuffix(processName)
        val dir = File(appContext.filesDir, "logs")
        val sink = RollingLogSink(
            activeFile = File(dir, "app-diag-$suffix.log"),
            backupFile = File(dir, "app-diag-$suffix.log.1"),
            maxBytes = DiagFileLog.MAX_FILE_BYTES,
        )
        try {
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            val sw = StringWriter()
            throwable.printStackTrace(PrintWriter(sw))
            sink.append(
                "$ts [F] [UncaughtException] Process=$processName thread=${thread.name}\n${sw.toString().trimEnd()}",
                flushNow = true,
            )
        } finally {
            sink.close()
        }
    }

    fun finalize() {
        Global.destroy()
    }

    private companion object {
        const val DIAG_INIT_CRASH_WAIT_MS = 1500L
    }
}
