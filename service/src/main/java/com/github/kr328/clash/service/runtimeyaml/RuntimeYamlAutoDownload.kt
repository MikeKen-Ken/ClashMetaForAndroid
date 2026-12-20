package com.github.kr328.clash.service.runtimeyaml

import android.content.Context
import android.util.AtomicFile
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.common.secret.SecretString
import com.github.kr328.clash.service.ProfileManager
import com.github.kr328.clash.service.connectivitysync.ConnectivitySyncSettings
import com.github.kr328.clash.service.connectivitysync.ProxyPricingStorage
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.importedDir
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private const val STATE_FILE = "runtime-yaml-auto-download.json"
private const val SLOT_NAME = "Imported runtime YAML"
private const val SLOT_ALL_NAME = "Imported runtime YAML (All)"

private val stateJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

@Serializable
internal data class RuntimeYamlAutoDownloadState(
    val lastCheckedAt: Long = 0,
    val etag: String = "",
    val lastModified: String = "",
    val path: String = "",
    val etagAll: String = "",
    val lastModifiedAll: String = "",
    val pathAll: String = "",
)

internal object RuntimeYamlAutoDownload {
    /**
     * Runs one download cycle if enabled and due.
     * Returns milliseconds until the next check, or `null` when disabled or unconfigured.
     */
    suspend fun runOnce(
        context: Context,
        profiles: ProfileManager,
        now: Long = System.currentTimeMillis(),
    ): Long? {
        val store = ServiceStore(context)
        val intervalHours = RuntimeYamlAutoDownloadPolicy.acceptedInterval(
            store.runtimeYamlAutoDownloadIntervalHours,
        )
        if (intervalHours == 0) return null
        ConnectivitySyncSettings.ensureMigrated(context, store)
        val url = store.connectivityWebdavUrl
        val username = store.connectivityWebdavUsername
        val passwordStored = store.connectivityWebdavPasswordStored
        RuntimeYamlAutoDownloadBackoff.rememberRaw(url, username, passwordStored, intervalHours)
        if (url.isBlank() ||
            username.isBlank() ||
            !SecretString.hasContent(passwordStored) ||
            !url.trim().startsWith("https://", ignoreCase = true)
        ) {
            return null
        }

        val state = loadState(context)
        val dueDelayMs = RuntimeYamlAutoDownloadPolicy.remainingDelayMs(intervalHours, state.lastCheckedAt, now)
            ?: return null
        if (dueDelayMs > 0L) return dueDelayMs
        val backoffDelayMs = RuntimeYamlAutoDownloadBackoff.remainingDelayMs(now)
        if (backoffDelayMs > 0L) return backoffDelayMs

        val settings = RuntimeYamlAutoDownloadSettings.load(context)
        if (!settings.isEnabled()) return null

        val intervalMs = intervalHours.toLong() * 60L * 60L * 1000L
        try {
            runCatching {
                val pricingOutcome = withContext(Dispatchers.IO) {
                    val validators = ProxyPricingStorage.readValidators(context, settings.url)
                    RuntimeYamlRemote.fetchPricing(settings, validators.etag, validators.lastModified)
                }
                withContext(Dispatchers.IO) {
                    ProxyPricingStorage.applyFetchResult(context, pricingOutcome, settings.url)
                }
            }
            var nextState = state.copy(lastCheckedAt = now)
            when (val fetched = withContext(Dispatchers.IO) { RuntimeYamlRemote.fetch(settings, state) }) {
                FetchResult.NotFound -> {
                    Log.i("Runtime YAML auto download: no file on WebDAV")
                }
                is FetchResult.NotModified -> {
                    nextState = nextState.copy(
                        path = fetched.path,
                        etag = fetched.etag,
                        lastModified = fetched.lastModified,
                    )
                    Log.i("Runtime YAML auto download: unchanged")
                }
                is FetchResult.Changed -> {
                    applyChanged(context, profiles, fetched, isAll = false)
                    nextState = nextState.copy(
                        path = fetched.path,
                        etag = fetched.etag,
                        lastModified = fetched.lastModified,
                    )
                }
            }

            when (val fetchedAll = withContext(Dispatchers.IO) { RuntimeYamlRemote.fetchAll(settings, state) }) {
                FetchResult.NotFound -> Unit
                is FetchResult.NotModified -> {
                    nextState = nextState.copy(
                        pathAll = fetchedAll.path,
                        etagAll = fetchedAll.etag,
                        lastModifiedAll = fetchedAll.lastModified,
                    )
                }
                is FetchResult.Changed -> {
                    applyChanged(context, profiles, fetchedAll, isAll = true)
                    nextState = nextState.copy(
                        pathAll = fetchedAll.path,
                        etagAll = fetchedAll.etag,
                        lastModifiedAll = fetchedAll.lastModified,
                    )
                }
            }

            saveState(context, nextState)
            RuntimeYamlAutoDownloadBackoff.clear()
            return intervalMs
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Log.w("Runtime YAML auto download failed: ${error.message}", error)
            RuntimeYamlAutoDownloadBackoff.noteFailure(now)
            return RuntimeYamlAutoDownloadBackoff.remainingDelayMs(now).coerceAtLeast(1_000L)
        }
    }

