package com.github.kr328.clash

import com.github.kr328.clash.core.model.ConfigurationOverride
import com.github.kr328.clash.core.model.TemporaryRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkSettingsPersistMutationTest {
    private fun sampleTemporaryRule() = TemporaryRule(
        id = "r1",
        ruleType = "DOMAIN-SUFFIX",
        payload = "example.com",
        target = "DIRECT",
        label = "example.com",
        createdAt = 1_700_000_000_000L,
    )

    private fun baseOverride(
        allowLan: Boolean? = false,
        strictRoute: Boolean? = true,
        bindAddress: String? = "192.168.1.50",
        cfaLanPort: Int? = 10801,
    ) = ConfigurationOverride(
        allowLan = allowLan,
        bindAddress = bindAddress,
        cfaLanPort = cfaLanPort,
        findProcessMode = ConfigurationOverride.FindProcessMode.Strict,
        proxySelections = mapOf("Proxy" to "HK-01"),
        tun = ConfigurationOverride.Tun(strictRoute = strictRoute),
        app = ConfigurationOverride.App(
            lanBlockedDevices = listOf("192.168.1.99"),
            temporaryRules = listOf(sampleTemporaryRule()),
        ),
    )

    @Test
    fun allowLanMutationPreservesConcurrentConnectionsActivityFields() {
        var live = baseOverride(allowLan = false, strictRoute = true)
        var patchCount = 0

        val enabledResult = mutatePersistOverrideInPlace(
            query = { live.copy(tun = live.tun.copy(), app = live.app.copy()) },
            patch = {
                patchCount++
                live = it
            },
            mutate = { latest ->
                applyAllowLanOverride(latest, true)
                true
            },
        )
        assertTrue(enabledResult)
        assertEquals(1, patchCount)
        assertEquals(true, live.allowLan)
        assertEquals(false, live.tun.strictRoute)
        assertEquals("*", live.bindAddress)
        assertEquals(listOf("192.168.1.99"), live.app.lanBlockedDevices)
        assertEquals(listOf(sampleTemporaryRule()), live.app.temporaryRules)
        assertEquals(ConfigurationOverride.FindProcessMode.Strict, live.findProcessMode)
        assertEquals(mapOf("Proxy" to "HK-01"), live.proxySelections)

        val disabledResult = mutatePersistOverrideInPlace(
            query = { live.copy(tun = live.tun.copy(), app = live.app.copy()) },
            patch = {
                patchCount++
                live = it
            },
            mutate = { latest ->
                applyAllowLanOverride(latest, false)
                true
            },
        )
        assertTrue(disabledResult)
        assertEquals(2, patchCount)
        assertEquals(false, live.allowLan)
        assertEquals(true, live.tun.strictRoute)
        assertEquals("*", live.bindAddress)
        assertEquals(listOf("192.168.1.99"), live.app.lanBlockedDevices)
        assertEquals(listOf(sampleTemporaryRule()), live.app.temporaryRules)
        assertEquals(ConfigurationOverride.FindProcessMode.Strict, live.findProcessMode)
        assertEquals(mapOf("Proxy" to "HK-01"), live.proxySelections)
    }

    @Test
    fun strictRouteMutationRespectsLatestAllowLanMutexAndPreservesOtherFields() {
        var live = baseOverride(allowLan = true, strictRoute = false)
        var patchCount = 0

        val blocked = mutatePersistOverrideInPlace(
            query = { live.copy(tun = live.tun.copy(), app = live.app.copy()) },
            patch = {
                patchCount++
                live = it
            },
            mutate = { latest -> applyStrictRouteOverride(latest, true) },
        )
        assertFalse(blocked)
        assertEquals(0, patchCount)
        assertEquals(false, live.tun.strictRoute)

        live.allowLan = false
        val enabled = mutatePersistOverrideInPlace(
            query = { live.copy(tun = live.tun.copy(), app = live.app.copy()) },
            patch = {
                patchCount++
                live = it
            },
            mutate = { latest -> applyStrictRouteOverride(latest, true) },
        )
        assertTrue(enabled)
        assertEquals(1, patchCount)
        assertEquals(true, live.tun.strictRoute)
        assertEquals(listOf("192.168.1.99"), live.app.lanBlockedDevices)
        assertEquals(listOf(sampleTemporaryRule()), live.app.temporaryRules)

        val disabled = mutatePersistOverrideInPlace(
            query = { live.copy(tun = live.tun.copy(), app = live.app.copy()) },
            patch = {
                patchCount++
                live = it
            },
            mutate = { latest -> applyStrictRouteOverride(latest, false) },
        )
        assertTrue(disabled)
        assertEquals(2, patchCount)
        assertEquals(false, live.tun.strictRoute)
        assertEquals(listOf("192.168.1.99"), live.app.lanBlockedDevices)
        assertEquals(listOf(sampleTemporaryRule()), live.app.temporaryRules)
    }

    @Test
    fun refreshLanPortMutationPreservesOtherFields() {
        var live = baseOverride(allowLan = true, strictRoute = false, cfaLanPort = 10801)
        var patchCount = 0

        val updated = mutatePersistOverrideInPlace(
            query = { live.copy(tun = live.tun.copy(), app = live.app.copy()) },
            patch = {
                patchCount++
                live = it
            },
            mutate = { latest ->
                latest.cfaLanPort = 18888
                true
            },
        )
        assertTrue(updated)
        assertEquals(1, patchCount)
        assertEquals(18888, live.cfaLanPort)
        assertEquals(true, live.allowLan)
        assertEquals(false, live.tun.strictRoute)
        assertEquals(listOf("192.168.1.99"), live.app.lanBlockedDevices)
        assertEquals(listOf(sampleTemporaryRule()), live.app.temporaryRules)
        assertEquals(ConfigurationOverride.FindProcessMode.Strict, live.findProcessMode)
    }

    @Test
    fun startupMutexCorrectionOnlyPatchesWhenNeededAndPreservesOtherFields() {
        fun runStartupMutex(current: ConfigurationOverride): Pair<ConfigurationOverride, Int> {
            var live = current
            var patchCount = 0
            mutatePersistOverrideInPlace(
                query = { live.copy(tun = live.tun.copy(), app = live.app.copy()) },
                patch = {
                    patchCount++
                    live = it
                },
                mutate = { latest ->
                    if (latest.allowLan == true && latest.tun.strictRoute != false) {
                        latest.tun.strictRoute = false
                        true
                    } else {
                        false
                    }
                },
            )
            return live to patchCount
        }

        val (offState, offCount) = runStartupMutex(baseOverride(allowLan = false, strictRoute = true))
        assertEquals(0, offCount)
        assertEquals(true, offState.tun.strictRoute)

        val (alreadyFixed, alreadyFixedCount) = runStartupMutex(baseOverride(allowLan = true, strictRoute = false))
        assertEquals(0, alreadyFixedCount)
        assertEquals(false, alreadyFixed.tun.strictRoute)

        val (corrected, correctedCount) = runStartupMutex(baseOverride(allowLan = true, strictRoute = true))
        assertEquals(1, correctedCount)
        assertEquals(false, corrected.tun.strictRoute)
        assertEquals(listOf("192.168.1.99"), corrected.app.lanBlockedDevices)
        assertEquals(listOf(sampleTemporaryRule()), corrected.app.temporaryRules)
    }
}
