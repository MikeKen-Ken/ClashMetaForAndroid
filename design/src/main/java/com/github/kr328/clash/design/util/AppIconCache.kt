package com.github.kr328.clash.design.util

import android.content.Context
import android.graphics.drawable.Drawable
import android.util.LruCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * 共享应用图标缓存（供连接页与日志页共用）：
 * - 有界 LruCache(256)，含负缓存（CachedIcon(null)）；
 * - 命中时主线程同步返回，未命中时在模块级 ioScope 异步加载并对同包名在途请求去重；
 * - 仅捕获 applicationContext，取消单个 Activity scope 不会卡死 inFlight 或影响其他页面。
 */
object AppIconCache {
    data class CachedIcon(val drawable: Drawable?)

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cache = LruCache<String, CachedIcon>(256)
    private val inFlight =
        ConcurrentHashMap<String, MutableList<Pair<CoroutineScope, (Drawable?) -> Unit>>>()

    fun getCached(packageName: String): CachedIcon? = cache.get(packageName)

    fun loadAsync(
        context: Context,
        packageName: String,
        scope: CoroutineScope,
        onResult: (Drawable?) -> Unit,
    ) {
        getCached(packageName)?.let {
            onResult(it.drawable)
            return
        }
        val appContext = context.applicationContext
        var shouldStart = false
        synchronized(inFlight) {
            val listeners = inFlight[packageName]
            if (listeners != null) {
                listeners.add(scope to onResult)
            } else {
                inFlight[packageName] = mutableListOf(scope to onResult)
                shouldStart = true
            }
        }
        if (!shouldStart) return

        ioScope.launch {
            var loaded: Drawable? = null
            val callbacks = try {
                loaded = try {
                    appContext.packageManager.getApplicationIcon(packageName)
                } catch (_: Exception) {
                    null
                }
                cache.put(packageName, CachedIcon(loaded))
                synchronized(inFlight) {
                    inFlight.remove(packageName).orEmpty().toList()
                }
            } finally {
                synchronized(inFlight) {
                    inFlight.remove(packageName)
                }
            }
            callbacks.forEach { (callerScope, cb) ->
                callerScope.launch(Dispatchers.Main) {
                    cb(loaded)
                }
            }
        }
    }
}
