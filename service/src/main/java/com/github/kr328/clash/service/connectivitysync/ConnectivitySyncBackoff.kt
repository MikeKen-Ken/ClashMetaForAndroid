package com.github.kr328.clash.service.connectivitysync

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * In-memory auto-merge failure backoff. Not persisted; process death starts at 1 minute again.
 */
internal object ConnectivitySyncBackoff {
    private val delayMs = longArrayOf(
        1L * 60L * 1000L,
        2L * 60L * 1000L,
        5L * 60L * 1000L,
        10L * 60L * 1000L,
    )

    private val failureCount = AtomicInteger(0)
    private val retryNotBeforeMs = AtomicLong(0)
    private val settingsKey = AtomicReference("")

    fun delayAfterFailures(failures: Int): Long {
        if (failures <= 0) return 0L
        val index = (failures - 1).coerceAtMost(delayMs.lastIndex)
        return delayMs[index]
    }

    fun rememberSettings(settings: ConnectivitySyncSettings) {
        val key = listOf(
            settings.url,
            settings.username,
            settings.password,
            settings.intervalHours.toString(),
        ).joinToString("\n")
        val previous = settingsKey.get()
        if (previous != key) {
            settingsKey.set(key)
            clear()
        }
    }

    fun clear() {
        failureCount.set(0)
        retryNotBeforeMs.set(0)
    }

    fun isOpen(nowMs: Long = System.currentTimeMillis()): Boolean {
        val target = retryNotBeforeMs.get()
        return nowMs >= target || target - nowMs > 10L * 60L * 1000L
    }

    fun noteFailure(nowMs: Long = System.currentTimeMillis()) {
        val next = failureCount.incrementAndGet()
        retryNotBeforeMs.set(nowMs + delayAfterFailures(next))
    }
}
