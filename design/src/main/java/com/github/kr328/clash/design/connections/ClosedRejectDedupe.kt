package com.github.kr328.clash.design.connections

import com.github.kr328.clash.core.model.Connection
import com.github.kr328.clash.design.adapter.ClosedEntry

private val REJECT_CHAIN_LEAFS = setOf("REJECT", "REJECT-DROP", "PASS")

/** 是否为 REJECT / REJECT-DROP / PASS 出站 */
fun Connection.isRejectOutbound(): Boolean {
    val leaf = chains.substringBefore('[').trim()
    return leaf in REJECT_CHAIN_LEAFS
}

/**
 * REJECT 去重键：相同目标（host → sourceIP → 进程名）+ 相同规则原因（rule / payload / detail）。
 * 三者皆无时不 dedupe。
 */
fun Connection.rejectDedupeKey(): String? {
    if (!isRejectOutbound()) return null
    val target = metadata?.host?.takeIf { it.isNotBlank() }
        ?: metadata?.sourceIP?.takeIf { it.isNotBlank() }
        ?: metadata?.process?.takeIf { it.isNotBlank() }
        ?: return null
    return "$target|$rule|$rulePayload|$ruleDetail"
}

/**
 * 写入已关闭列表：REJECT 按 [rejectDedupeKey] 只保留 [closedAt] 最新的一条；其它连接仍按 id 追加。
 * 使用增量索引 [rejectIndexByKey] 与 [closedIds] 保持 O(1) 插入/替换。
 * @return 列表是否发生变化
 */
fun MutableList<ClosedEntry>.upsertClosedEntry(
    entry: ClosedEntry,
    rejectIndexByKey: MutableMap<String, Int>,
    closedIds: MutableSet<String>,
): Boolean {
    val dedupeKey = entry.connection.rejectDedupeKey()
    if (dedupeKey == null) {
        add(entry)
        closedIds.add(entry.connection.id)
        return true
    }
    val index = rejectIndexByKey[dedupeKey]
    if (index == null || index !in indices || this[index].connection.rejectDedupeKey() != dedupeKey) {
        rejectIndexByKey[dedupeKey] = size
        add(entry)
        closedIds.add(entry.connection.id)
        return true
    }
    val existing = this[index]
    if (entry.closedAt > existing.closedAt ||
        (entry.closedAt == existing.closedAt && entry.connection.id != existing.connection.id)
    ) {
        this[index] = entry
        if (existing.connection.id != entry.connection.id) {
            closedIds.remove(existing.connection.id)
            closedIds.add(entry.connection.id)
        }
        return true
    }
    return false
}

/** 重建 [rejectIndexByKey] 与 [closedIds]（仅在初始化加载或裁剪排序后调用）。 */
fun List<ClosedEntry>.rebuildClosedIndexes(
    rejectIndexByKey: MutableMap<String, Int>,
    closedIds: MutableSet<String>,
) {
    rejectIndexByKey.clear()
    closedIds.clear()
    forEachIndexed { index, entry ->
        closedIds.add(entry.connection.id)
        entry.connection.rejectDedupeKey()?.let { key ->
            rejectIndexByKey[key] = index
        }
    }
}

/**
 * 写入已关闭列表：REJECT 按 [rejectDedupeKey] 只保留 [closedAt] 最新的一条；其它连接仍按 id 追加。
 * @return 列表是否发生变化
 */
fun MutableList<ClosedEntry>.upsertClosedEntry(entry: ClosedEntry): Boolean {
    val dedupeKey = entry.connection.rejectDedupeKey()
    if (dedupeKey == null) {
        add(entry)
        return true
    }
    val index = indexOfFirst { it.connection.rejectDedupeKey() == dedupeKey }
    if (index < 0) {
        add(entry)
        return true
    }
    val existing = this[index]
    if (entry.closedAt > existing.closedAt ||
        (entry.closedAt == existing.closedAt && entry.connection.id != existing.connection.id)
    ) {
        this[index] = entry
        return true
    }
    return false
}

/** 从磁盘恢复后压实 REJECT 重复项 */
fun List<ClosedEntry>.compactRejectClosedEntries(): List<ClosedEntry> {
    val out = ArrayList<ClosedEntry>(size)
    val indexByKey = HashMap<String, Int>()
    for (entry in this) {
        val dedupeKey = entry.connection.rejectDedupeKey()
        if (dedupeKey == null) {
            out.add(entry)
            continue
        }
        val existingIdx = indexByKey[dedupeKey]
        if (existingIdx == null) {
            indexByKey[dedupeKey] = out.size
            out.add(entry)
        } else if (entry.closedAt >= out[existingIdx].closedAt) {
            out[existingIdx] = entry
        }
    }
    return out
}

/**
 * 纯函数：若 [entries] 超出 [max]，在后台线程排序（保持 closedAt 升序）并淘汰头部最旧条目。
 * 返回 null 表示未超限，无需裁剪或重建索引。
 */
fun trimClosedEntriesToMax(entries: List<ClosedEntry>, max: Int): List<ClosedEntry>? {
    val limit = max.coerceAtLeast(0)
    val excess = entries.size - limit
    if (excess <= 0) return null
    if (limit == 0) return emptyList()
    var monotonic = true
    for (i in 1 until entries.size) {
        if (entries[i].closedAt < entries[i - 1].closedAt) {
            monotonic = false
            break
        }
    }
    val ordered = if (monotonic) entries else entries.sortedBy { it.closedAt }
    return ArrayList(ordered.subList(excess, ordered.size))
}
