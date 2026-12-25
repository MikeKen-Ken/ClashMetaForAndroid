package com.github.kr328.clash.share

import com.github.kr328.clash.common.net.safeNetworkInterfaces
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

data class RuntimeLanShareInfo(
    val urls: List<String>,
    val lanUrls: List<String>,
    val ipv6Urls: List<String>,
    val primaryUrl: String,
    val primaryIpv6Url: String?,
    val ttlSecs: Long,
)

object RuntimeLanShareServer {
    private const val ttlSecs: Long = 600
    private const val pathPrefix = "/share"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()

    @Volatile
    private var active: ActiveShare? = null

    fun stopAsync() {
        scope.launch {
            stop()
        }
    }

    suspend fun stop() {
        lifecycleMutex.withLock {
            stopLocked()
        }
    }

    private suspend fun stopLocked() {
        val old = active ?: return
        active = null

        runCatching { old.server.close() }
        old.closeCurrentClient()
        old.job.cancelAndJoin()
    }

    suspend fun start(
        runtimeYaml: String,
        preferredLanIpv4: String? = null,
        onConsumed: (() -> Unit)? = null,
    ): RuntimeLanShareInfo {
        return lifecycleMutex.withLock {
            stopLocked()

            withContext(Dispatchers.IO) {
                val token = UUID.randomUUID().toString().replace("-", "")
                val server = bindDualStackServerSocket().apply {
                    reuseAddress = true
                    soTimeout = 1000
                }
                val port = server.localPort
                val expectedPath = "$pathPrefix/$token/runtime.yaml"
                val (lanUrls, ipv6Urls) = collectShareUrls(port, token, preferredLanIpv4)
                val urls = (lanUrls + ipv6Urls).distinct()
                val primaryLan = lanUrls.firstOrNull()
                val primaryIpv6 = ipv6Urls.firstOrNull()
                val primary = primaryLan ?: primaryIpv6
                if (primary == null) {
                    runCatching { server.close() }
                    throw IllegalStateException("No LAN IPv4 or public IPv6 address available")
                }

                val share = ActiveShare(server)
                val job = scope.launch {
                    val timeoutJob = launch {
                        delay(ttlSecs * 1000)
                        if (active === share) {
                            active = null
                        }
                        runCatching { server.close() }
                        share.closeCurrentClient()
                    }

                    try {
                        while (isActive) {
                            val socket = try {
                                server.accept()
                            } catch (_: SocketTimeoutException) {
                                continue
                            } catch (_: Exception) {
                                break
                            }

                            socket.soTimeout = 5_000
                            share.currentClient = socket
                            val consumed = try {
                                handleRequest(socket, expectedPath, runtimeYaml)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                false
                            } finally {
                                if (share.currentClient === socket) {
                                    share.currentClient = null
                                }
                            }
                            if (consumed) {
                                if (active === share) {
                                    active = null
                                }
                                runCatching { server.close() }
                                runCatching { onConsumed?.invoke() }
                                break
                            }
                        }
                    } catch (_: CancellationException) {
                    } finally {
                        timeoutJob.cancel()
                        share.closeCurrentClient()
                        runCatching { server.close() }
                    }
                }

                share.job = job
                active = share

                RuntimeLanShareInfo(
                    urls = urls,
                    lanUrls = lanUrls,
                    ipv6Urls = ipv6Urls,
                    primaryUrl = primary,
                    primaryIpv6Url = primaryIpv6,
                    ttlSecs = ttlSecs,
                )
            }
        }
    }

    private fun bindDualStackServerSocket(): ServerSocket {
        return runCatching {
            ServerSocket(0, 8, InetAddress.getByName("::"))
        }.getOrElse {
            ServerSocket(0, 8, InetAddress.getByName("0.0.0.0"))
        }
    }

    private const val MAX_HTTP_HEADER_BYTES = 8 * 1024

