package com.github.kr328.clash.service.connectivitysync

import android.net.Uri
import com.github.kr328.clash.service.util.SharedHttpClient
import com.github.kr328.clash.service.util.awaitResponse
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayOutputStream
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory

internal data class ListedRemoteSnapshot(
    val ref: RemoteSnapshotRef,
    val etag: String = "",
)

internal class ConnectivityStatsWebDav(private val settings: ConnectivitySyncSettings) {
    private val http: OkHttpClient
        get() = SharedHttpClient.base

    fun isConfigured(): Boolean = settings.url.isNotBlank() &&
        settings.username.isNotBlank() && settings.password.isNotBlank()

    suspend fun prepareCollections() {
        ensureCollection("clash-connectivity-sync")
        ensureCollection("clash-connectivity-sync/v2")
        ensureCollection(DEVICES_PATH)
    }

    suspend fun upload(ref: RemoteSnapshotRef, bytes: ByteArray) {
        require(bytes.size <= MAX_SNAPSHOT_BYTES) { "Statistics snapshot is too large" }
        val request = requestBuilder("$DEVICES_PATH/${snapshotFilename(ref)}")
            .put(bytes.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        http.newCall(request).awaitResponse().use { response ->
            check(response.isSuccessful) { "HTTP ${response.code}" }
        }
    }

    suspend fun listSnapshotRefs(): List<RemoteSnapshotRef> =
        listSnapshots().map { it.ref }

    suspend fun listSnapshots(): List<ListedRemoteSnapshot> {
        val body = """
            <?xml version="1.0" encoding="utf-8" ?>
            <d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype /><d:getetag /></d:prop></d:propfind>
        """.trimIndent()
            .toRequestBody(XML_MEDIA_TYPE)
        val request = requestBuilder(DEVICES_PATH, trailingSlash = true)
            .header("Depth", "1")
            .method("PROPFIND", body)
            .build()
        val xml = http.newCall(request).awaitResponse().use { response ->
            check(response.code == 207 || response.isSuccessful) { "HTTP ${response.code}" }
            val body = response.body ?: return@use ""
            check(body.contentLength() <= MAX_SNAPSHOT_BYTES) { "WebDAV PROPFIND response is too large" }
            body.byteStream().use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    check(total <= MAX_SNAPSHOT_BYTES) { "WebDAV PROPFIND response is too large" }
                    output.write(buffer, 0, count)
                }
                output.toByteArray().decodeToString()
            }
        }
        return parsePropfindSnapshots(xml)
    }

    suspend fun download(ref: RemoteSnapshotRef): ByteArray {
        val request = requestBuilder("$DEVICES_PATH/${snapshotFilename(ref)}").get().build()
        return http.newCall(request).awaitResponse().use { response ->
            check(response.isSuccessful) { "HTTP ${response.code}" }
            val body = response.body ?: error("Empty WebDAV response")
            check(body.contentLength() <= MAX_SNAPSHOT_BYTES) { "Statistics snapshot is too large" }
            body.byteStream().use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    check(total <= MAX_SNAPSHOT_BYTES) { "Statistics snapshot is too large" }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        }
    }

    suspend fun downloadPricing(
        prevEtag: String = "",
        prevLastModified: String = "",
    ): PricingFetchResult {
        val request = requestBuilder(PRICING_PATH).get()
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
            check(body.contentLength() <= ProxyPricingStorage.MAX_PRICING_BYTES) {
                "Proxy pricing config is too large"
            }
            body.byteStream().use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    check(total <= ProxyPricingStorage.MAX_PRICING_BYTES) {
                        "Proxy pricing config is too large"
                    }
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

    private suspend fun ensureCollection(path: String) {
        val request = requestBuilder(path, trailingSlash = true)
            .method("MKCOL", ByteArray(0).toRequestBody(null))
            .build()
        http.newCall(request).awaitResponse().use { response ->
            check(response.code in setOf(200, 201, 301, 405)) { "HTTP ${response.code}" }
        }
    }

    private fun requestBuilder(path: String, trailingSlash: Boolean = false): Request.Builder {
        val suffix = if (trailingSlash) "/" else ""
        return Request.Builder()
            .url("${baseUrl()}/$path$suffix")
            .header(
                "Authorization",
                Credentials.basic(settings.username.trim(), settings.password),
            )
    }

    private fun baseUrl(): String {
        val value = settings.url.trim().trimEnd('/')
        require(value.startsWith("https://", ignoreCase = true)) { "WebDAV URL must be https" }
        return value
    }

    companion object {
        private const val DEVICES_PATH = "clash-connectivity-sync/v2/devices"
        private const val PRICING_PATH = "clash-proxy-pricing.json"
        private const val MAX_SNAPSHOT_BYTES = 2 * 1024 * 1024
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
        private val XML_MEDIA_TYPE = "application/xml".toMediaType()

        fun isValidDeviceId(value: String): Boolean = value.length in 1..64 &&
            value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }

        fun snapshotFilename(ref: RemoteSnapshotRef): String =
            "${ref.deviceId}-${ref.slot}.json"

        fun parseSnapshotFilename(value: String): RemoteSnapshotRef? {
            val slot = when {
                value.endsWith("-0.json") -> 0
                value.endsWith("-1.json") -> 1
                else -> return null
            }
            val deviceId = value.removeSuffix("-$slot.json")
            return if (isValidDeviceId(deviceId)) RemoteSnapshotRef(deviceId, slot) else null
        }

        fun tooManyDevices(listed: Collection<RemoteSnapshotRef>, ownDeviceId: String): Boolean {
            val deviceIds = listed.mapTo(linkedSetOf()) { it.deviceId }
            return listed.size > ConnectivityStatsProtocol.MAX_REMOTE_FILES ||
                deviceIds.size > ConnectivityStatsProtocol.MAX_REMOTE_DEVICES ||
                (ownDeviceId !in deviceIds &&
                    deviceIds.size >= ConnectivityStatsProtocol.MAX_REMOTE_DEVICES)
        }

        internal fun parsePropfindSnapshots(xml: String): List<ListedRemoteSnapshot> {
            if (xml.isBlank()) return emptyList()
            val factory = SAXParserFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            }
            val byRef = linkedMapOf<RemoteSnapshotRef, String>()
            val deviceIds = linkedSetOf<String>()
            val handler = object : DefaultHandler() {
                private var inResponse = false
                private var currentTag = ""
                private val textBuf = StringBuilder()
                private var currentHref = ""
                private var currentEtag = ""

                private fun localTag(localName: String?, qName: String?): String {
                    val local = localName.orEmpty()
                    if (local.isNotEmpty()) return local.lowercase()
                    return qName.orEmpty().substringAfter(':').lowercase()
                }

                override fun startElement(
                    uri: String?,
                    localName: String?,
                    qName: String?,
                    attributes: Attributes?,
                ) {
                    when (val tag = localTag(localName, qName)) {
                        "response" -> {
                            inResponse = true
                            currentHref = ""
                            currentEtag = ""
                            currentTag = ""
                            textBuf.setLength(0)
                        }
                        "href", "getetag" -> if (inResponse) {
                            currentTag = tag
                            textBuf.setLength(0)
                        }
                    }
                }

                override fun characters(ch: CharArray, start: Int, length: Int) {
                    if (inResponse && currentTag.isNotEmpty()) {
                        textBuf.append(ch, start, length)
                    }
                }

                override fun endElement(uri: String?, localName: String?, qName: String?) {
                    val tag = localTag(localName, qName)
                    if (inResponse && tag == currentTag) {
                        val value = textBuf.toString().trim()
                        when (tag) {
                            "href" -> currentHref = value
                            "getetag" -> currentEtag = value
                        }
                        currentTag = ""
                        textBuf.setLength(0)
                    } else if (tag == "response" && inResponse) {
                        val filename = currentHref
                            .substringBefore('?')
                            .substringBefore('#')
                            .trimEnd('/')
                            .substringAfterLast('/')
                        val ref = parseSnapshotFilename(filename)
                        if (ref != null) {
                            byRef[ref] = currentEtag
                            deviceIds += ref.deviceId
                            check(byRef.size <= ConnectivityStatsProtocol.MAX_REMOTE_FILES) {
                                "Too many connectivity snapshot files"
                            }
                            check(deviceIds.size <= ConnectivityStatsProtocol.MAX_REMOTE_DEVICES) {
                                "Too many connectivity sync devices"
                            }
                        }
                        inResponse = false
                        currentTag = ""
                        textBuf.setLength(0)
                    }
                }
            }
            factory.newSAXParser().parse(InputSource(StringReader(xml)), handler)
            return byRef.entries.map { (ref, etag) -> ListedRemoteSnapshot(ref, etag) }
        }
    }
}
