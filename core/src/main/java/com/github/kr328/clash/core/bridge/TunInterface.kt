package com.github.kr328.clash.core.bridge

import androidx.annotation.Keep

@Keep
interface TunInterface {
    fun markSocket(fd: Int)
    fun querySocketUid(
        protocol: Int,
        srcV6: Boolean,
        srcHi: Long,
        srcLo: Long,
        srcPort: Int,
        dstV6: Boolean,
        dstHi: Long,
        dstLo: Long,
        dstPort: Int,
    ): Int
}