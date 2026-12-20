package com.github.kr328.clash.design.store

import android.content.Context
import com.github.kr328.clash.design.adapter.ClosedEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.util.UUID

/**
 * 已关闭连接持久化（与桌面端一致）：
 * 仅按条数上限保留 closedAt 最新的记录，无时间限制。
 * 调用方应对写盘做节流，避免连接快照高频刷新时整表反复写入。
 */
@OptIn(ExperimentalSerializationApi::class)
object ClosedConnectionsStorage {
    private const val FILE_NAME = "closed_connections.json"

    /** 默认条数上限，与桌面端 DEFAULT_CLOSED_CONNECTIONS_LIMIT 一致 */
    const val DEFAULT_MAX_CLOSED_COUNT = 5000

    /** 可选上限中的最大值，用于无设置时的硬顶 */
    const val ABSOLUTE_MAX_CLOSED_COUNT = 20000

    private val json = Json { ignoreUnknownKeys = true }
    private val listSerializer = ListSerializer(ClosedEntry.serializer())
    private val mutex = Mutex()

    fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    fun trimToMaxCount(
        entries: List<ClosedEntry>,
        maxCount: Int = DEFAULT_MAX_CLOSED_COUNT,
    ): List<ClosedEntry> {
        val cap = maxCount.coerceIn(1, ABSOLUTE_MAX_CLOSED_COUNT)
        if (entries.size <= cap) return entries
        return entries.sortedByDescending { it.closedAt }.take(cap)
    }

    suspend fun load(context: Context, maxCount: Int = DEFAULT_MAX_CLOSED_COUNT): List<ClosedEntry> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                try {
                    val f = file(context)
                    if (!f.exists() || f.length() == 0L) return@withLock emptyList()
                    val loaded = BufferedInputStream(f.inputStream()).use { input ->
                        json.decodeFromStream(listSerializer, input)
                    }
                    trimToMaxCount(loaded, maxCount)
                } catch (_: Throwable) {
                    emptyList()
                }
            }
        }

    suspend fun save(
        context: Context,
        entries: List<ClosedEntry>,
        maxCount: Int = DEFAULT_MAX_CLOSED_COUNT,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            var tmp: File? = null
            try {
                val trimmed = trimToMaxCount(entries, maxCount)
                val f = file(context)
                if (trimmed.isEmpty()) {
                    if (f.exists()) f.delete()
                    return@withLock
                }
                f.parentFile?.mkdirs()
                tmp = File(f.parentFile, "${f.name}.${UUID.randomUUID()}.tmp")
                BufferedOutputStream(tmp.outputStream()).use { output ->
                    json.encodeToStream(listSerializer, trimmed, output)
                    output.flush()
                }
                if (!tmp.renameTo(f)) {
                    tmp.copyTo(f, overwrite = true)
                }
            } catch (_: Throwable) {
            } finally {
                tmp?.delete()
            }
        }
    }
}
