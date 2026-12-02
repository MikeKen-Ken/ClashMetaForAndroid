package com.github.kr328.clash.core.util

import android.net.InetAddresses
import android.os.Build
import java.net.InetAddress
import java.net.InetSocketAddress

fun parseInetSocketAddress(address: String): InetSocketAddress {
    val colonIndex = address.lastIndexOf(':')
    require(colonIndex > 0 && colonIndex < address.length - 1) {
        "Invalid socket address: $address"
    }

    val rawHost = address.substring(0, colonIndex)
    val host = if (rawHost.startsWith('[') && rawHost.endsWith(']') && rawHost.length > 2) {
        rawHost.substring(1, rawHost.length - 1)
    } else {
        require(!rawHost.contains(':') && !rawHost.contains('[') && !rawHost.contains(']')) {
            "Invalid host in socket address: $address"
        }
        rawHost
    }

    val port = address.substring(colonIndex + 1).toInt()
    require(port in 0..65535) {
        "Invalid port in socket address: $address"
    }

    val inetAddress = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        InetAddresses.parseNumericAddress(host)
    } else {
        InetAddress.getByName(host)
    }

    return InetSocketAddress(inetAddress, port)
}