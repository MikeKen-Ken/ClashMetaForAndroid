package com.github.kr328.clash.service.connectivitysync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class ConnectivityStatsSyncFixTest {
    @Test
    fun pruneToleratesOneDayAheadTimezoneSkewAndDropsBeyond() {
        val now = Date()
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val tomorrow = Calendar.getInstance().apply {
            time = now
            add(Calendar.DAY_OF_YEAR, 1)
        }.time
        val twoDaysAhead = Calendar.getInstance().apply {
            time = now
            add(Calendar.DAY_OF_YEAR, 2)
        }.time

        val tomorrowKey = fmt.format(tomorrow)
        val twoDaysKey = fmt.format(twoDaysAhead)
        val input = mapOf(
            "node-a" to ProxyEntry(
                days = mapOf(
                    tomorrowKey to DayCounts(s = 4, f = 0, ds = 400),
                    twoDaysKey to DayCounts(s = 9, f = 0, ds = 900),
                ),
            ),
        )

        val pruned = ConnectivityStatsMerge.prune(input, now)
        val days = pruned["node-a"]?.days.orEmpty()
        assertTrue(tomorrowKey in days)
        assertFalse(twoDaysKey in days)
    }

    @Test
    fun parseSnapshotFilenameRejectsPercentAndAcceptsValidSlots() {
        assertEquals(
            RemoteSnapshotRef("device_1-a", 0),
            ConnectivityStatsWebDav.parseSnapshotFilename("device_1-a-0.json"),
        )
        assertNull(ConnectivityStatsWebDav.parseSnapshotFilename("bad%20name-0.json"))
        assertNull(ConnectivityStatsWebDav.parseSnapshotFilename("device-2.json"))
    }
}
