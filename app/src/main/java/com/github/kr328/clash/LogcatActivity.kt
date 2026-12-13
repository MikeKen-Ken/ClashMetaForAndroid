package com.github.kr328.clash

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.net.Uri
import android.os.IBinder
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import com.github.kr328.clash.common.compat.startForegroundServiceCompat
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.common.util.fileName
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.core.model.LogMessage
import com.github.kr328.clash.design.LogcatDesign
import com.github.kr328.clash.design.dialog.withModelProgressBar
import com.github.kr328.clash.design.model.LogFile
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.log.LogcatFilter
import com.github.kr328.clash.log.LogcatReader
import com.github.kr328.clash.util.logsDir
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.OutputStreamWriter
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import com.github.kr328.clash.design.R

class LogcatActivity : BaseActivity<LogcatDesign>() {
    private var conn: ServiceConnection? = null

    override suspend fun main() {
        val fileName = intent?.fileName

        if (fileName != null) {
            val file = LogFile.parseFromFileName(fileName) ?: return showInvalid()

            return mainLocalFile(file)
        }

        return mainStreaming()
    }

    private suspend fun mainLocalFile(file: LogFile) {
        val messages = try {
            withContext(Dispatchers.IO) {
                LogcatReader(this@LogcatActivity, file).use { it.readAll() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("Fail to read log file ${file.fileName}: ${e.message}")
            return showInvalid()
        }

        val design = LogcatDesign(this, false)

        setContentDesign(design)

        design.patchMessages(messages, 0, messages.size)

        while (isActive) {
            when (design.requests.receive()) {
                LogcatDesign.Request.Delete -> {
                    withContext(Dispatchers.IO) {
                        logsDir.resolve(file.fileName).delete()
                    }

                    finish()
                }
                LogcatDesign.Request.Export -> {
                    val output = startActivityForResult(
                        ActivityResultContracts.CreateDocument("text/plain"),
                        file.fileName
                    )

                    if (output != null) {
                        try {
                            withContext(Dispatchers.IO) {
                                writeLogTo(messages, file, output)
                            }

                            design.showToast(R.string.file_exported, ToastDuration.Long)
                        } catch (e: Exception) {
                            design.showExceptionToast(e)
                        }
                    }
                }
                else -> Unit
            }
        }
    }

    private suspend fun mainStreaming() {
        val design = LogcatDesign(this, true)

        setContentDesign(design)

        startForegroundServiceCompat(LogcatService::class.intent)

        val logcat = try {
            bindLogcatService()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("Fail to bind LogcatService: ${e.message}")
            Toast.makeText(this, e.message ?: getString(R.string.error), Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val ticker = ticker(500)

        var initial = true

        while (isActive) {
            select<Unit> {
                events.onReceive {

                }
                design.requests.onReceive {
                    when (it) {
                        LogcatDesign.Request.Close -> {
                            conn?.let { runCatching { unbindService(it) } }
                            conn = null
                            stopService(LogcatService::class.intent)
                            startActivity(LogsActivity::class.intent)
                            finish()
                        }
                        else -> Unit
                    }
                }
                if (activityStarted) {
                    ticker.onReceive {
                        val snapshot = logcat.snapshot(initial) ?: return@onReceive

                        design.patchMessages(snapshot.messages, snapshot.removed, snapshot.appended)

                        initial = false
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        conn?.let { runCatching { unbindService(it) } }
        conn = null

        super.onDestroy()
    }

    private suspend fun bindLogcatService(): LogcatService {
        return suspendCancellableCoroutine { ctx ->
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    val srv = service?.queryLocalInterface("") as? LogcatService
                    if (srv == null) {
                        runCatching { unbindService(this) }
                        if (ctx.isActive) {
                            ctx.resumeWithException(IllegalStateException("LogcatService unavailable"))
                        }
                        return
                    }
                    if (!ctx.isActive) {
                        runCatching { unbindService(this) }
                        return
                    }
                    conn = this
                    ctx.resume(srv)
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    conn = null
                }
            }
            ctx.invokeOnCancellation {
                runCatching { unbindService(connection) }
                if (conn === connection) {
                    conn = null
                }
            }
            if (!bindService(LogcatService::class.intent, connection, Context.BIND_AUTO_CREATE)) {
                runCatching { unbindService(connection) }
                if (ctx.isActive) {
                    ctx.resumeWithException(IllegalStateException("Unable to bind LogcatService"))
                }
            }
        }
    }

    @Suppress("BlockingMethodInNonBlockingContext")
    private suspend fun writeLogTo(messages: List<LogMessage>, file: LogFile, uri: Uri) {
        val outputStream = contentResolver.openOutputStream(uri)
            ?: throw IllegalStateException("Unable to open output stream for $uri")
        LogcatFilter(OutputStreamWriter(outputStream, Charsets.UTF_8), this).use {
            withContext(Dispatchers.Main) {
                withModelProgressBar {
                    configure {
                        isIndeterminate = true
                        max = messages.size
                    }

                    withContext(Dispatchers.IO) {
                        it.writeHeader(file.date)

                        configure {
                            isIndeterminate = false
                            progress = 0
                        }

                        var lastProgressUpdateMs = SystemClock.elapsedRealtime()
                        messages.forEachIndexed { idx, msg ->
                            it.writeMessage(msg)

                            if ((idx and 127) == 0) {
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastProgressUpdateMs >= 50L) {
                                    lastProgressUpdateMs = now
                                    configure {
                                        progress = idx + 1
                                    }
                                }
                            }
                        }

                        configure {
                            progress = messages.size
                        }
                    }
                }
            }
        }
    }

    private fun showInvalid() {
        Toast.makeText(this, R.string.invalid_log_file, Toast.LENGTH_LONG).show()
    }
}