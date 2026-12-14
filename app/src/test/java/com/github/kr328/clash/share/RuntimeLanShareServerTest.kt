package com.github.kr328.clash.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

class RuntimeLanShareServerTest {
    @Test
    fun globalUnicastIpv6AcceptsPublicAndRejectsLocalOrTunneled() {
        val accepted = listOf(
            "240e:390:1234:5678::1",
            "2408:8207:abcd::42",
            "2001:4860:4860::8888",
            "3fff::1",
        )
        for (ip in accepted) {
            val addr = InetAddress.getByName(ip) as Inet6Address
            assertTrue("expected global unicast: $ip", RuntimeLanShareServer.isGlobalUnicastIpv6(addr))
        }

        val rejected = listOf(
            "::1",
            "::",
            "fe80::1",
            "fc00::1",
            "fd12:3456:789a::1",
            "ff02::1",
            "2001:0:53aa:64c::1", // Teredo
            "2001:db8::1", // Documentation
            "2002:c000:204::1", // 6to4
        )
        for (ip in rejected) {
            val addr = InetAddress.getByName(ip) as Inet6Address
            assertFalse("expected rejected: $ip", RuntimeLanShareServer.isGlobalUnicastIpv6(addr))
        }
    }

    @Test
    fun interfaceFiltersExcludeTunAndCellularForLanIpv4() {
        assertTrue(RuntimeLanShareServer.isExcludedLanIpv4Interface("tun0"))
        assertTrue(RuntimeLanShareServer.isExcludedLanIpv4Interface("rmnet_data0"))
        assertTrue(RuntimeLanShareServer.isExcludedLanIpv4Interface("p2p0"))
        assertFalse(RuntimeLanShareServer.isExcludedLanIpv4Interface("wlan0"))
        assertFalse(RuntimeLanShareServer.isExcludedLanIpv4Interface("ap0"))

        assertTrue(RuntimeLanShareServer.isExcludedIpv6Interface("tun0"))
        assertTrue(RuntimeLanShareServer.isExcludedIpv6Interface("wg0"))
        assertFalse(RuntimeLanShareServer.isExcludedIpv6Interface("wlan0"))
        assertFalse(RuntimeLanShareServer.isExcludedIpv6Interface("rmnet_data0"))
    }

    @Test
    fun formatShareUrlAndExtractRequestPathWorkCorrectly() {
        assertEquals(
            "http://192.168.1.20:8080/share/abc/runtime.yaml",
            RuntimeLanShareServer.formatShareUrl("192.168.1.20", 8080, "abc"),
        )
        assertEquals(
            "http://[240e:1234::1]:8080/share/abc/runtime.yaml",
            RuntimeLanShareServer.formatShareUrl("240e:1234::1%wlan0", 8080, "abc"),
        )
        assertEquals(
            "/share/abc/runtime.yaml",
            RuntimeLanShareServer.extractRequestPath("/share/abc/runtime.yaml?flag=clash#top"),
        )
    }

    @Test
    fun handleRequestSupportsHeadWithoutConsumingAndGetWithQueryString() {
        val expectedPath = "/share/tok123/runtime.yaml"
        val yaml = "mixed-port: 7890\nmode: rule\n"
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
                val port = server.localPort

                // 1) HEAD should return 200 OK without consuming the one-time share
                val headFuture = executor.submit<Boolean> {
                    RuntimeLanShareServer.handleRequest(server.accept(), expectedPath, yaml)
                }
                Socket("127.0.0.1", port).use { client ->
                    client.getOutputStream().write(
                        "HEAD $expectedPath?flag=clash HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray()
                    )
                    client.getOutputStream().flush()
                    val resp = BufferedReader(InputStreamReader(client.getInputStream())).readText()
                    assertTrue(resp.startsWith("HTTP/1.1 200 OK"))
                    assertFalse(resp.contains("mixed-port"))
                }
                assertFalse(headFuture.get())

                // 2) GET with query string should return YAML and consume
                val getFuture = executor.submit<Boolean> {
                    RuntimeLanShareServer.handleRequest(server.accept(), expectedPath, yaml)
                }
                Socket("127.0.0.1", port).use { client ->
                    client.getOutputStream().write(
                        "GET $expectedPath?flag=clash&t=1 HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray()
                    )
                    client.getOutputStream().flush()
                    val resp = BufferedReader(InputStreamReader(client.getInputStream())).readText()
                    assertTrue(resp.startsWith("HTTP/1.1 200 OK"))
                    assertTrue(resp.contains("mixed-port: 7890"))
                }
                assertTrue(getFuture.get())
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
