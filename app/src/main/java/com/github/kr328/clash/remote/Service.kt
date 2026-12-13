package com.github.kr328.clash.remote

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.service.RemoteService
import com.github.kr328.clash.service.remote.IRemoteService
import com.github.kr328.clash.service.remote.unwrap
import com.github.kr328.clash.util.unbindServiceSilent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.TimeUnit

class Service(private val context: Application, val crashed: () -> Unit) {
    val remote = Resource<IRemoteService>()

    private val _bound = MutableStateFlow(false)
    val bound: StateFlow<Boolean> = _bound
    private var appVisible: Boolean = false
    private var tempBindCount: Int = 0

    private val connection = object : ServiceConnection {
        private var lastCrashed: Long = -1

        override fun onServiceConnected(name: ComponentName?, service: IBinder) {
            synchronized(this@Service) {
                if (!_bound.value) {
                    Log.diag("Service", "RemoteService connected after unbind; ignored")
                    return
                }
                Log.diag("Service", "RemoteService connected")
                remote.set(service.unwrap(IRemoteService::class))
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            val triggerCrashed: Boolean
            synchronized(this@Service) {
                remote.set(null)
                val now = System.currentTimeMillis()
                triggerCrashed = lastCrashed >= 0 && now - lastCrashed < TOGGLE_CRASHED_INTERVAL
                lastCrashed = now
                if (triggerCrashed) {
                    unbind()
                }
            }
            Log.w("RemoteService killed or crashed")
            if (triggerCrashed) {
                crashed()
            }
        }
    }

    fun setAppVisible(visible: Boolean) {
        val failed = synchronized(this) {
            appVisible = visible
            reconcileBindingLocked()
        }
        if (failed) {
            crashed()
        }
    }

    fun acquireTemporaryBind() {
        val failed = synchronized(this) {
            tempBindCount++
            reconcileBindingLocked()
        }
        if (failed) {
            crashed()
        }
    }

    @Synchronized
    fun releaseTemporaryBind() {
        if (tempBindCount > 0) {
            tempBindCount--
        }
        reconcileBindingLocked()
    }

    suspend fun <T> withTemporaryBind(block: suspend () -> T): T {
        acquireTemporaryBind()
        return try {
            block()
        } finally {
            releaseTemporaryBind()
        }
    }

    private fun reconcileBindingLocked(): Boolean {
        return if (appVisible || tempBindCount > 0) {
            bindLocked()
        } else {
            unbind()
            false
        }
    }

    fun bind() {
        val failed = synchronized(this) {
            bindLocked()
        }
        if (failed) {
            crashed()
        }
    }

    private fun bindLocked(): Boolean {
        if (_bound.value) {
            return false
        }
        return try {
            val ok = context.bindService(RemoteService::class.intent, connection, Context.BIND_AUTO_CREATE)
            if (ok) {
                _bound.value = true
                Log.diag("Service", "bindService ok (appVisible=$appVisible, tempBind=$tempBindCount)")
                false
            } else {
                Log.w("bindService(RemoteService) returned false")
                unbind()
                true
            }
        } catch (e: Exception) {
            Log.w("bindService(RemoteService) failed: ${e.message}", e)
            unbind()
            true
        }
    }

    @Synchronized
    fun unbind() {
        val wasBound = _bound.value
        _bound.value = false
        context.unbindServiceSilent(connection)

        remote.set(null)
        if (wasBound) {
            Log.diag("Service", "unbindService (appVisible=$appVisible, tempBind=$tempBindCount)")
        }
    }

    companion object {
        private val TOGGLE_CRASHED_INTERVAL = TimeUnit.SECONDS.toMillis(10)
    }
}