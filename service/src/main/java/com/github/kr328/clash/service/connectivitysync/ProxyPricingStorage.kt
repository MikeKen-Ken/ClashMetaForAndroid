package com.github.kr328.clash.service.connectivitysync

import android.content.Context
import android.util.AtomicFile
import com.github.kr328.clash.common.log.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

data class PricingValidators(
    val etag: String = "",
    val lastModified: String = "",
)

sealed class PricingFetchResult {
    data object NotFound : PricingFetchResult()
    data object Skipped : PricingFetchResult()
    data class NotModified(
        val etag: String = "",
        val lastModified: String = "",
    ) : PricingFetchResult()
    class Found(
        val bytes: ByteArray,
        val etag: String = "",
        val lastModified: String = "",
    ) : PricingFetchResult()
}

object ProxyPricingStorage {
    const val MAX_PRICING_BYTES = 1024 * 1024
    const val PRICING_FILE_NAME = "proxy-pricing.json"
    private const val VALIDATORS_FILE_NAME = "proxy-pricing-validators.json"
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class StoredValidators(
        val url: String = "",
        val etag: String = "",
        val lastModified: String = "",
    )

    private fun pricingFile(context: Context): File =
        File(File(context.filesDir, "clash"), PRICING_FILE_NAME)

    private fun validatorsFile(context: Context): File =
        File(context.filesDir, VALIDATORS_FILE_NAME)

    private fun normalizeSourceUrl(raw: String): String = raw.trim().trimEnd('/')

    fun readValidators(context: Context, sourceUrl: String): PricingValidators {
        val normalizedUrl = normalizeSourceUrl(sourceUrl)
        if (normalizedUrl.isEmpty() || !pricingFile(context).isFile) {
            return PricingValidators()
        }
        val stored = readStoredValidators(context) ?: return PricingValidators()
        return if (stored.url == normalizedUrl) {
            PricingValidators(etag = stored.etag, lastModified = stored.lastModified)
        } else {
            PricingValidators()
        }
    }

    private fun readStoredValidators(context: Context): StoredValidators? {
        val file = validatorsFile(context)
        if (!file.isFile) return null
        return runCatching {
            json.decodeFromString(StoredValidators.serializer(), file.readText())
        }.getOrNull()
    }

    private fun saveValidators(context: Context, sourceUrl: String, etag: String, lastModified: String) {
        val normalizedUrl = normalizeSourceUrl(sourceUrl)
        if (normalizedUrl.isEmpty() || (etag.isBlank() && lastModified.isBlank())) {
            deleteValidators(context)
            return
        }
        val desired = StoredValidators(url = normalizedUrl, etag = etag, lastModified = lastModified)
        if (readStoredValidators(context) == desired) return
        val file = validatorsFile(context)
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try {
            stream.write(json.encodeToString(StoredValidators.serializer(), desired).encodeToByteArray())
            atomic.finishWrite(stream)
        } catch (error: Throwable) {
            atomic.failWrite(stream)
            Log.w("Failed to persist proxy pricing validators: ${error.message}", error)
        }
    }

    private fun deleteValidators(context: Context) {
        val file = validatorsFile(context)
        runCatching { AtomicFile(file).delete() }
        runCatching { if (file.exists()) file.delete() }
    }

    fun save(context: Context, bytes: ByteArray): Boolean {
        val saved = writePricingBytes(context, bytes)
        if (saved) {
            deleteValidators(context)
        }
        return saved
    }

    private fun writePricingBytes(context: Context, bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > MAX_PRICING_BYTES) {
            Log.w("Ignored invalid proxy pricing payload size=${bytes.size}")
            return false
        }
        val valid = runCatching {
            val text = bytes.decodeToString(throwOnInvalidSequence = true)
            val root = json.parseToJsonElement(text).jsonObject
            val vElem = root["v"]
            val version = if (vElem == null) {
                1
            } else {
                val prim = vElem.jsonPrimitive
                if (prim.isString) return@runCatching false
                prim.intOrNull ?: return@runCatching false
            }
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

    fun applyFetchResult(context: Context, result: PricingFetchResult, sourceUrl: String = "") {
        when (result) {
            is PricingFetchResult.Found -> {
                if (writePricingBytes(context, result.bytes)) {
                    saveValidators(context, sourceUrl, result.etag, result.lastModified)
                }
            }
            is PricingFetchResult.NotModified -> {
                if (pricingFile(context).isFile && sourceUrl.isNotBlank()) {
                    saveValidators(context, sourceUrl, result.etag, result.lastModified)
                }
            }
            PricingFetchResult.NotFound -> delete(context)
            PricingFetchResult.Skipped -> Unit
        }
    }

    fun delete(context: Context) {
        val target = pricingFile(context)
        runCatching { AtomicFile(target).delete() }
        runCatching { if (target.exists()) target.delete() }
        deleteValidators(context)
    }
}
