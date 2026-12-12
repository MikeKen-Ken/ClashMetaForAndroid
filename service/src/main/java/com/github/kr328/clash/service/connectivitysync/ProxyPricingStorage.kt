package com.github.kr328.clash.service.connectivitysync

import android.content.Context
import android.util.AtomicFile
import com.github.kr328.clash.common.log.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

object ProxyPricingStorage {
    const val MAX_PRICING_BYTES = 1024 * 1024
    const val PRICING_FILE_NAME = "proxy-pricing.json"
    private val json = Json { ignoreUnknownKeys = true }

    fun save(context: Context, bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > MAX_PRICING_BYTES) {
            Log.w("Ignored invalid proxy pricing payload size=${bytes.size}")
            return false
        }
        val valid = runCatching {
            val root = json.parseToJsonElement(bytes.decodeToString()).jsonObject
            val version = root["v"]?.jsonPrimitive?.intOrNull ?: 1
            version >= 1
        }.getOrDefault(false)
        if (!valid) {
            Log.w("Ignored malformed proxy pricing JSON")
            return false
        }
        val clashDir = File(context.filesDir, "clash").apply { mkdirs() }
        val target = File(clashDir, PRICING_FILE_NAME)
        val atomic = AtomicFile(target)
        val stream = atomic.startWrite()
        try {
            stream.write(bytes)
            atomic.finishWrite(stream)
            return true
        } catch (error: Throwable) {
            atomic.failWrite(stream)
            Log.w("Failed to persist proxy pricing config: ${error.message}", error)
            return false
        }
    }
}
