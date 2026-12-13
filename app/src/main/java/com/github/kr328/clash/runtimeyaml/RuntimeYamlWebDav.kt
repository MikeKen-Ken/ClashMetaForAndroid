package com.github.kr328.clash.runtimeyaml

import com.github.kr328.clash.design.store.UiStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

internal object RuntimeYamlWebDav {
    const val MAX_RUNTIME_YAML_BYTES = 10 * 1024 * 1024
    const val FILE_NAME = "clash-runtime.yaml"
    const val FILE_NAME_ALL = "clash-runtime-all.yaml"
    const val PRICING_FILE_NAME = "clash-proxy-pricing.json"
    const val MAX_PRICING_BYTES = 1024 * 1024
    private const val LEGACY_DIR = "clash-runtime-yaml"
    private const val LEGACY_FILE_NAME = "runtime.yaml"
    private const val LEGACY_FILE_NAME_ALL = "runtime-all.yaml"

    private val yamlMediaType = "application/yaml".toMediaType()
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.MINUTES)
        .writeTimeout(5, TimeUnit.MINUTES)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun hasCredentials(store: UiStore): Boolean {
        return store.webdavUrl.isNotBlank() &&
            store.webdavUsername.isNotBlank() &&
            store.webdavPassword.isNotBlank()
    }

    fun isConfigured(store: UiStore): Boolean {
        return hasCredentials(store) &&
            store.webdavUrl.trim().startsWith("https://", ignoreCase = true)
    }

    suspend fun upload(
        store: UiStore,
        bytes: ByteArray,
        remoteFileName: String = FILE_NAME,
    ) = withContext(Dispatchers.IO) {
        require(bytes.isNotEmpty()) { "运行时 YAML 为空" }
        require(bytes.size <= MAX_RUNTIME_YAML_BYTES) {
            "运行时 YAML 大小超过 10 MB"
        }
        val primary = putObject(store, remoteFileName, bytes)
        if (primary.isSuccessful) return@withContext
        if (primary != 404) {
            error("HTTP $primary")
        }
        ensureCollection(store)
        val legacyName = if (remoteFileName == FILE_NAME_ALL) LEGACY_FILE_NAME_ALL else LEGACY_FILE_NAME
        val nested = putObject(store, "$LEGACY_DIR/$legacyName", bytes)
        check(nested.isSuccessful) { "HTTP $nested" }
    }

    suspend fun download(store: UiStore): ByteArray = withContext(Dispatchers.IO) {
        runCatching { getObject(store, FILE_NAME) }.getOrElse { error ->
            if (!isNotFound(error)) throw error
            getObject(store, "$LEGACY_DIR/$LEGACY_FILE_NAME")
        }
    }

    suspend fun downloadAllOrNull(store: UiStore): ByteArray? = withContext(Dispatchers.IO) {
        runCatching { getObject(store, FILE_NAME_ALL) }.getOrElse { primaryError ->
            if (!isNotFound(primaryError)) throw primaryError
            runCatching { getObject(store, "$LEGACY_DIR/$LEGACY_FILE_NAME_ALL") }.getOrElse { legacyError ->
                if (isNotFound(legacyError)) null else throw legacyError
            }
        }
    }

    suspend fun downloadPricing(store: UiStore): com.github.kr328.clash.service.connectivitysync.PricingFetchResult = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(objectUrl(store, PRICING_FILE_NAME))
            .header("Authorization", authorization(store))
            .get()
            .build()
        http.newCall(request).execute().use { response ->
            if (response.code == 404) {
                return@withContext com.github.kr328.clash.service.connectivitysync.PricingFetchResult.NotFound
            }
            check(response.isSuccessful) { "HTTP ${response.code}" }
            val body = response.body
                ?: return@withContext com.github.kr328.clash.service.connectivitysync.PricingFetchResult.Skipped
            if (body.contentLength() > MAX_PRICING_BYTES) {
                error("节点价格配置超过 1 MB")
            }
            body.byteStream().use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    check(total <= MAX_PRICING_BYTES) { "节点价格配置超过 1 MB" }
                    output.write(buffer, 0, count)
                }
                if (total == 0) {
                    com.github.kr328.clash.service.connectivitysync.PricingFetchResult.Skipped
                } else {
                    com.github.kr328.clash.service.connectivitysync.PricingFetchResult.Found(output.toByteArray())
                }
            }
        }
    }

    private fun putObject(store: UiStore, relativePath: String, bytes: ByteArray): Int {
        val request = Request.Builder()
            .url(objectUrl(store, relativePath))
            .header("Authorization", authorization(store))
            .put(bytes.toRequestBody(yamlMediaType))
            .build()
        return http.newCall(request).execute().use { response ->
            response.code
        }
    }

    private class WebDavNotFoundException(message: String) : IllegalStateException(message)

    private fun getObject(store: UiStore, relativePath: String): ByteArray {
        val request = Request.Builder()
            .url(objectUrl(store, relativePath))
            .header("Authorization", authorization(store))
            .get()
            .build()
        return http.newCall(request).execute().use { response ->
            if (response.code == 404) {
                throw WebDavNotFoundException("WebDAV 上尚无运行时 YAML，请先从运行中的客户端上传")
            }
            check(response.isSuccessful) { "HTTP ${response.code}" }
            val body = response.body ?: error("WebDAV 返回空响应")
            val declared = body.contentLength()
            if (declared > MAX_RUNTIME_YAML_BYTES) {
                error("运行时 YAML 大小超过 10 MB")
            }
            body.byteStream().use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    check(total <= MAX_RUNTIME_YAML_BYTES) {
                        "运行时 YAML 大小超过 10 MB"
                    }
                    output.write(buffer, 0, count)
                }
                check(total > 0) { "运行时 YAML 为空" }
                output.toByteArray()
            }
        }
    }

    private fun ensureCollection(store: UiStore) {
        val request = Request.Builder()
            .url(objectUrl(store, "$LEGACY_DIR/"))
            .header("Authorization", authorization(store))
            .method("MKCOL", ByteArray(0).toRequestBody(null))
            .build()
        http.newCall(request).execute().use { response ->
            check(response.code in setOf(200, 201, 301, 405)) { "HTTP ${response.code}" }
        }
    }

    private fun isNotFound(error: Throwable): Boolean {
        if (error is WebDavNotFoundException) return true
        val message = error.message.orEmpty()
        return message.contains("No runtime YAML on WebDAV") ||
            message.contains("尚无运行时 YAML")
    }

    private fun objectUrl(store: UiStore, relativePath: String): String {
        return "${requireHttpsWebDavUrl(store.webdavUrl)}/$relativePath"
    }

    private fun requireHttpsWebDavUrl(raw: String): String {
        val base = raw.trim().trimEnd('/')
        require(base.startsWith("https://", ignoreCase = true)) {
            "WebDAV 地址必须使用 HTTPS"
        }
        return base
    }

    private fun authorization(store: UiStore): String {
        return Credentials.basic(store.webdavUsername.trim(), store.webdavPassword)
    }
}

private val Int.isSuccessful: Boolean
    get() = this in 200..299
