package com.github.kr328.clash.service.clash.module

import org.junit.Assert.*
import org.junit.Test

class NetworkRouteFingerprintTest {
    private val wifi = NetworkRouteFingerprint("wlan0", setOf("192.0.2.10/24"), setOf("default:192.0.2.1"), 1500, null)

    @Test fun additionalAddressDoesNotCloseExistingConnections() {
        assertFalse(routeRequiresRecovery(wifi, wifi.copy(linkAddresses = wifi.linkAddresses + "2001:db8::10/64")))
    }

    @Test fun lostSourceAddressOrChangedGatewayRequiresRecovery() {
        assertTrue(routeRequiresRecovery(wifi, wifi.copy(linkAddresses = setOf("192.0.2.11/24"))))
        assertTrue(routeRequiresRecovery(wifi, wifi.copy(routes = setOf("default:192.0.2.2"))))
        assertTrue(routeRequiresRecovery(wifi, null))
    }

    @Test fun unchangedRouteDoesNotRequireRecovery() {
        assertFalse(routeRequiresRecovery(wifi, wifi.copy()))
    }

    @Test fun rotatingSecondaryIpv6PrivacyAddressDoesNotRequireRecovery() {
        val dualBefore = wifi.copy(
            linkAddresses = wifi.linkAddresses + setOf("2001:db8::10/64", "2001:db8::20/128"),
        )
        val dualAfter = wifi.copy(
            linkAddresses = wifi.linkAddresses + setOf("2001:db8::10/64", "2001:db8::30/128"),
        )
        assertFalse(routeRequiresRecovery(dualBefore, dualAfter))
    }

    @Test fun dualStackIpv6LossOrLinkLocalOrRouteFlapDoesNotRequireRecovery() {
        val dualBefore = wifi.copy(
            linkAddresses = wifi.linkAddresses + setOf("2001:db8::10/64", "fe80::1/64", "fd00::1/64"),
            routes = wifi.routes + "::/0 -> fe80::1 wlan0",
        )
        // Losing sole global IPv6, link-local, ULA, and ::/0 route on dual-stack with surviving IPv4 must NOT close connections.
        assertFalse(routeRequiresRecovery(dualBefore, wifi))
    }

    @Test fun ipv6OnlyLosingOnlyGlobalIpv6AddressRequiresRecovery() {
        val v6OnlyBefore = NetworkRouteFingerprint(
            "wlan0",
            setOf("2001:db8::10/64", "fe80::1/64"),
            setOf("::/0 -> fe80::1 wlan0"),
            1500,
            null,
        )
        val onlyLinkLocal = v6OnlyBefore.copy(linkAddresses = setOf("fe80::1/64"))
        assertTrue(routeRequiresRecovery(v6OnlyBefore, onlyLinkLocal))
    }

    @Test fun ipv6PrivacyRotationWithUnchangedDnsEmitsNoRecoveryEvent() {
        val prevRoute = wifi.copy(linkAddresses = wifi.linkAddresses + "2001:db8::10/64")
        val nextRoute = wifi.copy(linkAddresses = wifi.linkAddresses + "2001:db8::20/64")
        val dns = listOf("223.5.5.5")
        assertNull(
            classifyNetworkTransition(
                networkChanged = false,
                isInitial = false,
                previousRoute = prevRoute,
                currentRoute = nextRoute,
                previousDns = dns,
                currentDns = dns,
            ),
        )
        assertEquals(
            NetworkChange.Dns,
            classifyNetworkTransition(
                networkChanged = false,
                isInitial = false,
                previousRoute = prevRoute,
                currentRoute = nextRoute,
                previousDns = dns,
                currentDns = listOf("119.29.29.29"),
            ),
        )
    }

    @Test fun ipv6OnlyCarrierPrefixSwitchRequiresRecoveryWhileSamePrefixRotationDoesNot() {
        val v6Before = NetworkRouteFingerprint(
            "rmnet_data0",
            setOf("2409:8000:1111:1::10/64", "fe80::1/64"),
            setOf("::/0 -> fe80::1 rmnet_data0"),
            1500,
            null,
        )
        val v6SamePrefixRotated = v6Before.copy(
            linkAddresses = setOf("2409:8000:1111:1::99/64", "fe80::1/64"),
        )
        val v6NewCarrierPrefix = v6Before.copy(
            linkAddresses = setOf("2409:8000:2222:2::10/64", "fe80::1/64"),
        )
        assertFalse(routeRequiresRecovery(v6Before, v6SamePrefixRotated))
        assertTrue(routeRequiresRecovery(v6Before, v6NewCarrierPrefix))
    }

    @Test fun delayedDhcpRouteArrivalAfterNullRouteTriggersRouteRecovery() {
        val dns = listOf("223.5.5.5")
        assertEquals(
            NetworkChange.Route,
            classifyNetworkTransition(
                networkChanged = false,
                isInitial = false,
                previousRoute = null,
                currentRoute = wifi,
                previousDns = dns,
                currentDns = dns,
            ),
        )
    }
}
