package com.github.kr328.clash.common.log

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

class RollingLogSink(
    val activeFile: File,
    val backupFile: File,
    val maxBytes: Long = DiagFileLog.MAX_FILE_BYTES,
) {
    @Synchronized
    fun append(line: String) {
        try {
            activeFile.parentFile?.mkdirs()
            val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
            if (activeFile.exists() && activeFile.length() + bytes.size > maxBytes) {
                if (backupFile.exists()) {
                    backupFile.delete()
                }
                if (!activeFile.renameTo(backupFile)) {
                    FileOutputStream(activeFile, false).use { it.flush() }
                }
            }
            FileOutputStream(activeFile, true).use { out ->
                out.write(bytes)
                out.flush()
            }
        } catch (_: Throwable) {
            // Never let diagnostic logging crash the app
        }
    }
}

object DiagFileLog {
    const val MAX_FILE_BYTES = 256L * 1024L
    private const val MAX_QUEUE_SIZE = 256

    private val initialized = AtomicBoolean(false)
    private val crashHandlerInstalled = AtomicBoolean(false)
    private val queue = ArrayBlockingQueue<String>(MAX_QUEUE_SIZE)

    @Volatile
    private var sink: RollingLogSink? = null

    private val timeFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }

    fun sanitizeProcessSuffix(processName: String): String {
        val raw = processName.substringAfter(':', "main")
        val sanitized = raw.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        return sanitized.ifEmpty { "main" }
    }

    fun init(context: Context, processName: String) {
        if (!initialized.compareAndSet(false, true)) return
        val dir = runCatching { context.getExternalFilesDir("logs") }.getOrNull()
            ?: File(context.filesDir, "logs")
        runCatching { dir.mkdirs() }
        val suffix = sanitizeProcessSuffix(processName)
        val localSink = RollingLogSink(
            activeFile = File(dir, "app-diag-$suffix.log"),
            backupFile = File(dir, "app-diag-$suffix.log.1"),
            maxBytes = MAX_FILE_BYTES,
        )
        sink = localSink
        Thread(
            {
                while (true) {
                    try {
                        val line = queue.take()
                        localSink.append(line)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@Thread
                    } catch (_: Throwable) {
                        // Keep writer thread alive
                    }
                }
            },
            "DiagLogWriter-$suffix",
        ).apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    fun installCrashHandler(processName: String) {
        if (!crashHandlerInstalled.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                flushPendingAndWriteSync(
                    level = 'F',
                    tag = "UncaughtException",
                    message = "Process=$processName thread=${thread.name}",
                    throwable = throwable,
                )
            } catch (_: Throwable) {
                // Best effort only before delegating
            } finally {
                previous?.uncaughtException(thread, throwable)
            }
        }
    }

    fun record(level: Char, tag: String, message: String, throwable: Throwable? = null) {
        if (sink == null) return
        val line = formatLine(level, tag, message, throwable)
        if (!queue.offer(line)) {
            queue.poll()
            queue.offer(line)
        }
    }

    fun flushPendingAndWriteSync(
        level: Char,
        tag: String,
        message: String,
        throwable: Throwable? = null,
    ) {
        val localSink = sink ?: return
        while (true) {
            val pending = queue.poll() ?: break
            localSink.append(pending)
        }
        localSink.append(formatLine(level, tag, message, throwable))
    }

    internal fun formatLine(
        level: Char,
        tag: String,
        message: String,
        throwable: Throwable?,
    ): String {
        val ts = timeFormat.get()!!.format(Date())
        val base = "$ts [$level] [$tag] $message"
        if (throwable == null) return base
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        return "$base\n${sw.toString().trimEnd()}"
    }
}
