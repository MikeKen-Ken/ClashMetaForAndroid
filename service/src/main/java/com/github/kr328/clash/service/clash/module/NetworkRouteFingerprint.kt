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
    val hasSurvivingIpv4 by lazy(LazyThreadSafetyMode.NONE) {
        newAddrs.any { !isIpv6LinkAddress(it) }
    }
    val hasSurvivingGlobalIpv6 by lazy(LazyThreadSafetyMode.NONE) {
        newAddrs.any(::isGlobalIpv6LinkAddress)
    }
    for (removed in oldAddrs) {
        if (removed in newAddrs) continue
        if (!isIpv6LinkAddress(removed)) {
            return true
        }
        if (!isGlobalIpv6LinkAddress(removed)) {
            continue
        }
        if (!hasSurvivingIpv4 && !hasSurvivingGlobalIpv6) {
            return true
        }
    }
    return false
}

private fun isIpv6Route(route: String): Boolean {
    return route.contains("::") || route.count { it == ':' } >= 2
}

private fun hasSignificantRouteChange(oldRoutes: Set<String>, newRoutes: Set<String>): Boolean {
    val oldV4 = oldRoutes.filterTo(mutableSetOf()) { !isIpv6Route(it) }
    val newV4 = newRoutes.filterTo(mutableSetOf()) { !isIpv6Route(it) }
    if (oldV4.isNotEmpty() && newV4.isNotEmpty()) {
        return oldV4 != newV4
    }
    return oldRoutes != newRoutes
}

internal fun routeRequiresRecovery(old: NetworkRouteFingerprint?, new: NetworkRouteFingerprint?): Boolean {
    if (old == null || new == null) return old != new
    return old.interfaceName != new.interfaceName || hasSignificantRouteChange(old.routes, new.routes) ||
        hasLostRequiredLinkAddress(old.linkAddresses, new.linkAddresses) || old.mtu != new.mtu ||
        old.nat64Prefix != new.nat64Prefix
}

internal fun classifyNetworkTransition(
    networkChanged: Boolean,
    isInitial: Boolean,
    previousRoute: NetworkRouteFingerprint?,
    currentRoute: NetworkRouteFingerprint?,
    previousDns: List<String>?,
    currentDns: List<String>,
): NetworkChange? {
    if (isInitial) {
        return NetworkChange.Initial
    }
    if (networkChanged || routeRequiresRecovery(previousRoute, currentRoute)) {
        return NetworkChange.Route
    }
    if (previousDns != currentDns) {
        return NetworkChange.Dns
    }
    return null
}
