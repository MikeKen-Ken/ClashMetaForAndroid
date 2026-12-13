package com.github.kr328.clash.service.connectivitysync

import java.text.SimpleDateFormat
import java.text.ParsePosition
import java.util.Calendar
import java.util.Date
import java.util.Locale

internal object ConnectivityStatsMerge {
    private const val RETENTION_DAYS = 30
    private const val MAX_SAFE_COUNT = 9_007_199_254_740_991L
    private const val MAX_CONSECUTIVE_FAILURES = 20L
    private const val MAX_THROUGHPUT_KBPS = 500_000L
    private const val MAX_THROUGHPUT_SAMPLES = 200L
    private const val THROUGHPUT_RETENTION_MS = 30L * 24L * 60L * 60L * 1000L
    private const val MAX_FUTURE_TIMESTAMP_SKEW_SECS = 300L

    private fun clampTimestamp(ts: Long, nowUnix: Long): Long {
        if (ts <= 0L) return 0L
        if (nowUnix > 0L && ts > nowUnix + MAX_FUTURE_TIMESTAMP_SKEW_SECS) return nowUnix
        return ts
    }

    fun prune(data: StatsData, now: Date = Date()): StatsData {
        val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            isLenient = false
        }
        val cutoffCalendar = Calendar.getInstance().apply {
            time = now
            add(Calendar.DAY_OF_YEAR, -(RETENTION_DAYS - 1))
        }
        val cutoff = dayFormat.format(cutoffCalendar.time)
        val maxDayCalendar = Calendar.getInstance().apply {
            time = now
            add(Calendar.DAY_OF_YEAR, 1)
        }
        val maxDay = dayFormat.format(maxDayCalendar.time)
        val nowUnix = now.time / 1000L
        val retentionSecs = THROUGHPUT_RETENTION_MS / 1000L
        return data.mapNotNull { (name, entry) ->
            val days = entry.days.mapNotNull { (day, counts) ->
                val sanitized = DayCounts(
                    s = counts.s.coerceIn(0, MAX_SAFE_COUNT),
                    f = counts.f.coerceIn(0, MAX_SAFE_COUNT),
                    ds = counts.ds.coerceIn(0, MAX_SAFE_COUNT),
                    js = counts.js.coerceIn(0, MAX_SAFE_COUNT),
                    jd = counts.jd.coerceIn(0, MAX_SAFE_COUNT),
                    jd2 = counts.jd2.coerceIn(0, MAX_SAFE_COUNT),
                )
                if (parseDay(day, dayFormat) && day >= cutoff && day <= maxDay &&
                    (sanitized.s > 0 || sanitized.f > 0 || sanitized.ds > 0 ||
                        sanitized.js > 0 || sanitized.jd > 0 || sanitized.jd2 > 0)
                ) {
                    day to sanitized
                } else {
                    null
                }
            }.toMap()
            val ls = clampTimestamp(entry.ls, nowUnix)
            val lf = clampTimestamp(entry.lf, nowUnix)
            val cf = if (ls > lf) 0L else entry.cf.coerceIn(0, MAX_CONSECUTIVE_FAILURES)
            val (tp, tpn, tpt) = sanitizeThroughput(entry, nowUnix, retentionSecs)
            if (days.isEmpty() && tp <= 0L) {
                null
            } else {
                name to ProxyEntry(days, ls = ls, lf = lf, cf = cf, tp = tp, tpn = tpn, tpt = tpt)
            }
        }.toMap()
    }

    fun subtract(current: StatsData, imported: StatsData): StatsData {
        val nowUnix = System.currentTimeMillis() / 1000L
        val retentionSecs = THROUGHPUT_RETENTION_MS / 1000L
        return current.mapNotNull { (name, entry) ->
            val previousEntry = imported[name]
            val previousDays = previousEntry?.days.orEmpty()
            val days = entry.days.mapNotNull { (day, counts) ->
                val previous = previousDays[day] ?: DayCounts()
                val own = DayCounts(
                    s = (counts.s - previous.s).coerceAtLeast(0),
                    f = (counts.f - previous.f).coerceAtLeast(0),
                    ds = (counts.ds - previous.ds).coerceAtLeast(0),
                    js = (counts.js - previous.js).coerceAtLeast(0),
                    jd = (counts.jd - previous.jd).coerceAtLeast(0),
                    jd2 = (counts.jd2 - previous.jd2).coerceAtLeast(0),
                )
                if (own.s == 0L && own.f == 0L && own.ds == 0L &&
                    own.js == 0L && own.jd == 0L && own.jd2 == 0L
                ) {
                    null
                } else {
                    day to own
                }
            }.toMap()
            var ls = clampTimestamp(entry.ls, nowUnix)
            var lf = clampTimestamp(entry.lf, nowUnix)
            var cf = if (ls > lf) 0L else entry.cf.coerceIn(0, MAX_CONSECUTIVE_FAILURES)
            var (tp, tpn, tpt) = sanitizeThroughput(entry, nowUnix, retentionSecs)
            if (previousEntry != null) {
                if (ls <= clampTimestamp(previousEntry.ls, nowUnix)) ls = 0L
                if (lf <= clampTimestamp(previousEntry.lf, nowUnix)) {
                    lf = 0L
                    cf = 0L
                }
                if (tpt <= clampTimestamp(previousEntry.tpt, nowUnix)) {
                    tp = 0L
                    tpn = 0L
                    tpt = 0L
                }
            }
            if (days.isEmpty() && tp <= 0L) {
                null
            } else {
                name to ProxyEntry(days, ls = ls, lf = lf, cf = cf, tp = tp, tpn = tpn, tpt = tpt)
            }
        }.toMap()
    }

    fun sum(parts: Iterable<StatsData>): StatsData {
        val merged = mutableMapOf<String, MutableMap<String, DayCounts>>()
        val lastSuccess = mutableMapOf<String, Long>()
        val lastFailure = mutableMapOf<String, Long>()
        val consecutiveFailures = mutableMapOf<String, Long>()
        val throughput = mutableMapOf<String, Triple<Long, Long, Long>>()
        val nowUnix = System.currentTimeMillis() / 1000L
        val retentionSecs = THROUGHPUT_RETENTION_MS / 1000L
        parts.forEach { data ->
            data.forEach { (name, entry) ->
                val days = merged.getOrPut(name) { mutableMapOf() }
                entry.days.forEach { (day, counts) ->
                    val current = days[day] ?: DayCounts()
                    days[day] = DayCounts(
                        s = safeAdd(current.s, counts.s),
                        f = safeAdd(current.f, counts.f),
                        ds = safeAdd(current.ds, counts.ds),
                        js = safeAdd(current.js, counts.js),
                        jd = safeAdd(current.jd, counts.jd),
                        jd2 = safeAdd(current.jd2, counts.jd2),
                    )
                }
                lastSuccess[name] = maxOf(lastSuccess[name] ?: 0L, clampTimestamp(entry.ls, nowUnix))
                val entryLf = clampTimestamp(entry.lf, nowUnix)
                val entryCf = entry.cf.coerceIn(0, MAX_CONSECUTIVE_FAILURES)
                val prevLf = lastFailure[name] ?: 0L
                if (entryLf > prevLf) {
                    lastFailure[name] = entryLf
                    consecutiveFailures[name] = entryCf
                } else if (entryLf == prevLf && entryCf > (consecutiveFailures[name] ?: 0L)) {
                    consecutiveFailures[name] = entryCf
                }
                val candidateTp = sanitizeThroughput(entry, nowUnix, retentionSecs)
                val curTp = throughput[name] ?: Triple(0L, 0L, 0L)
                throughput[name] = pickNewerThroughput(curTp, candidateTp)
            }
        }
        return prune(
            merged.mapValues { (name, days) ->
                val ls = lastSuccess[name] ?: 0L
                val lf = lastFailure[name] ?: 0L
                val cf = if (ls > lf) 0L else (consecutiveFailures[name] ?: 0L)
                val (tp, tpn, tpt) = throughput[name] ?: Triple(0L, 0L, 0L)
                ProxyEntry(days, ls = ls, lf = lf, cf = cf, tp = tp, tpn = tpn, tpt = tpt)
            },
        )
    }

    private fun sanitizeThroughput(
        entry: ProxyEntry,
        nowUnix: Long,
        retentionSecs: Long,
    ): Triple<Long, Long, Long> {
        val tp = entry.tp.coerceIn(0, MAX_THROUGHPUT_KBPS)
        val tpn = entry.tpn.coerceIn(0, MAX_THROUGHPUT_SAMPLES)
        val tpt = clampTimestamp(entry.tpt, nowUnix)
        if (tp <= 0L || tpn <= 0L || tpt <= 0L || nowUnix - tpt >= retentionSecs) {
            return Triple(0L, 0L, 0L)
        }
        return Triple(tp, tpn, tpt)
    }

    private fun pickNewerThroughput(
        cur: Triple<Long, Long, Long>,
        next: Triple<Long, Long, Long>,
    ): Triple<Long, Long, Long> {
        if (next.third > cur.third) return next
        if (next.third < cur.third) return cur
        if (next.first > cur.first) return next
        if (next.first == cur.first && next.second > cur.second) return next
        return cur
    }

    private fun safeAdd(left: Long, right: Long): Long {
        val l = left.coerceAtLeast(0L)
        val r = right.coerceAtLeast(0L)
        return if (l > MAX_SAFE_COUNT - r) MAX_SAFE_COUNT else l + r
    }

    private fun parseDay(value: String, dayFormat: SimpleDateFormat): Boolean {
        if (value.length != 10) return false
        val position = ParsePosition(0)
        val parsed = dayFormat.parse(value, position)
        return parsed != null && position.index == value.length
    }
}
