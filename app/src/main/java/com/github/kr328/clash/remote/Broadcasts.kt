package com.github.kr328.clash.remote

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.github.kr328.clash.common.Global
import com.github.kr328.clash.common.compat.registerReceiverCompat
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.constants.Permissions
import com.github.kr328.clash.common.log.DebugLog
import com.github.kr328.clash.common.log.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.*

class Broadcasts(private val context: Application) {
    interface Observer {
        fun onServiceRecreated()
        fun onStarted()
        fun onStopped(cause: String?)
        fun onProfileChanged()
        fun onProfileUpdateCompleted(uuid: UUID?)
        fun onProfileUpdateFailed(uuid: UUID?, reason: String?)
        fun onProfileLoaded()
        fun onRuntimeConfigUpdated()
    }

    var clashRunning: Boolean = false

    private var registered = false
    private var statusQueryJob: Job? = null
    private var registrationGen: Int = 0
    private val receivers = mutableListOf<Observer>()
    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.`package` != context?.packageName)
                return

            when (intent?.action) {
                Intents.ACTION_SERVICE_RECREATED -> {
                    statusQueryJob?.cancel()
                    statusQueryJob = null
                    clashRunning = false

                    receivers.toList().forEach {
                        it.onServiceRecreated()
                    }
                }
                Intents.ACTION_CLASH_STARTED -> {
                    statusQueryJob?.cancel()
                    statusQueryJob = null
                    clashRunning = true

                    receivers.toList().forEach {
                        it.onStarted()
                    }
                }
                Intents.ACTION_CLASH_STOPPED -> {
                    statusQueryJob?.cancel()
                    statusQueryJob = null
                    clashRunning = false

                    receivers.toList().forEach {
                        it.onStopped(intent.getStringExtra(Intents.EXTRA_STOP_REASON))
                    }
                }
                Intents.ACTION_PROFILE_CHANGED ->
                    receivers.toList().forEach {
                        it.onProfileChanged()
                    }
                Intents.ACTION_PROFILE_UPDATE_COMPLETED ->
                    receivers.toList().forEach {
                        it.onProfileUpdateCompleted(
                            intent.getStringExtra(Intents.EXTRA_UUID)?.let { raw ->
                                runCatching { UUID.fromString(raw) }.getOrNull()
                            }
                        )
                    }
                Intents.ACTION_PROFILE_UPDATE_FAILED ->
                    receivers.toList().forEach {
                        it.onProfileUpdateFailed(
                            intent.getStringExtra(Intents.EXTRA_UUID)?.let { raw ->
                                runCatching { UUID.fromString(raw) }.getOrNull()
                            },
                            intent.getStringExtra(Intents.EXTRA_FAIL_REASON))
                    }
                Intents.ACTION_PROFILE_LOADED -> {
                    receivers.toList().forEach {
                        it.onProfileLoaded()
                    }
                }
                Intents.ACTION_RUNTIME_CONFIG_UPDATED -> {
                    receivers.toList().forEach {
                        it.onRuntimeConfigUpdated()
                    }
                }
                Intents.ACTION_DEBUG_UI_LOG -> {
                    val tag = intent.getStringExtra(Intents.EXTRA_DEBUG_LOG_TAG) ?: "DebugUi"
                    val msg = intent.getStringExtra(Intents.EXTRA_DEBUG_LOG_MESSAGE).orEmpty()
                    if (msg.isNotEmpty()) {
                        DebugLog.i(tag, msg)
                    }
                }
            }
        }
    }

    fun addObserver(observer: Observer) {
        receivers.add(observer)
    }

    fun removeObserver(observer: Observer) {
        receivers.remove(observer)
    }

    fun register() {
        if (registered)
            return

        try {
            context.registerReceiverCompat(broadcastReceiver, IntentFilter().apply {
                addAction(Intents.ACTION_SERVICE_RECREATED)
                addAction(Intents.ACTION_CLASH_STARTED)
                addAction(Intents.ACTION_CLASH_STOPPED)
                addAction(Intents.ACTION_PROFILE_CHANGED)
                addAction(Intents.ACTION_PROFILE_UPDATE_COMPLETED)
                addAction(Intents.ACTION_PROFILE_UPDATE_FAILED)
                addAction(Intents.ACTION_PROFILE_LOADED)
                addAction(Intents.ACTION_RUNTIME_CONFIG_UPDATED)
                addAction(Intents.ACTION_DEBUG_UI_LOG)
            }, Permissions.RECEIVE_SELF_BROADCASTS, null)

            registered = true
            val gen = ++registrationGen
            statusQueryJob?.cancel()
            statusQueryJob = Global.launch(Dispatchers.Main.immediate) {
                val running = StatusClient(context).queryCurrentProfile() != null
                if (!registered || registrationGen != gen) {
                    return@launch
                }
                if (clashRunning != running) {
                    clashRunning = running
                    receivers.toList().forEach {
                        if (running) {
                            it.onStarted()
                        } else {
                            it.onStopped(null)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w("Register global receiver: $e", e)
        }
    }

    fun unregister() {
        if (!registered)
            return

        statusQueryJob?.cancel()
        statusQueryJob = null
        registrationGen++

        try {
            context.unregisterReceiver(broadcastReceiver)
        } catch (e: Exception) {
            Log.w("Unregister global receiver: $e", e)
        } finally {
            registered = false
            clashRunning = false
        }
    }
}
