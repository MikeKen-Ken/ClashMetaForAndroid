package com.github.kr328.clash.log

import android.content.Context
import com.github.kr328.clash.core.model.LogMessage
import com.github.kr328.clash.design.model.LogFile
import com.github.kr328.clash.util.logsDir
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.InputStreamReader
import java.util.*

class LogcatReader(context: Context, file: LogFile) : AutoCloseable {
    private val reader = BufferedReader(
        InputStreamReader(FileInputStream(context.logsDir.resolve(file.fileName)), Charsets.UTF_8)
    )

    override fun close() {
        reader.close()
    }

    fun readAll(): List<LogMessage> {
        var lastTime = Date(0)
        return reader.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { line ->
                val parts = line.split(":", limit = 3)
                val parsedTime = parts.getOrNull(0)?.toLongOrNull()
                val time = parsedTime?.let { Date(it) } ?: lastTime
                val logMessage = if (parsedTime != null && parts.size >= 3) {
                    val level = LogMessage.Level.values().firstOrNull {
                        it.name.equals(parts[1], ignoreCase = true)
                    } ?: LogMessage.Level.Unknown
                    LogMessage(
                        time = time,
                        level = level,
                        message = unescapeSingleLine(parts[2])
                    )
                } else {
                    LogMessage(
                        time = time,
                        level = LogMessage.Level.Warning,
                        message = line
                    )
                }
                lastTime = time
                logMessage
            }
            .toList()
    }

    companion object {
        internal fun unescapeSingleLine(escaped: String): String {
            if (!escaped.contains(LogcatWriter.LINE_BREAK_MARKER)) return escaped
            return escaped.replace(LogcatWriter.LINE_BREAK_MARKER, '\n')
        }
    }
}