    private suspend fun applyChanged(
        context: Context,
        profiles: ProfileManager,
        fetched: FetchResult.Changed,
        isAll: Boolean,
    ) {
        val text = RuntimeYamlAutoDownloadPolicy.decodeUtf8(fetched.bytes)
        RuntimeYamlValidator.validate(text, byteLength = fetched.bytes.size)
        val localText = if (isAll) readLocalAll(context, profiles) else readLocal(context, profiles)
        if (RuntimeYamlAutoDownloadPolicy.sameContent(localText, text)) {
            Log.i("Runtime YAML auto download (${if (isAll) "all" else "primary"}): unchanged")
            return
        }
        val cacheName = if (isAll) "runtime-yaml-auto-download-all.yaml" else "runtime-yaml-auto-download.yaml"
        val cache = File(context.cacheDir, cacheName)
        try {
            withContext(Dispatchers.IO) {
                cache.writeText(text, Charsets.UTF_8)
            }
            if (isAll) {
                profiles.importRuntimeYamlAll(SLOT_ALL_NAME, cache.absolutePath, alreadyValidated = true)
                if (!ServiceStore(context).runtimeYamlFilterUdp) {
                    val all = profiles.queryAll()
                    val primary = all.firstOrNull { RuntimeYamlProfileSlot.isManagedPrimary(it.source) }
                    val companion = all.firstOrNull { RuntimeYamlProfileSlot.isHiddenCompanion(it.source) && it.imported }
                    if (primary?.active == true && companion != null && !companion.active) {
                        profiles.setActive(companion)
                    }
                }
            } else {
                profiles.importRuntimeYaml(SLOT_NAME, cache.absolutePath, alreadyValidated = true)
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                cache.delete()
            }
        }
        Log.i("Runtime YAML auto download (${if (isAll) "all" else "primary"}): imported")
    }

    private suspend fun readLocal(context: Context, profiles: ProfileManager): String? {
        val uuid = RuntimeYamlProfileSlot.resolve(
            profiles.queryAll().map {
                RuntimeYamlProfileSlot.Candidate(it.uuid, it.type, it.source, it.active)
            },
        ) ?: return null
        val file = context.importedDir.resolve(uuid.toString()).resolve("config.yaml")
        return withContext(Dispatchers.IO) {
            if (!file.isFile) null else file.readText(Charsets.UTF_8)
        }
    }