    private fun readBoundedRequestHeaders(socket: Socket): String? {
        val input = BufferedInputStream(socket.getInputStream(), 1024)
        val buf = ByteArray(MAX_HTTP_HEADER_BYTES)
        var len = 0
        while (len < MAX_HTTP_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) break
            buf[len++] = b.toByte()
            if (len >= 4 &&
                buf[len - 4] == '\r'.code.toByte() &&
                buf[len - 3] == '\n'.code.toByte() &&
                buf[len - 2] == '\r'.code.toByte() &&
                buf[len - 1] == '\n'.code.toByte()
            ) {
                return String(buf, 0, len, Charsets.ISO_8859_1)
            }
            if (len >= 2 &&
                buf[len - 2] == '\n'.code.toByte() &&
                buf[len - 1] == '\n'.code.toByte()
            ) {
                return String(buf, 0, len, Charsets.ISO_8859_1)
            }
        }
        return if (len in 1 until MAX_HTTP_HEADER_BYTES) {
            String(buf, 0, len, Charsets.ISO_8859_1)
        } else {
            null
        }
    }

    internal fun handleRequest(socket: Socket, expectedPath: String, yaml: String): Boolean {
        socket.use { s ->
            val rawHeaders = readBoundedRequestHeaders(s)
            val output = s.getOutputStream()
            if (rawHeaders == null) {
                output.write("HTTP/1.1 431 Request Header Fields Too Large\r\nConnection: close\r\n\r\n".toByteArray())
                output.flush()
                return false
            }
            val requestLine = rawHeaders.lineSequence().firstOrNull()?.trim().orEmpty()
            val parts = requestLine.split(' ')
            val method = parts.firstOrNull().orEmpty().uppercase(Locale.ROOT)
            val requestPath = extractRequestPath(parts.getOrNull(1).orEmpty())
            val pathMatches = requestPath == expectedPath

            if (!pathMatches || (method != "GET" && method != "HEAD")) {
                output.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
                output.flush()
                return false
            }

            val body = yaml.toByteArray(Charsets.UTF_8)
            output.write(
                (
                    "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/yaml; charset=utf-8\r\n" +
                        "Content-Length: ${body.size}\r\n" +
                        "Cache-Control: no-store\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray()
            )
            if (method == "HEAD") {
                output.flush()
                return false
            }
            output.write(body)
            output.flush()
            return true
        }
    }

    internal fun extractRequestPath(requestTarget: String): String {
        return requestTarget.substringBefore('?').substringBefore('#')
    }

    internal fun formatShareUrl(host: String, port: Int, token: String): String {
        val cleanHost = host.substringBefore('%').trim()
        val formattedHost = if (cleanHost.contains(':') && !cleanHost.startsWith('[')) {
            "[$cleanHost]"
        } else {
            cleanHost
        }
        return "http://$formattedHost:$port$pathPrefix/$token/runtime.yaml"
    }

    private fun collectShareUrls(
        port: Int,
        token: String,
        preferredLanIpv4: String?,
    ): Pair<List<String>, List<String>> {
        val lanCandidates = mutableListOf<Pair<String, String>>() // (ifaceName, host)
        val ipv6Candidates = mutableListOf<Pair<String, String>>() // (ifaceName, host)
        val networks = safeNetworkInterfaces()
        while (networks.hasMoreElements()) {
            val network = networks.nextElement()
            try {
                if (!network.isUp || network.isLoopback || network.isVirtual) continue
                val ifaceName = network.name.orEmpty()
                val excludeLanV4 = isExcludedLanIpv4Interface(ifaceName)
                val excludeV6 = isExcludedIpv6Interface(ifaceName)

                val inetAddresses = network.inetAddresses
                while (inetAddresses.hasMoreElements()) {
                    val addr = inetAddresses.nextElement()
                    when (addr) {
                        is Inet4Address -> {
                            if (excludeLanV4) continue
                            if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress || addr.isAnyLocalAddress) {
                                continue
                            }
                            val host = addr.hostAddress?.trim().orEmpty()
                            if (host.isNotEmpty()) {
                                lanCandidates += ifaceName to host
                            }
                        }

                        is Inet6Address -> {
                            if (excludeV6) continue
                            if (!isGlobalUnicastIpv6(addr)) continue
                            val host = addr.hostAddress?.substringBefore('%')?.trim().orEmpty()
                            if (host.isNotEmpty()) {
                                ipv6Candidates += ifaceName to host
                            }
                        }
                    }
                }
            } catch (_: SocketException) {
                continue
            }
        }

        val normalizedPreferred = preferredLanIpv4?.trim()?.takeIf { it.isNotEmpty() }
        val sortedLan = lanCandidates
            .distinctBy { it.second }
            .sortedWith(
                compareBy<Pair<String, String>>(
                    { if (normalizedPreferred != null && it.second == normalizedPreferred) 0 else 1 },
                    { lanInterfacePriority(it.first) },
                    { ipv4Priority(it.second) },
                    { it.second },
                )
            )
            .map { formatShareUrl(it.second, port, token) }

        val sortedIpv6 = ipv6Candidates
            .distinctBy { it.second.lowercase(Locale.ROOT) }
            .sortedWith(
                compareBy<Pair<String, String>>(
                    { ipv6InterfacePriority(it.first) },
                    { it.second },
                )
            )
            .map { formatShareUrl(it.second, port, token) }

        return sortedLan to sortedIpv6
    }

    internal fun isExcludedLanIpv4Interface(name: String): Boolean {
        val lowered = name.lowercase(Locale.ROOT)
        return lowered.startsWith("tun") ||
            lowered.startsWith("tap") ||
            lowered.startsWith("utun") ||
            lowered.startsWith("wg") ||
            lowered.startsWith("ppp") ||
            lowered.startsWith("lo") ||
            lowered.startsWith("dummy") ||
            lowered.startsWith("rmnet") ||
            lowered.startsWith("ccmni") ||
            lowered.startsWith("pdp") ||
            lowered.startsWith("seth_lte") ||
            lowered.startsWith("v4-") ||
            lowered.startsWith("clat") ||
            lowered.startsWith("p2p") ||
            lowered.contains("vpn") ||
            lowered.contains("tailscale") ||
            lowered.contains("zerotier")
    }

    internal fun isExcludedIpv6Interface(name: String): Boolean {
        val lowered = name.lowercase(Locale.ROOT)
        return lowered.startsWith("tun") ||
            lowered.startsWith("tap") ||
            lowered.startsWith("utun") ||
            lowered.startsWith("wg") ||
            lowered.startsWith("ppp") ||
            lowered.startsWith("lo") ||
            lowered.startsWith("dummy") ||
            lowered.startsWith("clat") ||
            lowered.startsWith("p2p") ||
            lowered.contains("vpn") ||
            lowered.contains("tailscale") ||
            lowered.contains("zerotier")
    }

    private fun lanInterfacePriority(name: String): Int {
        val lowered = name.lowercase(Locale.ROOT)
        return when {
            lowered.startsWith("wlan") || lowered.contains("wifi") -> 0
            lowered.startsWith("eth") -> 1
            lowered.startsWith("ap") || lowered.startsWith("swlan") || lowered.startsWith("softap") -> 2
            lowered.startsWith("rndis") || lowered.startsWith("usb") -> 3
            else -> 10
        }
    }

    private fun ipv6InterfacePriority(name: String): Int {
        val lowered = name.lowercase(Locale.ROOT)
        return when {
            lowered.startsWith("wlan") || lowered.contains("wifi") -> 0
            lowered.startsWith("eth") -> 1
            lowered.startsWith("rmnet") || lowered.startsWith("ccmni") || lowered.startsWith("pdp") -> 2
            else -> 10
        }
    }

    internal fun isGlobalUnicastIpv6(addr: Inet6Address): Boolean {
        if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress ||
            addr.isAnyLocalAddress || addr.isSiteLocalAddress
        ) {
            return false
        }
        return isGlobalUnicastIpv6Bytes(addr.address)
    }

    internal fun isGlobalUnicastIpv6Bytes(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false
        val firstHextet = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
        val secondHextet = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
        // Must fall in 2000::/3 (top 3 bits == 001 => 0x2000..0x3FFF)
        if ((firstHextet and 0xE000) != 0x2000) return false
        // Exclude Teredo (2001:0000::/32)
        if (firstHextet == 0x2001 && secondHextet == 0x0000) return false
        // Exclude documentation range (2001:0db8::/32)
        if (firstHextet == 0x2001 && secondHextet == 0x0DB8) return false
        // Exclude 6to4 (2002::/16)
        if (firstHextet == 0x2002) return false
        return true
    }

    private fun ipv4Priority(host: String): Int {
        return when {
            host.startsWith("192.168.") -> 0
            host.startsWith("10.") -> 1
            host.startsWith("172.") -> 2
            else -> 3
        }
    }

    private class ActiveShare(
        val server: ServerSocket,
    ) {
        lateinit var job: Job

        @Volatile
        var currentClient: Socket? = null

        fun closeCurrentClient() {
            val client = currentClient
            currentClient = null
            if (client != null) {
                runCatching { client.close() }
            }
        }
    }
}
