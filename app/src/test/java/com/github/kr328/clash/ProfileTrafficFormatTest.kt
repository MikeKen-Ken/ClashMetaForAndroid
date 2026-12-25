package com.github.kr328.clash

import com.github.kr328.clash.design.util.calculateProfileProgress
import com.github.kr328.clash.design.util.formatProfileTraffic
import com.github.kr328.clash.design.util.hasProfileTraffic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileTrafficFormatTest {
    @Test
    fun `calculateProfileProgress never divides by zero for small totals`() {
        val totals = listOf(-1L, 0L, 1L, 2L, 500L, 999L, 1000L, 10_000L)
        for (total in totals) {
            val progress = calculateProfileProgress(upload = 100L, download = 200L, total = total)
            assertTrue("progress out of range for total=$total: $progress", progress in 0..1000)
        }
        assertEquals(0, calculateProfileProgress(upload = 100L, download = 200L, total = 0L))
        assertEquals(1000, calculateProfileProgress(upload = 100L, download = 200L, total = 1L))
        assertEquals(1000, calculateProfileProgress(upload = 1500L, download = 0L, total = 1000L))
        assertEquals(300, calculateProfileProgress(upload = 100L, download = 200L, total = 1000L))
    }

    @Test
    fun `hasProfileTraffic and formatProfileTraffic handle upload only and unlimited total`() {
        assertFalse(hasProfileTraffic(upload = 0L, download = 0L, total = 0L))
        assertEquals("", formatProfileTraffic(upload = 0L, download = 0L, total = 0L))

        assertTrue(hasProfileTraffic(upload = 512L, download = 0L, total = 0L))
        assertEquals("512 Bytes", formatProfileTraffic(upload = 512L, download = 0L, total = 0L))

        assertTrue(hasProfileTraffic(upload = 1024L, download = 2048L, total = 4096L))
        val formatted = formatProfileTraffic(upload = 1024L, download = 2048L, total = 4096L)
        assertTrue("expected slash separator in '$formatted'", formatted.contains(" / "))
        assertFalse(
            "unlimited traffic must not end with slash",
            formatProfileTraffic(upload = 2048L, download = 0L, total = 0L).endsWith("/"),
        )
    }
}
