package com.github.kr328.clash.design

import com.github.kr328.clash.core.model.Connection
import com.github.kr328.clash.core.model.LogMessage
import com.github.kr328.clash.design.adapter.ClosedEntry
import com.github.kr328.clash.design.adapter.ConfigLineChunker
import com.github.kr328.clash.design.connections.trimClosedEntriesToMax
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class Wave2DiagnosticsTest {
    @Test
    fun `trimClosedEntriesToMax returns null when within limit and keeps newest entries sorted`() {
        val entries = listOf(
            ClosedEntry(Connection(id = "c3"), closedAt = 300L),
            ClosedEntry(Connection(id = "c1"), closedAt = 100L),
            ClosedEntry(Connection(id = "c4"), closedAt = 400L),
            ClosedEntry(Connection(id = "c2"), closedAt = 200L),
        )
        assertNull(trimClosedEntriesToMax(entries, 4))
        assertNull(trimClosedEntriesToMax(entries, 10))

        val trimmed = trimClosedEntriesToMax(entries, 2)!!
        assertEquals(listOf("c3", "c4"), trimmed.map { it.connection.id })
        assertEquals(listOf(300L, 400L), trimmed.map { it.closedAt })
        assertTrue(trimClosedEntriesToMax(entries, 0)!!.isEmpty())
    }

    @Test
    fun `LogcatFilterHelper filters by level and query without mutating source list`() {
        val logs = listOf(
            LogMessage(LogMessage.Level.Info, "connected to api.openai.com", Date(1L)),
            LogMessage(LogMessage.Level.Error, "dns timeout for example.com", Date(2L)),
            LogMessage(LogMessage.Level.Warning, "retry api.openai.com", Date(3L)),
            LogMessage(LogMessage.Level.Debug, "socket closed", Date(4L)),
        )

        assertEquals(4, LogcatFilterHelper.filter(logs, "", null).size)
        assertEquals(
            listOf(logs[1]),
            LogcatFilterHelper.filter(logs, "", LogMessage.Level.Error),
        )
        assertEquals(
            listOf(logs[0], logs[2]),
            LogcatFilterHelper.filter(logs, "OPENAI", null),
        )
        assertEquals(
            listOf(logs[2]),
            LogcatFilterHelper.filter(logs, "openai", LogMessage.Level.Warning),
        )
        assertTrue(LogcatFilterHelper.filter(logs, "nonexistent", null).isEmpty())
        assertEquals(4, logs.size)
    }

    @Test
    fun `ConfigLineChunker splits large content without losing lines`() {
        assertTrue(ConfigLineChunker.chunk("").isEmpty())
        val lines = (1..95).map { "line-$it" }
        val chunks = ConfigLineChunker.chunk(lines.joinToString("\n"), linesPerChunk = 40)
        assertEquals(3, chunks.size)
        assertEquals(lines.joinToString("\n"), chunks.joinToString("\n"))
    }
}
