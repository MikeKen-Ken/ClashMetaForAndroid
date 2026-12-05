package com.github.kr328.clash.service.clash.module

internal data class NetworkRouteFingerprint(
    val interfaceName: String?,
    val linkAddresses: Set<String>,
    val routes: Set<String>,
    val mtu: Int,
    val nat64Prefix: String?,
)

private fun isIpv6LinkAddress(address: String): Boolean {
    return address.substringBefore('/').contains(':')
}

private fun isGlobalIpv6LinkAddress(address: String): Boolean {
    val host = address.substringBefore('/')
    return host.contains(':') &&
        !host.startsWith("fe80:", ignoreCase = true) &&
        !host.startsWith("fc", ignoreCase = true) &&
        !host.startsWith("fd", ignoreCase = true) &&
        host != "::1"
}

private fun hasLostRequiredLinkAddress(oldAddrs: Set<String>, newAddrs: Set<String>): Boolean {
    val hasSurvivingGlobalIpv6 by lazy(LazyThreadSafetyMode.NONE) {
        newAddrs.any(::isGlobalIpv6LinkAddress)
    }
    for (removed in oldAddrs) {
        if (removed in newAddrs) continue
        if (!isIpv6LinkAddress(removed)) {
            return true
        }
        if (!hasSurvivingGlobalIpv6) {
            return true
        }
    }
    return false
}

internal fun routeRequiresRecovery(old: NetworkRouteFingerprint?, new: NetworkRouteFingerprint?): Boolean {
    if (old == null || new == null) return old != new
    return old.interfaceName != new.interfaceName || old.routes != new.routes ||
        hasLostRequiredLinkAddress(old.linkAddresses, new.linkAddresses) || old.mtu != new.mtu ||
        old.nat64Prefix != new.nat64Prefix
}
