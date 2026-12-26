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

    @Test
    fun sumAndSubtractPreserveJitterAndClearConsecutiveFailuresOnNewerSuccess() {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val devA = mapOf(
            "node-a" to ProxyEntry(
                days = mapOf(
                    today to DayCounts(s = 1, f = 2, ds = 10100, js = 1, jd = 100, jd2 = 10000),
                ),
                ls = 100,
                lf = 200,
                cf = 2,
            ),
        )
        val devB = mapOf(
            "node-a" to ProxyEntry(
                days = mapOf(
                    today to DayCounts(s = 2, f = 0, ds = 400, js = 2, jd = 400, jd2 = 80000),
                ),
                ls = 300,
                lf = 150,
                cf = 0,
            ),
        )

        val merged = ConnectivityStatsMerge.sum(listOf(devA, devB))
        val entry = merged["node-a"]!!
        assertEquals(300L, entry.ls)
        assertEquals(200L, entry.lf)
        assertEquals(0L, entry.cf)
        val dayCounts = entry.days[today]!!
        assertEquals(3L, dayCounts.js)
        assertEquals(500L, dayCounts.jd)
        assertEquals(90000L, dayCounts.jd2)

        val own = ConnectivityStatsMerge.subtract(merged, devA)
        val ownDay = own["node-a"]!!.days[today]!!
        assertEquals(2L, ownDay.js)
        assertEquals(400L, ownDay.jd)
        assertEquals(80000L, ownDay.jd2)
    }

    @Test
    fun sumKeepsConsecutiveFailuresWhenFailureIsLatest() {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val devA = mapOf(
            "node-b" to ProxyEntry(
                days = mapOf(today to DayCounts(s = 1, f = 0, ds = 100, js = 1, jd = 100, jd2 = 10000)),
                ls = 100,
                lf = 50,
                cf = 0,
            ),
        )
        val devB = mapOf(
            "node-b" to ProxyEntry(
                days = mapOf(today to DayCounts(s = 0, f = 3, ds = 15000)),
                ls = 120,
                lf = 400,
                cf = 25,
            ),
        )
        val merged = ConnectivityStatsMerge.sum(listOf(devA, devB))
        val entry = merged["node-b"]!!
        assertEquals(120L, entry.ls)
        assertEquals(400L, entry.lf)
        assertEquals(20L, entry.cf)
    }

    @Test
    fun sumPicksNewestThroughputAndPruneExpiresStaleThroughput() {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val nowUnix = System.currentTimeMillis() / 1000L
        val devA = mapOf(
            "pipe" to ProxyEntry(
                days = mapOf(today to DayCounts(s = 2, f = 0, ds = 160)),
                tp = 2500,
                tpn = 4,
                tpt = nowUnix - 200,
            ),
        )
        val devB = mapOf(
            "pipe" to ProxyEntry(
                days = mapOf(today to DayCounts(s = 3, f = 0, ds = 240)),
                tp = 32000,
                tpn = 3,
                tpt = nowUnix,
            ),
        )
        val merged = ConnectivityStatsMerge.sum(listOf(devA, devB))
        assertEquals(32000L, merged["pipe"]!!.tp)
        assertEquals(3L, merged["pipe"]!!.tpn)

        val stale = mapOf(
            "pipe" to ProxyEntry(
                days = mapOf(today to DayCounts(s = 1, f = 0, ds = 80)),
                tp = 15000,
                tpn = 5,
                tpt = nowUnix - 31L * 86400L,
            ),
        )
        val pruned = ConnectivityStatsMerge.prune(stale)
        assertEquals(0L, pruned["pipe"]!!.tp)
        assertEquals(0L, pruned["pipe"]!!.tpn)
        assertEquals(0L, pruned["pipe"]!!.tpt)
    }

    @Test
    fun parsePropfindSnapshotsExtractsEtagsWithMixedNamespacesAndSkipsNonSnapshots() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:" xmlns:lp1="DAV:">
              <d:response>
                <d:href>/dav/clash-connectivity-sync/v2/devices/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/dav/clash-connectivity-sync/v2/devices/dev-a-0.json</d:href>
                <d:propstat><d:prop><d:getetag>"abc-123"</d:getetag></d:prop></d:propstat>
              </d:response>
              <lp1:response>
                <lp1:href>/dav/clash-connectivity-sync/v2/devices/dev-b-1.json?v=1</lp1:href>
                <lp1:propstat><lp1:prop><lp1:getetag> "xyz-789" </lp1:getetag></lp1:prop></lp1:propstat>
              </lp1:response>
              <d:response>
                <d:href>/dav/clash-connectivity-sync/v2/devices/dev-c-0.json</d:href>
                <d:propstat><d:prop><d:resourcetype/></d:prop></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val parsed = ConnectivityStatsWebDav.parsePropfindSnapshots(xml)
        assertEquals(
            listOf(
                ListedRemoteSnapshot(RemoteSnapshotRef("dev-a", 0), "\"abc-123\""),
                ListedRemoteSnapshot(RemoteSnapshotRef("dev-b", 1), "\"xyz-789\""),
                ListedRemoteSnapshot(RemoteSnapshotRef("dev-c", 0), ""),
            ),
            parsed,
        )
    }
}
