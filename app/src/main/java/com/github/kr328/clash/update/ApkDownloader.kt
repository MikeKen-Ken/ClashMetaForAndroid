package com.github.kr328.clash.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.github.kr328.clash.common.compat.versionCodeCompat
import com.github.kr328.clash.service.util.SharedHttpClient
import com.github.kr328.clash.service.util.useCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

@Serializable
data class StagedUpdateMeta(
    val versionCode: Long,
    val versionName: String,
    val fileName: String,
    val updatedAtMillis: Long,
    val sizeBytes: Long,
)

/**
 * 将远端 APK 下载到应用缓存目录，并支持原子落盘的预下载缓存与过期清理。
 * 直连失败时按镜像列表回退。
 */
internal object ApkDownloader {
    private const val TAG = "ApkDownloader"
    private const val CACHE_DIR_NAME = "app-update"
    private const val STAGED_META_FILE = "staged-update.json"
    private const val MAX_VERIFIED_CACHE_ENTRIES = 4

    private data class VerifiedApkCacheKey(
        val path: String,
        val size: Long,
        val mtime: Long,
        val installedVersionCode: Long,
        val expectedVersionCode: Long,
        val expectedSha256: String,
    )

    private val verifiedCacheLock = Any()
    private val verifiedApkCache = object : LinkedHashMap<VerifiedApkCacheKey, Boolean>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<VerifiedApkCacheKey, Boolean>?): Boolean =
            size > MAX_VERIFIED_CACHE_ENTRIES
    }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val http: OkHttpClient by lazy {
        SharedHttpClient.base.newBuilder()
            .readTimeout(5, TimeUnit.MINUTES)
            .followRedirects(true)
            .followSslRedirects(false)
            .addNetworkInterceptor { chain ->
                val req = chain.request()
                if (!req.url.isHttps) {
                    throw IllegalStateException("拒绝非 HTTPS 下载连接：${req.url}")
                }
                chain.proceed(req)
            }
            .build()
    }

    private fun cacheDir(context: Context): File {
        return File(context.cacheDir, CACHE_DIR_NAME)
    }

    private fun safeApkFileName(rawName: String): String {
        return File(rawName).name.takeIf {
            it.isNotBlank() && it != "." && it != ".." && it.endsWith(".apk", ignoreCase = true)
        } ?: "app-update.apk"
    }

    private fun readStagedMeta(dir: File): StagedUpdateMeta? {
        val metaFile = File(dir, STAGED_META_FILE)
        if (!metaFile.exists()) return null
        return runCatching {
            json.decodeFromString(StagedUpdateMeta.serializer(), metaFile.readText())
        }.getOrNull()
    }

    private fun writeStagedMeta(dir: File, meta: StagedUpdateMeta) {
        val metaFile = File(dir, STAGED_META_FILE)
        val tmpFile = File(dir, "$STAGED_META_FILE.tmp")
        tmpFile.writeText(json.encodeToString(StagedUpdateMeta.serializer(), meta))
        if (!tmpFile.renameTo(metaFile)) {
            metaFile.writeText(tmpFile.readText())
            tmpFile.delete()
        }
    }

    private fun resolveSafeChild(dir: File, fileName: String): File? {
        val safeName = safeApkFileName(fileName)
        val candidate = File(dir, safeName)
        return runCatching {
            if (candidate.canonicalFile.parentFile == dir.canonicalFile) candidate else null
        }.getOrNull()
    }

    fun findValidStagedApk(context: Context, remote: RemoteApk): File? {
        val dir = cacheDir(context)
        val meta = readStagedMeta(dir) ?: return null
        if (!AppUpdatePolicy.doesStagedApkMatchRemote(
                stagedVersionCode = meta.versionCode,
                stagedVersionName = meta.versionName,
                stagedUpdatedAtMs = meta.updatedAtMillis,
                remoteVersionCode = remote.versionCode,
                remoteVersionName = remote.versionName,
                remoteUpdatedAtMs = remote.updatedAtMillis,
            )
        ) {
            return null
        }
        val apk = resolveSafeChild(dir, meta.fileName) ?: return null
        if (!apk.exists() || apk.length() != meta.sizeBytes || apk.length() <= 4L) {
            return null
        }
        return runCatching {
            verifyDownloadedApk(
                context = context,
                apkFile = apk,
                expectedVersionCode = remote.versionCode,
                expectedSha256 = remote.expectedSha256,
            )
            apk
        }.getOrNull()
    }

    fun findAnyNewerStagedApk(context: Context): Pair<StagedUpdateMeta, File>? {
        val dir = cacheDir(context)
        val meta = readStagedMeta(dir) ?: return null
        val packageInfo = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0)
        }.getOrNull() ?: return null
        if (!AppUpdatePolicy.isStagedApkNewerThanInstalled(
                stagedVersionCode = meta.versionCode,
                stagedUpdatedAtMs = meta.updatedAtMillis,
                installedVersionCode = packageInfo.versionCodeCompat,
                installedUpdatedAtMs = packageInfo.lastUpdateTime,
            )
        ) {
            return null
        }
        val apk = resolveSafeChild(dir, meta.fileName) ?: return null
        if (!apk.exists() || apk.length() != meta.sizeBytes || apk.length() <= 4L) {
            return null
        }
        return runCatching {
            verifyDownloadedApk(
                context = context,
                apkFile = apk,
                installedVersionCode = packageInfo.versionCodeCompat,
                expectedVersionCode = meta.versionCode,
            )
            meta to apk
        }.getOrNull()
    }

    fun cleanupObsoleteStagedApks(context: Context) {
        val dir = cacheDir(context)
        if (!dir.exists()) return
        val packageInfo = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0)
        }.getOrNull() ?: return
        val meta = readStagedMeta(dir)
        val keepFile = if (meta != null && AppUpdatePolicy.isStagedApkNewerThanInstalled(
                stagedVersionCode = meta.versionCode,
                stagedUpdatedAtMs = meta.updatedAtMillis,
                installedVersionCode = packageInfo.versionCodeCompat,
                installedUpdatedAtMs = packageInfo.lastUpdateTime,
            )
        ) {
            resolveSafeChild(dir, meta.fileName)?.name
        } else {
            null
        }
        dir.listFiles()?.forEach { file ->
            val shouldKeep = keepFile != null && (file.name == keepFile || file.name == STAGED_META_FILE)
            if (!shouldKeep) {
                evictVerifiedApkCache(file)
                file.delete()
            }
        }
    }

    suspend fun download(
        context: Context,
        remote: RemoteApk,
        onProgress: ((downloaded: Long, total: Long) -> Unit)? = null,
    ): File = withContext(Dispatchers.IO) {
        findValidStagedApk(context, remote)?.let { cached ->
            Log.i(TAG, "Reusing verified staged APK: ${cached.name} (${cached.length()} bytes)")
            return@withContext cached
        }

        val dir = cacheDir(context).apply {
            if (!exists()) mkdirs()
        }

        val safeFileName = safeApkFileName(remote.fileName)
        val target = File(dir, safeFileName)
        val partFile = File(dir, "$safeFileName.${System.nanoTime()}.part")
        require(target.canonicalFile.parentFile == dir.canonicalFile) {
            "Invalid update filename: ${remote.fileName}"
        }
        require(partFile.canonicalFile.parentFile == dir.canonicalFile) {
            "Invalid update temp filename: ${remote.fileName}"
        }
        val urls = buildList {
            add(remote.downloadUrl)
            addAll(AppUpdateChecker.mirrorDownloadUrls(safeFileName))
        }.distinct()

        var lastError: Exception? = null
        for (url in urls) {
            try {
                Log.i(TAG, "Starting APK download: $url")
                downloadToFile(url, partFile, onProgress)
                if (partFile.exists() && partFile.length() > 4L) {
                    val installedVersionCode = installedVersionCode(context)
                    verifyDownloadedApk(
                        context = context,
                        apkFile = partFile,
                        installedVersionCode = installedVersionCode,
                        expectedVersionCode = remote.versionCode,
                        expectedSha256 = remote.expectedSha256,
                    )
                    // Clear previous staged APKs/parts only after the new APK passes signature verification.
                    dir.listFiles()?.forEach { file ->
                        if (file.absolutePath != partFile.absolutePath) {
                            evictVerifiedApkCache(file)
                            file.delete()
                        }
                    }
                    evictVerifiedApkCache(partFile)
                    if (!partFile.renameTo(target)) {
                        partFile.copyTo(target, overwrite = true)
                        partFile.delete()
                    }
                    recordVerifiedApkCache(target, installedVersionCode, remote.versionCode, remote.expectedSha256)
                    writeStagedMeta(
                        dir,
                        StagedUpdateMeta(
                            versionCode = remote.versionCode,
                            versionName = remote.versionName,
                            fileName = safeFileName,
                            updatedAtMillis = remote.updatedAtMillis,
                            sizeBytes = target.length(),
                        ),
                    )
                    Log.i(TAG, "下载并校验完成：${target.length()} bytes")
                    return@withContext target
                }
                lastError = IllegalStateException("下载失败：文件无效（$url）")
            } catch (e: Exception) {
                if (e is CancellationException) {
                    partFile.delete()
                    throw e
                }
                lastError = e
                Log.i(TAG, "下载失败，尝试下一源：${e.message}")
                if (partFile.exists()) partFile.delete()
            }
        }

        throw lastError ?: IllegalStateException("下载失败：无可用下载源")
    }

    private suspend fun downloadToFile(
        url: String,
        target: File,
        onProgress: ((downloaded: Long, total: Long) -> Unit)?,
    ) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "ClashMetaForAndroid-AppUpdate")
            .get()
            .build()

        http.newCall(request).useCancellable { response ->
            val code = response.code
            if (!response.isSuccessful) {
                val msg = when (code) {
                    403 -> "下载被拒绝（HTTP 403）：$url"
                    else -> "下载失败：HTTP $code（$url）"
                }
                throw IllegalStateException(msg)
            }
            val body = response.body ?: throw IllegalStateException("下载失败：空响应体（$url）")
            val total = body.contentLength()
            var downloaded = 0L

            body.byteStream().use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        onProgress?.invoke(downloaded, total)
                    }
                    output.flush()
                }
            }
            if (total > 0L && downloaded != total) {
                throw IllegalStateException("下载文件不完整：$downloaded / $total bytes（$url）")
            }
        }
    }

    private fun extractCertificateBytes(info: PackageInfo): Set<List<Byte>> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet()
            val signers = if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
            return signers?.map { it.toByteArray().toList() }?.toSet().orEmpty()
        }
        @Suppress("DEPRECATION")
        return info.signatures?.map { it.toByteArray().toList() }?.toSet().orEmpty()
    }

    private fun installedVersionCode(context: Context): Long = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionCodeCompat
    }.getOrDefault(-1L)

    private fun verifiedCacheKeyOf(
        apkFile: File,
        installedVersionCode: Long,
        expectedVersionCode: Long?,
        expectedSha256: String?,
    ): VerifiedApkCacheKey? {
        if (installedVersionCode < 0L) return null
        val size = apkFile.length()
        val mtime = apkFile.lastModified()
        if (size <= 4L || mtime <= 0L) return null
        val path = runCatching { apkFile.canonicalPath }.getOrElse { apkFile.absolutePath }
        return VerifiedApkCacheKey(
            path = path,
            size = size,
            mtime = mtime,
            installedVersionCode = installedVersionCode,
            expectedVersionCode = expectedVersionCode ?: -1L,
            expectedSha256 = expectedSha256?.trim()?.lowercase(Locale.ROOT).orEmpty(),
        )
    }

    private fun recordVerifiedApkCache(
        apkFile: File,
        installedVersionCode: Long,
        expectedVersionCode: Long?,
        expectedSha256: String?,
    ) {
        val key = verifiedCacheKeyOf(apkFile, installedVersionCode, expectedVersionCode, expectedSha256) ?: return
        synchronized(verifiedCacheLock) {
            verifiedApkCache[key] = true
        }
    }

    private fun evictVerifiedApkCache(file: File) {
        val path = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
        synchronized(verifiedCacheLock) {
            verifiedApkCache.keys.removeAll { it.path == path }
        }
    }

    private fun verifyDownloadedApk(
        context: Context,
        apkFile: File,
        installedVersionCode: Long = installedVersionCode(context),
        expectedVersionCode: Long? = null,
        expectedSha256: String? = null,
    ) {
        val cacheKey = verifiedCacheKeyOf(apkFile, installedVersionCode, expectedVersionCode, expectedSha256)
        if (cacheKey != null) {
            val hit = synchronized(verifiedCacheLock) { verifiedApkCache.containsKey(cacheKey) }
            if (hit) return
        }
        try {
            verifyDownloadedApkUncached(
                context = context,
                apkFile = apkFile,
                installedVersionCode = installedVersionCode,
                expectedVersionCode = expectedVersionCode,
                expectedSha256 = expectedSha256,
            )
        } catch (error: Throwable) {
            if (cacheKey != null) {
                synchronized(verifiedCacheLock) { verifiedApkCache.remove(cacheKey) }
            }
            throw error
        }
        if (cacheKey != null) {
            synchronized(verifiedCacheLock) { verifiedApkCache[cacheKey] = true }
        }
    }

    internal fun validateDownloadedApkVersionCode(
        archiveVersionCode: Long,
        installedVersionCode: Long,
        expectedVersionCode: Long?,
    ): String? {
        if (archiveVersionCode <= 0L) {
            return "APK versionCode 无效（$archiveVersionCode）"
        }
        if (installedVersionCode > 0L && archiveVersionCode < installedVersionCode) {
            return "拒绝安装低版本 APK（已安装 $installedVersionCode，下载 $archiveVersionCode）"
        }
        if (expectedVersionCode != null && expectedVersionCode > 0L && archiveVersionCode != expectedVersionCode) {
            return "APK versionCode 与远端元数据不一致（预期 $expectedVersionCode，实际 $archiveVersionCode）"
        }
        return null
    }

    internal fun validateDownloadedApkCertificates(
        archiveCerts: Set<List<Byte>>,
        installedCerts: Set<List<Byte>>,
    ): String? {
        if (archiveCerts.isEmpty() || installedCerts.isEmpty()) {
            return "APK 签名证书缺失，已 fail-closed 拒绝安装"
        }
        if (archiveCerts.intersect(installedCerts).isEmpty()) {
            return "APK 签名证书与当前已安装应用不一致，已拒绝安装"
        }
        return null
    }

    internal fun validateApkSha256(actualHex: String, expectedHex: String?): String? {
        val expected = expectedHex?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (expected.isEmpty()) return null
        if (!Regex("^[0-9a-f]{64}$").matches(expected)) {
            return "远端 SHA-256 校验值格式无效"
        }
        val actual = actualHex.trim().lowercase(Locale.ROOT)
        if (actual != expected) {
            return "APK SHA-256 校验失败（预期 $expected，实际 $actual）"
        }
        return null
    }

    internal fun computeSha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun verifyDownloadedApkUncached(
        context: Context,
        apkFile: File,
        installedVersionCode: Long,
        expectedVersionCode: Long?,
        expectedSha256: String?,
    ) {
        if (!expectedSha256.isNullOrBlank()) {
            val shaError = validateApkSha256(computeSha256Hex(apkFile), expectedSha256)
            if (shaError != null) {
                throw IllegalStateException(shaError)
            }
        }
        val header = ByteArray(4)
        val readHeader = apkFile.inputStream().use { it.read(header) }
        if (readHeader < 4 ||
            header[0] != 0x50.toByte() ||
            header[1] != 0x4B.toByte() ||
            header[2] != 0x03.toByte() ||
            header[3] != 0x04.toByte()
        ) {
            throw IllegalStateException("下载产物不是有效的 APK/ZIP 文件")
        }
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val archiveInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
            ?: throw IllegalStateException("无法解析下载的 APK 包信息")
        if (archiveInfo.packageName != context.packageName) {
            throw IllegalStateException(
                "APK 包名不匹配（预期 ${context.packageName}，实际 ${archiveInfo.packageName}），已拒绝安装"
            )
        }
        val versionError = validateDownloadedApkVersionCode(
            archiveVersionCode = archiveInfo.versionCodeCompat,
            installedVersionCode = installedVersionCode,
            expectedVersionCode = expectedVersionCode,
        )
        if (versionError != null) {
            throw IllegalStateException(versionError)
        }
        archiveInfo.applicationInfo?.let { appInfo ->
            appInfo.sourceDir = apkFile.absolutePath
            appInfo.publicSourceDir = apkFile.absolutePath
        }
        val archiveCerts = extractCertificateBytes(archiveInfo)
        val installedInfo = pm.getPackageInfo(context.packageName, flags)
        val installedCerts = extractCertificateBytes(installedInfo)
        val certError = validateDownloadedApkCertificates(archiveCerts, installedCerts)
        if (certError != null) {
            throw IllegalStateException(certError)
        }
    }
}