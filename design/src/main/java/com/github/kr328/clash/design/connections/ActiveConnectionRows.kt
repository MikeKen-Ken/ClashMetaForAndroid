package com.github.kr328.clash.design.connections

import com.github.kr328.clash.core.model.Connection
import com.github.kr328.clash.design.adapter.ConnectionDisplayItem
import com.github.kr328.clash.design.util.formatConnectionStartTime
import com.github.kr328.clash.design.util.toBytesString
import com.github.kr328.clash.design.util.toSpeedString

/** Keeps sampling separate from formatting so hidden tabs do not build active rows. */
class ActiveConnectionRows {
    private class SampleState(
        var download: Long,
        var speed: Long,
        var seenTick: Int,
        var formattedDownload: Long = -1L,
        var formattedSpeed: Long = -1L,
        var trafficText: String = "",
    )

    private var connections: List<Connection> = emptyList()
    private var sortedAscending: List<Connection>? = null
    private val samples = HashMap<String, SampleState>()
    private var currentTick = 0
    private var sampledAt = 0L
    private val startLabels = linkedMapOf<String, String>()

    fun update(next: List<Connection>, nowMs: Long) {
        val elapsed = if (sampledAt > 0) (nowMs - sampledAt) / 1000.0 else 1.0
        val seconds = if (elapsed < 0.5) 1.0 else elapsed
        val tick = ++currentTick

        if (next.isEmpty()) {
            samples.clear()
        } else {
            for (i in next.indices) {
                val conn = next[i]
                val existing = samples[conn.id]
                if (existing == null) {
                    samples[conn.id] = SampleState(
                        download = conn.download,
                        speed = 0L,
                        seenTick = tick,
                    )
                } else {
                    val delta = conn.download - existing.download
                    existing.speed = if (delta <= 0L) 0L else (delta / seconds).toLong().coerceAtLeast(0L)
                    existing.download = conn.download
                    existing.seenTick = tick
                }
            }
            if (samples.size > next.size) {
                val iter = samples.entries.iterator()
                while (iter.hasNext()) {
                    if (iter.next().value.seenTick != tick) {
                        iter.remove()
                    }
                }
            }
        }

        connections = next
        sortedAscending = null
        sampledAt = nowMs
    }

    private fun ensureSortedAscending(): List<Connection> {
        sortedAscending?.let { return it }
        val src = connections
        val n = src.size
        if (n <= 1) {
            sortedAscending = src
            return src
        }
        var monotonic = true
        var prev = src[0].start
        for (i in 1 until n) {
            val cur = src[i].start
            if (cur < prev) {
                monotonic = false
                break
            }
            prev = cur
        }
        val resolved = if (monotonic) src else src.sortedBy { it.start }
        sortedAscending = resolved
        return resolved
    }

    fun build(newestFirst: Boolean): List<ConnectionDisplayItem> {
        val sorted = ensureSortedAscending()
        val n = sorted.size
        if (n == 0) return emptyList()
        val out = ArrayList<ConnectionDisplayItem>(n)
        for (idx in 0 until n) {
            val conn = if (newestFirst) sorted[n - 1 - idx] else sorted[idx]
            val start = startLabels[conn.start] ?: conn.start.formatConnectionStartTime().also {
                if (startLabels.size >= 512) {
                    val firstIter = startLabels.keys.iterator()
                    if (firstIter.hasNext()) {
                        firstIter.next()
                        firstIter.remove()
                    }
                }
                startLabels[conn.start] = it
            }
            val sample = samples[conn.id]
            val speed = sample?.speed ?: 0L
            val traffic = if (sample != null &&
                sample.formattedDownload == conn.download &&
                sample.formattedSpeed == speed &&
                sample.trafficText.isNotEmpty()
            ) {
                sample.trafficText
            } else {
                val built = "↓ ${conn.download.toBytesString()} (${speed.toSpeedString()})"
                if (sample != null) {
                    sample.formattedDownload = conn.download
                    sample.formattedSpeed = speed
                    sample.trafficText = built
                }
                built
            }
            out.add(
                ConnectionDisplayItem(
                    conn,
                    traffic,
                    start,
                    isClosed = false,
                )
            )
        }
        return out
    }
}
