package com.github.kr328.clash.common.log

import android.content.Context
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class RollingLogSink(
    val activeFile: File,
    val backupFile: File,
    val maxBytes: Long = DiagFileLog.MAX_FILE_BYTES,
) {
    private var stream: BufferedOutputStream? = null
    private var currentBytes: Long = -1L

    private fun ensureStream(): BufferedOutputStream {
        stream?.let { return it }
        activeFile.parentFile?.mkdirs()
        currentBytes = if (activeFile.exists()) activeFile.length() else 0L
        val opened = BufferedOutputStream(FileOutputStream(activeFile, true), 4096)
        stream = opened
        return opened
    }

    private fun closeStreamLocked() {
        try {
            stream?.flush()
        } catch (_: Throwable) {
        }
        try {
            stream?.close()
        } catch (_: Throwable) {
        }
        stream = null
    }

    @Synchronized
    fun append(line: String, flushNow: Boolean = true) {
        try {
            val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
            var out = ensureStream()
            if (currentBytes > 0L && currentBytes + bytes.size > maxBytes) {
                closeStreamLocked()
                if (backupFile.exists()) {
                    backupFile.delete()
                }
                if (!activeFile.renameTo(backupFile)) {
                    FileOutputStream(activeFile, false).use { it.flush() }
                }
                currentBytes = 0L
                out = ensureStream()
            }
            out.write(bytes)
            currentBytes += bytes.size
            if (flushNow) {
                out.flush()
            }
        } catch (_: Throwable) {
            closeStreamLocked()
            // Never let diagnostic logging crash the app
        }
    }

    @Synchronized
    fun flush() {
        try {
            stream?.flush()
        } catch (_: Throwable) {
            closeStreamLocked()
        }
    }

    @Synchronized
    fun close() {
        closeStreamLocked()
    }
}

object DiagFileLog {
    const val MAX_FILE_BYTES = 256L * 1024L
    private const val MAX_QUEUE_SIZE = 256
    private const val MAX_BATCH_SIZE = 64

    private data class QueuedEntry(
        val timestampMs: Long,
        val level: Char,
        val tag: String,
        val message: String,
        val throwable: Throwable?,
    )

    private val initialized = AtomicBoolean(false)
    private val crashHandlerInstalled = AtomicBoolean(false)
    private val queue = ArrayBlockingQueue<QueuedEntry>(MAX_QUEUE_SIZE)
    private val droppedCount = AtomicInteger(0)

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
                        val first = queue.take()
                        drainDroppedNotice(droppedCount)?.let { notice ->
                            localSink.append(notice, flushNow = false)
                        }
                        localSink.append(formatEntry(first), flushNow = false)
                        var batchCount = 1
                        while (batchCount < MAX_BATCH_SIZE) {
                            val next = queue.poll() ?: break
                            localSink.append(formatEntry(next), flushNow = false)
                            batchCount++
                        }
                        localSink.flush()
                    } catch (_: InterruptedException) {
                        localSink.flush()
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
        val entry = QueuedEntry(
            timestampMs = System.currentTimeMillis(),
            level = level,
            tag = tag,
            message = message,
            throwable = throwable,
        )
        if (!queue.offer(entry)) {
            if (queue.poll() != null) {
                droppedCount.incrementAndGet()
            }
            if (!queue.offer(entry)) {
                droppedCount.incrementAndGet()
            }
        }
    }

    fun flushPendingAndWriteSync(
        level: Char,
        tag: String,
        message: String,
        throwable: Throwable? = null,
    ) {
        val localSink = sink ?: return
        drainDroppedNotice(droppedCount)?.let { notice ->
            localSink.append(notice, flushNow = false)
        }
        while (true) {
            val pending = queue.poll() ?: break
            localSink.append(formatEntry(pending), flushNow = false)
        }
        localSink.append(formatLine(level, tag, message, throwable), flushNow = true)
    }

    fun drainDroppedNotice(dropped: AtomicInteger): String? {
        val count = dropped.getAndSet(0)
        if (count <= 0) return null
        return formatLine('W', "DiagFileLog", "Dropped $count queued diagnostic log lines", null)
    }

    private fun formatEntry(entry: QueuedEntry): String =
        formatLineAt(entry.timestampMs, entry.level, entry.tag, entry.message, entry.throwable)

    internal fun formatLine(
        level: Char,
        tag: String,
        message: String,
        throwable: Throwable?,
    ): String = formatLineAt(System.currentTimeMillis(), level, tag, message, throwable)

    private fun formatLineAt(
        timestampMs: Long,
        level: Char,
        tag: String,
        message: String,
        throwable: Throwable?,
    ): String {
        val ts = timeFormat.get()!!.format(Date(timestampMs))
        val base = "$ts [$level] [$tag] $message"
        if (throwable == null) return base
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        return "$base\n${sw.toString().trimEnd()}"
    }
}