    private suspend fun readLocalAll(context: Context, profiles: ProfileManager): String? {
        val uuid = RuntimeYamlProfileSlot.resolveAll(
            profiles.queryAll().map {
                RuntimeYamlProfileSlot.Candidate(it.uuid, it.type, it.source, it.active)
            },
        ) ?: return null
        val file = context.importedDir.resolve(uuid.toString()).resolve("config.yaml")
        return withContext(Dispatchers.IO) {
            if (!file.isFile) null else file.readText(Charsets.UTF_8)
        }
    }
}

internal object RuntimeYamlAutoDownloadBackoff {
    private val delayMs = longArrayOf(
        1L * 60L * 1000L,
        2L * 60L * 1000L,
        5L * 60L * 1000L,
        10L * 60L * 1000L,
    )
    private val failureCount = AtomicInteger(0)
    private val retryNotBeforeMs = AtomicLong(0)
    private val settingsKey = AtomicReference("")

    fun remember(settings: RuntimeYamlAutoDownloadSettings) {
        rememberRaw(settings.url, settings.username, settings.password, settings.intervalHours)
    }

    fun rememberRaw(url: String, username: String, passwordStored: String, intervalHours: Int) {
        val key = listOf(
            url,
            username,
            passwordStored,
            intervalHours.toString(),
        ).joinToString("\n")
        if (settingsKey.getAndSet(key) != key) clear()
    }

    fun clear() {
        failureCount.set(0)
        retryNotBeforeMs.set(0)
    }

    fun isOpen(nowMs: Long): Boolean {
        val target = retryNotBeforeMs.get()
        return nowMs >= target || target - nowMs > 10L * 60L * 1000L
    }

    fun remainingDelayMs(nowMs: Long): Long {
        val target = retryNotBeforeMs.get()
        val delta = target - nowMs
        if (delta <= 0L || delta > 10L * 60L * 1000L) return 0L
        return delta
    }

    fun noteFailure(nowMs: Long) {
        val index = (failureCount.incrementAndGet() - 1).coerceAtMost(delayMs.lastIndex)
        retryNotBeforeMs.set(nowMs + delayMs[index])
    }
}

private val stateCacheLock = Any()
private var cachedStatePath: String? = null
private var cachedStateMtime: Long = -1L
private var cachedStateLength: Long = -1L
private var cachedStateValue: RuntimeYamlAutoDownloadState = RuntimeYamlAutoDownloadState()

private fun loadState(context: Context): RuntimeYamlAutoDownloadState {
    val file = context.filesDir.resolve(STATE_FILE)
    val absPath = file.absolutePath
    synchronized(stateCacheLock) {
        val exists = file.isFile
        val mtime = if (exists) file.lastModified() else 0L
        val length = if (exists) file.length() else 0L
        if (cachedStatePath == absPath && cachedStateMtime == mtime && cachedStateLength == length) {
            return cachedStateValue
        }
        val state = if (!exists) {
            RuntimeYamlAutoDownloadState()
        } else {
            runCatching {
                stateJson.decodeFromString(RuntimeYamlAutoDownloadState.serializer(), file.readText())
            }.getOrElse {
                Log.w("Runtime YAML auto download state reset: ${it.message}")
                RuntimeYamlAutoDownloadState()
            }
        }
        cachedStatePath = absPath
        cachedStateMtime = mtime
        cachedStateLength = length
        cachedStateValue = state
        return state
    }
}

private fun saveState(context: Context, state: RuntimeYamlAutoDownloadState) {
    val file = context.filesDir.resolve(STATE_FILE)
    val atomic = AtomicFile(file)
    val output = atomic.startWrite()
    try {
        output.write(
            stateJson.encodeToString(RuntimeYamlAutoDownloadState.serializer(), state)
                .encodeToByteArray(),
        )
        atomic.finishWrite(output)
        synchronized(stateCacheLock) {
            cachedStatePath = file.absolutePath
            cachedStateMtime = if (file.isFile) file.lastModified() else 0L
            cachedStateLength = if (file.isFile) file.length() else 0L
            cachedStateValue = state
        }
    } catch (error: Throwable) {
        atomic.failWrite(output)
        throw error
    }
}
