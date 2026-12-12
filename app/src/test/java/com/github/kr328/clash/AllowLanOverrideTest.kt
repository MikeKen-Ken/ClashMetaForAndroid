package com.github.kr328.clash

import com.github.kr328.clash.core.model.ConfigurationOverride
import org.junit.Assert.assertEquals
import org.junit.Test

class AllowLanOverrideTest {
    @Test
    fun enableAndDisableAllowLanAlwaysBindWildcardAndClearLegacyIp() {
        val override = ConfigurationOverride(
            allowLan = false,
            bindAddress = "192.168.1.50",
        )

        applyAllowLanOverride(override, enabled = true)
        assertEquals(true, override.allowLan)
        assertEquals(false, override.tun.strictRoute)
        assertEquals("*", override.bindAddress)

        // Simulate legacy stale NIC IP before turning Allow LAN off.
        override.bindAddress = "192.168.1.50"
        applyAllowLanOverride(override, enabled = false)
        assertEquals(false, override.allowLan)
        assertEquals(true, override.tun.strictRoute)
        assertEquals("*", override.bindAddress)
    }
}
