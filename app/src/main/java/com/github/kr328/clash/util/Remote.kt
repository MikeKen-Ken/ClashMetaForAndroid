package com.github.kr328.clash.util

import android.os.DeadObjectException
import android.os.RemoteException
import com.github.kr328.clash.common.Global
import com.github.kr328.clash.common.log.DebugLog
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.remote.Remote
import com.github.kr328.clash.remote.Resource
import com.github.kr328.clash.service.remote.IClashManager
import com.github.kr328.clash.service.remote.IProfileManager
import com.github.kr328.clash.service.remote.IRemoteService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext

private val clashPatchMutex = Mutex()
private val subProxyCacheLock = Any()
private var cachedRemoteForSubProxies: IRemoteService? = null
private var cachedClashManager: IClashManager? = null
private var cachedProfileManager: IProfileManager? = null
private val UNBOUND_SENTINEL = Any()

private const val DBG_TAG_UI_OVERRIDE = "覆写UI"
private const val REMOTE_BIND_TIMEOUT_MS = 15_000L
private const val REMOTE_RETRY_LIMIT = 5

private fun resolveCachedClash(remote: IRemoteService): IClashManager {
    synchronized(subProxyCacheLock) {
        if (cachedRemoteForSubProxies === remote) {
            cachedClashManager?.let { return it }
        }
    }
    val fresh = remote.clash()
    synchronized(subProxyCacheLock) {
        if (cachedRemoteForSubProxies !== remote) {
            cachedRemoteForSubProxies = remote
            cachedProfileManager = null
        }
        cachedClashManager = fresh
    }
    return fresh
}

private fun resolveCachedProfile(remote: IRemoteService): IProfileManager {
    synchronized(subProxyCacheLock) {
        if (cachedRemoteForSubProxies === remote) {
            cachedProfileManager?.let { return it }
        }
    }
    val fresh = remote.profile()
    synchronized(subProxyCacheLock) {
        if (cachedRemoteForSubProxies !== remote) {
            cachedRemoteForSubProxies = remote
            cachedClashManager = null
        }
        cachedProfileManager = fresh
    }
    return fresh
}

private fun invalidateSubProxyCache(remote: IRemoteService) {
    synchronized(subProxyCacheLock) {
        if (cachedRemoteForSubProxies === remote) {
            cachedRemoteForSubProxies = null
            cachedClashManager = null
            cachedProfileManager = null
        }
    }
}

suspend fun <T> withClash(
    context: CoroutineContext = Dispatchers.IO,
    block: suspend IClashManager.() -> T
): T {
    return withRemoteRetry { remote ->
        withContext(context) { resolveCachedClash(remote).block() }
    }
}

/**
 * 在应用级 [Global] 作用域执行关键挂起逻辑，避免 Activity [kotlinx.coroutines.MainScope]
 * 因 recreate/onDestroy 取消后，日志级别、覆写 patch 等写入未完成。
 */
fun scheduleCriticalWork(logTag: String, block: suspend () -> Unit) {
    Global.launch {
        withContext(NonCancellable) {
            try {
                block()
            } catch (e: Exception) {
                Log.e("$logTag: ${e.message}", e)
                DebugLog.e(DBG_TAG_UI_OVERRIDE, "$logTag failed: ${e.message}")
            }
        }
    }
}

/** 在 [scheduleCriticalWork] 中调用 [withClash] 完成远程覆写或同类变更。 */
fun scheduleClashMutation(logTag: String, block: suspend IClashManager.() -> Unit) {
    scheduleCriticalWork(logTag) {
        DebugLog.i(DBG_TAG_UI_OVERRIDE, "Starting $logTag")
        clashPatchMutex.withLock {
            Remote.service.withTemporaryBind {
                withClash(block = block)
            }
        }
        DebugLog.i(DBG_TAG_UI_OVERRIDE, "Completed $logTag")
    }
}

suspend fun <T> withProfile(
    context: CoroutineContext = Dispatchers.IO,
    block: suspend IProfileManager.() -> T
): T {
    return withRemoteRetry { remote ->
        withContext(context) { resolveCachedProfile(remote).block() }
    }
}

internal suspend fun <T> awaitBoundResource(
    resource: Resource<T>,
    bound: StateFlow<Boolean>,
    timeoutMs: Long,
    onTimeout: (TimeoutCancellationException) -> Throwable = { e ->
        Log.e("Clash service bind timeout after ${timeoutMs}ms while bound=${bound.value}", e)
        RemoteException("Clash service bind timeout after ${timeoutMs}ms").apply { initCause(e) }
    },
): T {
    while (true) {
        resource.current()?.let { return it }

        if (!bound.value) {
            bound.first { it }
            resource.current()?.let { return it }
        }

        val result: Any? = try {
            withTimeout(timeoutMs) {
                coroutineScope {
                    val valueDeferred = async { resource.get() }
                    val unbindDeferred = async { bound.first { !it } }
                    try {
                        select<Any?> {
                            valueDeferred.onAwait { it }
                            unbindDeferred.onAwait { UNBOUND_SENTINEL }
                        }
                    } finally {
                        valueDeferred.cancel()
                        unbindDeferred.cancel()
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            if (!bound.value) {
                continue
            }
            throw onTimeout(e)
        }

        if (result !== UNBOUND_SENTINEL) {
            @Suppress("UNCHECKED_CAST")
            return result as T
        }
    }
}

private suspend fun <T> withRemoteRetry(block: suspend (IRemoteService) -> T): T {
    var attempt = 0
    while (true) {
        attempt++
        val remote = awaitBoundResource(
            Remote.service.remote,
            Remote.service.bound,
            REMOTE_BIND_TIMEOUT_MS,
        )

        try {
            return block(remote)
        } catch (e: DeadObjectException) {
            Log.w("Remote services panic (attempt $attempt/$REMOTE_RETRY_LIMIT)")
            invalidateSubProxyCache(remote)
            Remote.service.remote.reset(remote)
            if (attempt >= REMOTE_RETRY_LIMIT) {
                throw RemoteException("Clash service unavailable after $REMOTE_RETRY_LIMIT retries").apply { initCause(e) }
            }
            delay(200L * attempt)
        }
    }
}
