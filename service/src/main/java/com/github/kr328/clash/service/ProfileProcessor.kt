package com.github.kr328.clash.service

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.service.data.Database
import com.github.kr328.clash.service.data.Imported
import com.github.kr328.clash.service.data.ImportedDao
import com.github.kr328.clash.service.data.Pending
import com.github.kr328.clash.service.data.PendingDao
import com.github.kr328.clash.service.model.Profile
import com.github.kr328.clash.service.remote.IFetchObserver
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.SharedHttpClient
import com.github.kr328.clash.service.util.importedDir
import com.github.kr328.clash.service.util.pendingDir
import com.github.kr328.clash.service.util.processingDir
import com.github.kr328.clash.service.util.sendProfileChanged
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.math.BigDecimal
import java.util.*
import java.util.concurrent.TimeUnit

object ProfileProcessor {
    private val profileLock = Mutex()
    private val processLock = Mutex()
    private val userInfoClient by lazy {
        SharedHttpClient.base.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private data class SubscriptionUserInfo(
        val upload: Long = 0L,
        val download: Long = 0L,
        val total: Long = 0L,
        val expire: Long = 0L,
    )

    private fun parseSubscriptionUserInfo(header: String): SubscriptionUserInfo {
        var upload = 0L
        var download = 0L
        var total = 0L
        var expire = 0L
        for (flag in header.split(";")) {
            val idx = flag.indexOf('=')
            if (idx <= 0) continue
            val key = flag.substring(0, idx).trim().lowercase(Locale.ROOT)
            val value = flag.substring(idx + 1).trim()
            if (value.isEmpty()) continue
            when {
                key.contains("upload") -> {
                    upload = value.substringBefore('.').toBigDecimalOrNull()?.longValueExactOrNull() ?: upload
                }
                key.contains("download") -> {
                    download = value.substringBefore('.').toBigDecimalOrNull()?.longValueExactOrNull() ?: download
                }
                key.contains("total") -> {
                    total = value.substringBefore('.').toBigDecimalOrNull()?.longValueExactOrNull() ?: total
                }
                key.contains("expire") -> {
                    value.toDoubleOrNull()?.let { seconds ->
                        if (seconds.isFinite() && seconds >= 0) {
                            expire = (seconds * 1000.0).toLong()
                        }
                    }
                }
            }
        }
        return SubscriptionUserInfo(upload, download, total, expire)
    }

    private fun BigDecimal.longValueExactOrNull(): Long? = runCatching { longValueExact() }.getOrNull()

    private fun fetchSubscriptionUserInfo(context: Context, url: String): SubscriptionUserInfo? {
        if (!url.startsWith("https://", true)) return null
        return runCatching {
            val versionName = context.packageManager.getPackageInfo(context.packageName, 0).versionName
            val ua = "ClashMetaForAndroid/$versionName"
            val headReq = Request.Builder()
                .url(url)
                .head()
                .header("User-Agent", ua)
                .build()
            userInfoClient.newCall(headReq).execute().use { resp ->
                val raw = resp.headers["subscription-userinfo"]
                if (resp.isSuccessful && !raw.isNullOrBlank()) {
                    return@runCatching parseSubscriptionUserInfo(raw)
                }
            }
            val rangeReq = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", ua)
                .header("Range", "bytes=0-0")
                .build()
            userInfoClient.newCall(rangeReq).execute().use { resp ->
                val raw = resp.headers["subscription-userinfo"]
                if (resp.isSuccessful && !raw.isNullOrBlank()) {
                    parseSubscriptionUserInfo(raw)
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    suspend fun apply(context: Context, uuid: UUID, callback: IFetchObserver? = null) {
        Database.awaitMigration()
        withContext(NonCancellable) {
            processLock.withLock {
                val snapshot = profileLock.withLock {
                    val pending = PendingDao().queryByUUID(uuid)
                        ?: throw IllegalArgumentException("profile $uuid not found")

                    pending.enforceFieldValid()

                    context.processingDir.deleteRecursively()
                    context.processingDir.mkdirs()

                    context.pendingDir.resolve(pending.uuid.toString())
                        .copyWithoutProvidersTo(context.processingDir)

                    pending
                }

                val force = snapshot.type != Profile.Type.File
                var cb = callback
                var fetchException: Exception? = null

                try {
                    Clash.fetchAndValid(context.processingDir, snapshot.source, force) {
                        try {
                            cb?.updateStatus(it)
                        } catch (e: Exception) {
                            cb = null

                            Log.w("Report fetch status: $e", e)
                        }
                    }.await()
                } catch (e: Exception) {
                    fetchException = e
                }

                val userInfo = if (fetchException == null && snapshot.type == Profile.Type.Url) {
                    withContext(Dispatchers.IO) {
                        fetchSubscriptionUserInfo(context, snapshot.source)
                    }
                } else {
                    null
                }
                val fetchError = fetchException

                profileLock.withLock {
                    if (PendingDao().queryByUUID(snapshot.uuid) != snapshot) {
                        if (fetchError != null) {
                            throw fetchError
                        }
                        return@withLock
                    }

                    val old = ImportedDao().queryByUUID(snapshot.uuid)
                    val metadataOnlyFallback = fetchError != null &&
                        snapshot.type == Profile.Type.Url &&
                        old != null &&
                        old.source == snapshot.source

                    if (fetchError != null && !metadataOnlyFallback) {
                        throw fetchError
                    }

                    if (!metadataOnlyFallback) {
                        commitProfileDirPreservingProviders(
                            srcDir = context.processingDir,
                            destDir = context.importedDir.resolve(snapshot.uuid.toString()),
                        )
                    }

                    val preserveOldStats = old != null &&
                        (metadataOnlyFallback || (userInfo == null && old.source == snapshot.source))
                    val upload = if (preserveOldStats) old!!.upload else (userInfo?.upload ?: 0L)
                    val download = if (preserveOldStats) old!!.download else (userInfo?.download ?: 0L)
                    val total = if (preserveOldStats) old!!.total else (userInfo?.total ?: 0L)
                    val expire = if (preserveOldStats) old!!.expire else (userInfo?.expire ?: 0L)

                    val new = Imported(
                        snapshot.uuid,
                        snapshot.name,
                        snapshot.type,
                        snapshot.source,
                        snapshot.interval,
                        upload,
                        download,
                        total,
                        expire,
                        old?.createdAt ?: System.currentTimeMillis()
                    )
                    Database.database.withTransaction {
                        if (old != null) {
                            ImportedDao().update(new)
                        } else {
                            ImportedDao().insert(new)
                        }

                        PendingDao().remove(snapshot.uuid)
                    }

                    context.pendingDir.resolve(snapshot.uuid.toString())
                        .deleteRecursively()

                    context.sendProfileChanged(snapshot.uuid)
                }
            }
        }
    }

    suspend fun update(context: Context, uuid: UUID, callback: IFetchObserver?) {
        Database.awaitMigration()
        withContext(NonCancellable) {
            processLock.withLock {
                val snapshot = profileLock.withLock {
                    val imported = ImportedDao().queryByUUID(uuid)
                        ?: throw IllegalArgumentException("profile $uuid not found")

                    context.processingDir.deleteRecursively()
                    context.processingDir.mkdirs()

                    context.importedDir.resolve(imported.uuid.toString())
                        .copyWithoutProvidersTo(context.processingDir)

                    imported
                }

                var cb = callback

                Clash.fetchAndValid(context.processingDir, snapshot.source, true) {
                    try {
                        cb?.updateStatus(it)
                    } catch (e: Exception) {
                        cb = null

                        Log.w("Report fetch status: $e", e)
                    }
                }.await()

                val userInfo = if (snapshot.type == Profile.Type.Url) {
                    withContext(Dispatchers.IO) {
                        fetchSubscriptionUserInfo(context, snapshot.source)
                    }
                } else {
                    null
                }

                profileLock.withLock {
                    val latest = ImportedDao().queryByUUID(snapshot.uuid)
                    if (latest != null) {
                        commitProfileDirPreservingProviders(
                            srcDir = context.processingDir,
                            destDir = context.importedDir.resolve(snapshot.uuid.toString()),
                        )
                        if (userInfo != null) {
                            ImportedDao().update(
                                latest.copy(
                                    upload = userInfo.upload,
                                    download = userInfo.download,
                                    total = userInfo.total,
                                    expire = userInfo.expire,
                                )
                            )
                        }

                        context.sendProfileChanged(snapshot.uuid)
                    }
                }
            }
        }
    }

    suspend fun delete(context: Context, uuid: UUID) {
        Database.awaitMigration()
        withContext(NonCancellable) {
            profileLock.withLock {
                Database.database.withTransaction {
                    ImportedDao().remove(uuid)
                    PendingDao().remove(uuid)
                }

                val pending = context.pendingDir.resolve(uuid.toString())
                val imported = context.importedDir.resolve(uuid.toString())

                pending.deleteRecursively()
                imported.deleteRecursively()

                context.sendProfileChanged(uuid)
            }
        }
    }

    suspend fun release(context: Context, uuid: UUID): Boolean {
        Database.awaitMigration()
        return withContext(NonCancellable) {
            profileLock.withLock {
                PendingDao().remove(uuid)

                context.pendingDir.resolve(uuid.toString()).deleteRecursively()
            }
        }
    }

    suspend fun active(context: Context, uuid: UUID) {
        Database.awaitMigration()
        withContext(NonCancellable) {
            profileLock.withLock {
                if (ImportedDao().exists(uuid)) {
                    val store = ServiceStore(context)

                    store.activeProfile = uuid

                    context.sendProfileChanged(uuid)
                }
            }
        }
    }

    private fun Pending.enforceFieldValid() {
        val scheme = Uri.parse(source)?.scheme?.lowercase(Locale.getDefault())

        when {
            name.isBlank() ->
                throw IllegalArgumentException("Empty name")

            source.isEmpty() && type != Profile.Type.File ->
                throw IllegalArgumentException("Invalid url")

            source.isNotEmpty() && scheme != "https" && scheme != "http" && scheme != "content" ->
                throw IllegalArgumentException("Unsupported url $source")

            interval != 0L && TimeUnit.MILLISECONDS.toMinutes(interval) < 15 ->
                throw IllegalArgumentException("Invalid interval")
        }
    }

    /** 跳过 providers/ 规则缓存目录，避免订阅更新时无谓复制数 MB 的已缓存规则集。 */
    private fun java.io.File.copyWithoutProvidersTo(destDir: java.io.File) {
        destDir.mkdirs()
        if (!exists()) return
        listFiles().orEmpty().forEach { child ->
            if (child.name == "providers" && child.isDirectory) return@forEach
            val target = destDir.resolve(child.name)
            if (child.isDirectory) {
                child.copyRecursively(target, overwrite = true)
            } else {
                child.copyTo(target, overwrite = true)
            }
        }
    }

    /** 提交更新目录时先将旧目录重命名备份再落盘，避免磁盘满或复制失败导致旧配置丢失。 */
    private fun commitProfileDirPreservingProviders(srcDir: java.io.File, destDir: java.io.File) {
        val oldProviders = destDir.resolve("providers")
        val parent = destDir.parentFile
        val parkedProviders = if (parent != null && oldProviders.isDirectory) {
            parent.resolve(".providers_keep_${destDir.name}")
        } else {
            null
        }
        val backupDir = if (parent != null && destDir.exists()) {
            parent.resolve(".backup_${destDir.name}")
        } else {
            null
        }
        val parked = if (parkedProviders != null) {
            parkedProviders.deleteRecursively()
            oldProviders.renameTo(parkedProviders)
        } else {
            false
        }
        val backedUp = if (backupDir != null) {
            backupDir.deleteRecursively()
            destDir.renameTo(backupDir)
        } else {
            false
        }
        var committed = false
        try {
            if (!backedUp && destDir.exists()) {
                destDir.deleteRecursively()
            }
            if (!srcDir.renameTo(destDir)) {
                srcDir.copyRecursively(destDir, overwrite = true)
            }
            if (parked && parkedProviders != null) {
                val restored = destDir.resolve("providers")
                restored.deleteRecursively()
                if (!parkedProviders.renameTo(restored)) {
                    parkedProviders.copyRecursively(restored, overwrite = true)
                    parkedProviders.deleteRecursively()
                }
            }
            committed = true
            backupDir?.deleteRecursively()
        } finally {
            if (!committed && backedUp && backupDir != null && backupDir.exists()) {
                destDir.deleteRecursively()
                if (!backupDir.renameTo(destDir)) {
                    runCatching { backupDir.copyRecursively(destDir, overwrite = true) }
                    backupDir.deleteRecursively()
                }
            }
            if (parkedProviders != null && parkedProviders.exists()) {
                val restored = destDir.resolve("providers")
                if (!restored.exists()) {
                    if (!parkedProviders.renameTo(restored)) {
                        runCatching { parkedProviders.copyRecursively(restored, overwrite = true) }
                    }
                }
                parkedProviders.deleteRecursively()
            }
        }
    }
}