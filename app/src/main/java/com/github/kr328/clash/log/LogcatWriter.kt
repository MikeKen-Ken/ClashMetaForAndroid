package com.github.kr328.clash.log

import android.content.Context
import com.github.kr328.clash.core.model.LogMessage
import com.github.kr328.clash.design.model.LogFile
import com.github.kr328.clash.util.logsDir
import java.io.BufferedWriter
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.Locale

class LogcatWriter(context: Context) : AutoCloseable {
    private val file = LogFile.generate()
    private val writer = BufferedWriter(
        OutputStreamWriter(FileOutputStream(context.logsDir.resolve(file.fileName)), Charsets.UTF_8)
    )

    override fun close() {
        runCatching { writer.flush() }
        writer.close()
    }

    fun appendMessage(message: LogMessage) {
        val escaped = escapeSingleLine(message.message)
        writer.appendLine(String.format(Locale.US, FORMAT, message.time.time, message.level.name, escaped))
    }

    companion object {
        private const val FORMAT = "%d:%s:%s"
        internal const val LINE_BREAK_MARKER = '\u001E'

        internal fun escapeSingleLine(raw: String): String {
            if (!raw.contains('\n') && !raw.contains('\r')) {
                return raw
            }
            val sb = StringBuilder(raw.length)
            var i = 0
            while (i < raw.length) {
                when (val ch = raw[i]) {
                    '\n' -> sb.append(LINE_BREAK_MARKER)
                    '\r' -> {
                        if (i + 1 < raw.length && raw[i + 1] == '\n') {
                            i++
                        }
                        sb.append(LINE_BREAK_MARKER)
                    }
                    else -> sb.append(ch)
                }
                i++
            }
            return sb.toString()
        }
    }
}