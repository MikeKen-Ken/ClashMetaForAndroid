package com.github.kr328.clash.service.connectivitysync

import android.content.Context
import android.os.Build
import android.util.AtomicFile
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.common.secret.SecretString
import com.github.kr328.clash.core.Clash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

object ConnectivityStatsSync {
    const val DEFAULT_INTERVAL_HOURS = 24
    val intervalOptions = arrayOf(1, 6, 12, 24, 48, 168)

    private const val PROTOCOL_VERSION = ConnectivityStatsProtocol.PROTOCOL_VERSION
    private const val STORE_VERSION = 2
    private const val STATE_FILE = "connectivity-sync-state.json"
    private const val MAX_ETAG_CACHE_ENTRIES = 64
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val etagCacheLock = Any()
    private val etagSnapshotCache =
        object : LinkedHashMap<RemoteSnapshotRef, Pair<String, DeviceSnapshot>>(MAX_ETAG_CACHE_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<RemoteSnapshotRef, Pair<String, DeviceSnapshot>>?,
            ): Boolean = size > MAX_ETAG_CACHE_ENTRIES
        }
    private val lastSyncCacheLock = Any()
    private var cachedLastSyncPath: String? = null
    private var cachedLastSyncMtime: Long = -1L
    private var cachedLastSyncLength: Long = -1L
    private var cachedLastSyncValue: Long = 0L

    internal fun isConfigured(settings: ConnectivitySyncSettings): Boolean =
        hasCredentials(settings) && settings.url.trim().startsWith("https://", ignoreCase = true)

    internal fun isConfiguredRaw(url: String, username: String, passwordStored: String): Boolean =
        url.isNotBlank() &&
            username.isNotBlank() &&
            SecretString.hasContent(passwordStored) &&
            url.trim().startsWith("https://", ignoreCase = true)

    internal fun hasCredentials(settings: ConnectivitySyncSettings): Boolean =
        settings.url.isNotBlank() && settings.username.isNotBlank() && settings.password.isNotBlank()

    /** Unix milliseconds of the last successful merge, 0 if this device never merged. */
    fun lastSyncAt(context: Context): Long {
        val file = context.filesDir.resolve(STATE_FILE)
        val absPath = file.absolutePath
        synchronized(lastSyncCacheLock) {
            val exists = file.exists()
            val mtime = if (exists) file.lastModified() else 0L
            val length = if (exists) file.length() else 0L
            if (cachedLastSyncPath == absPath && cachedLastSyncMtime == mtime && cachedLastSyncLength == length) {
                return cachedLastSyncValue
            }
            val ts = loadState(context).lastSyncAt
            cachedLastSyncPath = absPath
            cachedLastSyncMtime = if (file.exists()) file.lastModified() else 0L
            cachedLastSyncLength = if (file.exists()) file.length() else 0L
            cachedLastSyncValue = ts
            return ts
        }
    }

    fun isDue(context: Context, intervalHours: Int): Boolean {
        return remainingDelayMs(lastSyncAt(context), intervalHours, System.currentTimeMillis()) == 0L
    }

    internal fun remainingDelayMs(lastSync: Long, intervalHours: Int, now: Long): Long {
        val intervalMillis = intervalHours.coerceAtLeast(1) * 60L * 60L * 1000L
        if (lastSync <= 0L || lastSync > now + 5 * 60_000L) return 0L
        val elapsed = now - lastSync
        // lastSyncAt is persisted on disk so stopping the VPN does not reset the clock.
        if (elapsed >= intervalMillis) return 0L
        return (intervalMillis - elapsed).coerceIn(1_000L, intervalMillis)
    }

    internal suspend fun merge(
        context: Context,
        settings: ConnectivitySyncSettings,
    ): ConnectivitySyncResult = mutex.withLock {
        ConnectivitySyncStatus.begin(context)
        try {
            mergeLocked(context, settings).also {
                ConnectivitySyncStatus.succeed(context, it.pulled, it.uploaded, it.skipped)
            }
        } catch (error: Throwable) {
            val message = if (error is CancellationException) {
                "Cancelled"
            } else {
                error.message ?: error.javaClass.simpleName
            }
            ConnectivitySyncStatus.fail(context, message)
            throw error
        }
    }

    private suspend fun mergeLocked(
        context: Context,
        settings: ConnectivitySyncSettings,
    ): ConnectivitySyncResult = withContext(Dispatchers.IO) {
        val webDav = ConnectivityStatsWebDav(settings)
        check(webDav.isConfigured()) { "Configure WebDAV before syncing connectivity statistics" }
        webDav.prepareCollections()
        ConnectivitySyncStatus.progress(context, 10)

        val state = loadState(context)
        val listedSnapshots = webDav.listSnapshots()
        val listed = listedSnapshots.map { it.ref }
        check(!ConnectivityStatsWebDav.tooManyDevices(listed, state.deviceId)) {
            "Too many connectivity sync devices"
        }
        ConnectivitySyncStatus.progress(context, 20)

        val snapshots = linkedMapOf<String, DeviceSnapshot>()
        val skipped = mutableListOf<String>()
        val devices = listedSnapshots.groupBy { it.ref.deviceId }.entries.toList()
        if (devices.isNotEmpty()) {
            val completed = AtomicInteger(0)
            val semaphore = Semaphore(4)
            val outcomes = coroutineScope {
                devices.map { (deviceId, entries) ->
                    async {
                        semaphore.withPermit {
                            var skipReason: String? = null
                            val candidates = entries.map { item ->
                                val ref = item.ref
                                val etag = item.etag
                                val cached = if (etag.isNotBlank()) {
                                    synchronized(etagCacheLock) {
                                        etagSnapshotCache[ref]
                                            ?.takeIf { (savedEtag, snap) ->
                                                savedEtag == etag && ConnectivityStatsProtocol.snapshotMatches(snap, ref)
                                            }
                                            ?.second
                                    }
                                } else {
                                    null
                                }
                                if (cached != null) {
                                    cached
                                } else {
                                    val decoded = runCatching {
                                        json.decodeFromString(
                                            DeviceSnapshot.serializer(),
                                            webDav.download(ref).decodeToString(),
                                        )
                                    }.onFailure {
                                        synchronized(etagCacheLock) { etagSnapshotCache.remove(ref) }
                                        skipReason = "unreadable snapshot: ${it.message ?: it.javaClass.simpleName}"
                                    }.getOrNull()
                                    decoded?.takeIf { ConnectivityStatsProtocol.snapshotMatches(it, ref) }.also { valid ->
                                        if (valid != null && etag.isNotBlank()) {
                                            synchronized(etagCacheLock) { etagSnapshotCache[ref] = etag to valid }
                                        } else {
                                            synchronized(etagCacheLock) { etagSnapshotCache.remove(ref) }
                                            if (decoded != null && valid == null) skipReason = "invalid snapshot"
                                        }
                                    }
                                }
                            }
                            val done = completed.incrementAndGet()
                            ConnectivitySyncStatus.progress(context, 20 + 50 * done / devices.size)
                            // Slot filenames do not expose their revision. If any listed slot cannot be
                            // validated, accepting the other one could resurrect a pre-reset snapshot.
                            val newest = candidates.takeIf { all -> all.none { it == null } }
                                ?.filterNotNull()
                                ?.maxByOrNull { it.revision }
                            if (newest == null) {
                                val label = if (deviceId == state.deviceId) {
                                    "This device"
                                } else {
                                    deviceLabel("", deviceId)
                                }
                                val reason = skipReason ?: "no complete snapshot"
                                Log.w("Connectivity merge skipped $label: $reason")
                                deviceId to Result.failure<DeviceSnapshot>(IllegalStateException("$label: $reason"))
                            } else {
                                deviceId to Result.success(
                                    newest.copy(
                                        data = ConnectivityStatsMerge.prune(newest.data),
                                        resets = ConnectivityStatsProtocol.sanitizeResets(newest.resets),
                                    ),
                                )
                            }
                        }
                    }
                }.awaitAll()
            }
            outcomes.forEach { (deviceId, result) ->
                result.onSuccess { snapshots[deviceId] = it }
                    .onFailure { skipped += it.message.orEmpty() }
            }
            skipped.sort()
        }
        val activeResets = ConnectivityStatsProtocol.mergeResets(
            listOf(state.resets) + snapshots.values.map { it.resets },
        )
        val activeClearAll = ConnectivityStatsProtocol.mergeClearAll(
            listOf(state.clearAll) + snapshots.values.map { it.clearAll },
        )
        val filteredOthers = snapshots.filterKeys { it != state.deviceId }.mapValues { (_, snapshot) ->
            snapshot to ConnectivityStatsProtocol.filterSnapshotData(
                snapshot,
                activeResets,
                activeClearAll,
            )
        }
        val remoteOthers = ConnectivityStatsMerge.sum(
            filteredOthers.values.map { (_, filtered) -> filtered },
        )
        val pulled = filteredOthers.entries
            .map { (deviceId, pair) ->
                val (snapshot, filtered) = pair
                ConnectivityPulledDevice(
                    device = deviceLabel(snapshot.deviceName, deviceId),
                    updatedAt = snapshot.updatedAt,
                    proxyCount = filtered.size,
                )
            }
            .sortedWith(compareByDescending<ConnectivityPulledDevice> { it.updatedAt }.thenBy { it.device })
        val previousOthersPayload = json.encodeToString(
            StatsFile.serializer(),
            StatsFile(v = STORE_VERSION, data = state.lastOthers),
        )
        val remoteOthersPayload = json.encodeToString(
            StatsFile.serializer(),
            StatsFile(v = STORE_VERSION, data = remoteOthers),
        )
        val resetWatermarksPayload = json.encodeToString(
            ResetWatermarksPayload.serializer(),
            ResetWatermarksPayload(resets = activeResets, clearAll = activeClearAll),
        )
        runCatching {
            val validators = ProxyPricingStorage.readValidators(context, settings.url)
            val pricing = webDav.downloadPricing(validators.etag, validators.lastModified)
            ProxyPricingStorage.applyFetchResult(context, pricing, settings.url)
        }
        val localResult = json.decodeFromString(
            CoreConnectivityMergeResult.serializer(),
            Clash.mergeProxyConnectivityStats(
                previousOthersPayload,
                remoteOthersPayload,
                resetWatermarksPayload,
            ),
        )
        check(localResult.ok) {
            localResult.error ?: "Core rejected merged connectivity statistics"
        }
        val now = System.currentTimeMillis()
        ConnectivitySyncStatus.progress(context, 80)
        val mergedResets = ConnectivityStatsProtocol.mergeResets(
            listOf(activeResets, localResult.resets),
        )
        val mergedClearAll = ConnectivityStatsProtocol.mergeClearAll(
            listOf(activeClearAll, localResult.clearAll),
        )
        // Preserve adopted reset knowledge even when the following upload fails. This does
        // not advance revision, baseline, or lastSyncAt, so the merge is still not successful.
        saveState(
            context,
            state.copy(v = PROTOCOL_VERSION, resets = mergedResets, clearAll = mergedClearAll),
        )
        val remoteOwnRevision = snapshots[state.deviceId]?.revision ?: 0
        val currentRevision = maxOf(state.revision, remoteOwnRevision)
        check(currentRevision < ConnectivityStatsProtocol.MAX_SAFE_COUNTER) {
            "Connectivity snapshot revision exhausted"
        }
        val nextRevision = currentRevision + 1
        val slot = (nextRevision % ConnectivityStatsProtocol.SLOT_COUNT).toInt()
        val deviceName = "Android ${Build.MODEL}"
        val ownSnapshot = DeviceSnapshot(
            deviceId = state.deviceId,
            revision = nextRevision,
            slot = slot,
            updatedAt = now,
            resets = mergedResets,
            generations = ConnectivityStatsProtocol.generationsFor(localResult.own, mergedResets),
            data = localResult.own,
            clearAll = mergedClearAll,
            deviceName = deviceName,
        )
        webDav.upload(
            RemoteSnapshotRef(state.deviceId, slot),
            json.encodeToString(DeviceSnapshot.serializer(), ownSnapshot).encodeToByteArray(),
        )
        saveState(
            context,
            SyncState(
                deviceId = state.deviceId,
                revision = nextRevision,
                lastOthers = remoteOthers,
                resets = mergedResets,
                clearAll = mergedClearAll,
                lastSyncAt = now,
            ),
        )
        ConnectivitySyncBackoff.clear()
        ConnectivitySyncResult(
            deviceCount = (snapshots.keys + state.deviceId).size,
            proxyCount = localResult.merged.size,
            lastSyncAt = now,
            uploaded = ConnectivityPulledDevice(
                device = deviceLabel(deviceName, state.deviceId),
                updatedAt = now,
                proxyCount = localResult.own.size,
            ),
            pulled = pulled,
            skipped = skipped,
        )
    }

    private fun deviceLabel(name: String, deviceId: String): String =
        name.trim().ifEmpty { "Device ${deviceId.take(6)}" }

    suspend fun reset(
        context: Context,
        proxyNames: Collection<String>,
        includeKnownResets: Boolean = false,
    ) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val state = loadState(context)
            val requestedNames = proxyNames.asSequence().filter { it.isNotEmpty() }
            val names = if (includeKnownResets) {
                (requestedNames + state.resets.keys.asSequence()).distinct().toList()
            } else {
                requestedNames.distinct().toList()
            }
            if (names.isEmpty()) return@withContext
            val resets = ConnectivityStatsProtocol.advanceResets(
                state.resets,
                names,
                state.deviceId,
            )
            val resetPayload = json.encodeToString(
                ResetWatermarksPayload.serializer(),
                ResetWatermarksPayload(
                    resets = resets.filterKeys { it in names },
                    clearAll = state.clearAll,
                ),
            )
            names.forEach { name ->
                check(Clash.clearProxyConnectivityStatsFor(name, resetPayload)) {
                    "Core failed to persist connectivity reset"
                }
            }
            saveState(
                context,
                state.copy(
                    v = PROTOCOL_VERSION,
                    lastOthers = state.lastOthers - names.toSet(),
                    resets = resets,
                ),
            )
        }
    }

    suspend fun clearAll(context: Context) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val state = loadState(context)
            val clearAll = ConnectivityStatsProtocol.advanceClearAll(state.clearAll, state.deviceId)
            val resetPayload = json.encodeToString(
                ResetWatermarksPayload.serializer(),
                ResetWatermarksPayload(resets = state.resets, clearAll = clearAll),
            )
            check(Clash.clearProxyConnectivityStats(resetPayload)) {
                "Core failed to persist connectivity reset"
            }
            saveState(
                context,
                state.copy(
                    v = PROTOCOL_VERSION,
                    lastOthers = emptyMap(),
                    clearAll = clearAll,
                ),
            )
        }
    }

    private fun loadState(context: Context): SyncState {
        val file = context.filesDir.resolve(STATE_FILE)
        val loaded = runCatching {
            json.decodeFromString(SyncState.serializer(), file.readText())
        }.getOrNull()
        if (loaded != null && loaded.v in 1..PROTOCOL_VERSION &&
            ConnectivityStatsWebDav.isValidDeviceId(loaded.deviceId)
        ) {
            val safeResets = runCatching {
                ConnectivityStatsProtocol.sanitizeResets(loaded.resets)
            }.getOrElse { emptyMap() }
            val safeClearAll = runCatching {
                ConnectivityStatsProtocol.sanitizeClearAll(loaded.clearAll)
            }.getOrElse { ResetGeneration() }
            return loaded.copy(
                v = PROTOCOL_VERSION,
                lastOthers = ConnectivityStatsMerge.prune(loaded.lastOthers),
                resets = safeResets,
                clearAll = safeClearAll,
            )
        }
        return SyncState(deviceId = UUID.randomUUID().toString())
    }

    private fun saveState(context: Context, state: SyncState) {
        val file = context.filesDir.resolve(STATE_FILE)
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(json.encodeToString(SyncState.serializer(), state).encodeToByteArray())
            atomic.finishWrite(output)
            synchronized(lastSyncCacheLock) {
                cachedLastSyncPath = file.absolutePath
                cachedLastSyncMtime = file.lastModified()
                cachedLastSyncLength = file.length()
                cachedLastSyncValue = state.lastSyncAt
            }
        } catch (error: Throwable) {
            atomic.failWrite(output)
            throw error
        }
    }
}
