package com.github.kr328.clash.service.clash.module

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DynamicNotificationUpdateGateTest {
    @Test
    fun skipsIdenticalFormattedContentUnlessTitleIsDirty() {
        assertTrue(NotificationUpdateGate.shouldPost(null, "1.00 MiB↓\t0.10 MiB↑", false))
        assertFalse(
            NotificationUpdateGate.shouldPost(
                "1.00 MiB↓\t0.10 MiB↑",
                "1.00 MiB↓\t0.10 MiB↑",
                false,
            ),
        )
        assertTrue(
            NotificationUpdateGate.shouldPost(
                "1.00 MiB↓\t0.10 MiB↑",
                "1.00 MiB↓\t0.10 MiB↑",
                true,
            ),
        )
        assertTrue(
            NotificationUpdateGate.shouldPost(
                "1.00 MiB↓\t0.10 MiB↑",
                "1.01 MiB↓\t0.10 MiB↑",
                false,
            ),
        )
    }
}
