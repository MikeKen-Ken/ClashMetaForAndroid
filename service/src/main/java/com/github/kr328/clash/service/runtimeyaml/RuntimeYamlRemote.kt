package com.github.kr328.clash.service.runtimeyaml

import com.github.kr328.clash.service.connectivitysync.PricingFetchResult
import com.github.kr328.clash.service.util.SharedHttpClient
import com.github.kr328.clash.service.util.awaitResponse
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream

internal object RuntimeYamlRemote {
    private const val PRIMARY = "clash-runtime.yaml"
    private const val LEGACY = "clash-runtime-yaml/runtime.yaml"
    private const val ALL_NODES = "clash-runtime-all.yaml"
    private const val LEGACY_ALL_NODES = "clash-runtime-yaml/runtime-all.yaml"
    private const val PRICING = "clash-proxy-pricing.json"
    private const val MAX_PRICING_BYTES = 1024 * 1024

    private val http: OkHttpClient
        get() = SharedHttpClient.base

    suspend fun fetch(
        settings: RuntimeYamlAutoDownloadSettings,
        state: RuntimeYamlAutoDownloadState,
    ): FetchResult {
        val primary = get(settings, PRIMARY, state.path, state.etag, state.lastModified)
        if (primary !is FetchResult.NotFound) return primary
        return get(settings, LEGACY, state.path, state.etag, state.lastModified)
    }

    suspend fun fetchAll(
        settings: RuntimeYamlAutoDownloadSettings,
        state: RuntimeYamlAutoDownloadState,
    ): FetchResult {
        val primary = get(settings, ALL_NODES, state.pathAll, state.etagAll, state.lastModifiedAll)
        if (primary !is FetchResult.NotFound) return primary
        return get(settings, LEGACY_ALL_NODES, state.pathAll, state.etagAll, state.lastModifiedAll)
    }

    suspend fun fetchPricing(
        settings: RuntimeYamlAutoDownloadSettings,
        prevEtag: String = "",
        prevLastModified: String = "",
    ): PricingFetchResult {
        val request = Request.Builder()
            .url(objectUrl(settings.url, PRICING))
            .header("Authorization", Credentials.basic(settings.username.trim(), settings.password))
            .get()
        if (prevEtag.isNotBlank()) request.header("If-None-Match", prevEtag)
        if (prevLastModified.isNotBlank()) request.header("If-Modified-Since", prevLastModified)
        return http.newCall(request.build()).awaitResponse().use { response ->
            if (response.code == 304) {
                return@use PricingFetchResult.NotModified(
                    etag = response.header("ETag").orEmpty().ifBlank { prevEtag },
                    lastModified = response.header("Last-Modified").orEmpty().ifBlank { prevLastModified },
                )
            }
            if (response.code == 404) return@use PricingFetchResult.NotFound
            check(response.isSuccessful) { "HTTP ${response.code}" }
            val body = response.body ?: return@use PricingFetchResult.Skipped
            if (body.contentLength() > MAX_PRICING_BYTES) return@use PricingFetchResult.Skipped
            body.byteStream().use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_PRICING_BYTES) return@use PricingFetchResult.Skipped
                    output.write(buffer, 0, count)
                }
                if (total == 0) {
                    PricingFetchResult.Skipped
                } else {
                    PricingFetchResult.Found(
                        bytes = output.toByteArray(),
                        etag = response.header("ETag").orEmpty(),
                        lastModified = response.header("Last-Modified").orEmpty(),
                    )
                }
            }
        }
    }

    private suspend fun get(
        settings: RuntimeYamlAutoDownloadSettings,
        path: String,
        prevPath: String,
        prevEtag: String,
        prevLastModified: String,
    ): FetchResult {
        val request = Request.Builder()
            .url(objectUrl(settings.url, path))
            .header("Authorization", Credentials.basic(settings.username.trim(), settings.password))
            .get()
        if (prevPath == path) {
            if (prevEtag.isNotBlank()) request.header("If-None-Match", prevEtag)
            if (prevLastModified.isNotBlank()) request.header("If-Modified-Since", prevLastModified)
        }
        return http.newCall(request.build()).awaitResponse().use { response ->
            when (response.code) {
                304 -> FetchResult.NotModified(
                    path = path,
                    etag = response.header("ETag").orEmpty().ifBlank { prevEtag },
                    lastModified = response.header("Last-Modified").orEmpty().ifBlank { prevLastModified },
                )
                404 -> FetchResult.NotFound
                in 200..299 -> {
                    val bytes = readLimited(response.body?.byteStream(), response.body?.contentLength() ?: -1)
                    FetchResult.Changed(
                        bytes = bytes,
                        path = path,
                        etag = response.header("ETag").orEmpty(),
                        lastModified = response.header("Last-Modified").orEmpty(),
                    )
                }
                else -> error("HTTP ${response.code}")
            }
        }
    }

    private fun readLimited(input: java.io.InputStream?, declaredLength: Long): ByteArray {
        val body = input ?: error("Empty WebDAV response")
        val limit = RuntimeYamlValidator.MAX_RUNTIME_YAML_BYTES
        if (declaredLength > limit) error("Runtime YAML is larger than 10 MB")
        body.use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0L
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                total += count
                if (total > limit) error("Runtime YAML is larger than 10 MB")
                output.write(buffer, 0, count)
            }
            if (total == 0L) error("Runtime YAML is empty")
            return output.toByteArray()
        }
    }

    private fun objectUrl(raw: String, relativePath: String): String {
        val base = raw.trim().trimEnd('/')
        require(base.startsWith("https://", ignoreCase = true)) { "WebDAV URL must be https" }
        return "$base/$relativePath"
    }
}

internal sealed class FetchResult {
    data object NotFound : FetchResult()

    data class NotModified(
        val path: String,
        val etag: String,
        val lastModified: String,
    ) : FetchResult()

    data class Changed(
        val bytes: ByteArray,
        val path: String,
        val etag: String,
        val lastModified: String,
    ) : FetchResult()
}
