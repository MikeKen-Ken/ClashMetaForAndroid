package com.github.kr328.clash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave3LifecycleAndProfilesTest {
    @Test
    fun `StartupFetchGate skips duplicate ActivityStart fetch within window only`() {
        assertFalse(MainActivity.StartupFetchGate.shouldSkipActivityStartFetch(0L, 100L))
        assertTrue(MainActivity.StartupFetchGate.shouldSkipActivityStartFetch(1_000L, 1_100L))
        assertTrue(MainActivity.StartupFetchGate.shouldSkipActivityStartFetch(1_000L, 1_799L))
        assertFalse(MainActivity.StartupFetchGate.shouldSkipActivityStartFetch(1_000L, 1_800L))
        assertFalse(MainActivity.StartupFetchGate.shouldSkipActivityStartFetch(1_000L, 5_000L))
        // Clock anomaly must not permanently suppress fetches.
        assertFalse(MainActivity.StartupFetchGate.shouldSkipActivityStartFetch(2_000L, 1_000L))
    }

    @Test
    fun `classifyUpdateError labels common network and HTTP failures`() {
        assertEquals("默认错误", ProfilesActivity.classifyUpdateError("   ", "默认错误"))
        assertTrue(
            ProfilesActivity.classifyUpdateError("HTTP 403 Forbidden", "默认")
                .contains("403"),
        )
        assertTrue(
            ProfilesActivity.classifyUpdateError("404 Not Found", "默认")
                .contains("404"),
        )
        assertTrue(
            ProfilesActivity.classifyUpdateError("connect timed out", "默认")
                .contains("超时"),
        )
        assertTrue(
            ProfilesActivity.classifyUpdateError("SSLHandshakeException", "默认")
                .contains("TLS"),
        )
        assertEquals("custom failure", ProfilesActivity.classifyUpdateError("custom failure", "默认"))
    }
}
