package com.github.kr328.clash.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 将远端 APK 下载到应用缓存目录。
 * 直连失败时按镜像列表回退。
 */
internal object ApkDownloader {
    private const val TAG = "ApkDownloader"

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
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

    suspend fun download(
        context: Context,
        remote: RemoteApk,
        onProgress: ((downloaded: Long, total: Long) -> Unit)? = null,
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "app-update").apply {
            if (!exists()) mkdirs()
        }
        dir.listFiles()?.forEach { it.delete() }

        val safeFileName = File(remote.fileName).name.takeIf {
            it.isNotBlank() && it != "." && it != ".." && it.endsWith(".apk", ignoreCase = true)
        } ?: "app-update.apk"
        val target = File(dir, safeFileName)
        require(target.canonicalFile.parentFile == dir.canonicalFile) {
            "Invalid update filename: ${remote.fileName}"
        }
        val urls = buildList {
            add(remote.downloadUrl)
            addAll(AppUpdateChecker.mirrorDownloadUrls(safeFileName))
        }.distinct()

        var lastError: Exception? = null
        for (url in urls) {
            try {
                Log.i(TAG, "Starting APK download: $url")
                downloadToFile(url, target, onProgress)
                if (target.exists() && target.length() > 4L) {
                    verifyDownloadedApk(context, target)
                    Log.i(TAG, "下载并校验完成：${target.length()} bytes")
                    return@withContext target
                }
                lastError = IllegalStateException("下载失败：文件无效（$url）")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                lastError = e
                Log.i(TAG, "下载失败，尝试下一源：${e.message}")
                if (target.exists()) target.delete()
            }
        }

        throw lastError ?: IllegalStateException("下载失败：无可用下载源")
    }

    private fun downloadToFile(
        url: String,
        target: File,
        onProgress: ((downloaded: Long, total: Long) -> Unit)?,
    ) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "ClashMetaForAndroid-AppUpdate")
            .get()
            .build()

        http.newCall(request).execute().use { response ->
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

    private fun verifyDownloadedApk(context: Context, apkFile: File) {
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
        archiveInfo.applicationInfo?.let { appInfo ->
            appInfo.sourceDir = apkFile.absolutePath
            appInfo.publicSourceDir = apkFile.absolutePath
        }
        val archiveCerts = extractCertificateBytes(archiveInfo)
        val installedInfo = pm.getPackageInfo(context.packageName, flags)
        val installedCerts = extractCertificateBytes(installedInfo)
        if (archiveCerts.isEmpty() || (installedCerts.isNotEmpty() && archiveCerts.intersect(installedCerts).isEmpty())) {
            throw IllegalStateException("APK 签名证书校验失败或与当前已安装应用签名不一致")
        }
    }
}