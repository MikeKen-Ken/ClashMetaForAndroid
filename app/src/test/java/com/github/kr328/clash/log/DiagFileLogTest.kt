package com.github.kr328.clash.log

import com.github.kr328.clash.common.log.DiagFileLog
import com.github.kr328.clash.common.log.RollingLogSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class DiagFileLogTest {
    @Test
    fun sanitizeProcessSuffixHandlesMainBackgroundAndSpecialChars() {
        assertEquals("main", DiagFileLog.sanitizeProcessSuffix("com.github.metacubex.clash.alpha"))
        assertEquals(
            "background",
            DiagFileLog.sanitizeProcessSuffix("com.github.metacubex.clash.alpha:background"),
        )
        assertEquals(
            "bg_worker_1",
            DiagFileLog.sanitizeProcessSuffix("com.example.app:bg/worker:1"),
        )
    }

    @Test
    fun rollingLogSinkRotatesAndPreservesLatestEntries() {
        val dir = Files.createTempDirectory("diag-log-test").toFile()
        try {
            val active = dir.resolve("app-diag-main.log")
            val backup = dir.resolve("app-diag-main.log.1")
            val sink = RollingLogSink(activeFile = active, backupFile = backup, maxBytes = 60L)

            sink.append("line-1-012345678901234567890123456789")
            sink.append("line-2-012345678901234567890123456789")
            sink.append("line-3-012345678901234567890123456789")

            assertTrue(active.exists())
            assertTrue(backup.exists())

            val activeText = active.readText(Charsets.UTF_8)
            val backupText = backup.readText(Charsets.UTF_8)
            assertTrue(activeText.contains("line-3-"))
            assertFalse(activeText.contains("line-1-"))
            assertTrue(backupText.contains("line-2-"))
            assertFalse(backupText.contains("line-1-"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
