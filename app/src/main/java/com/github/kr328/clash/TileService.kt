package com.github.kr328.clash

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.annotation.RequiresApi
import com.github.kr328.clash.common.compat.registerReceiverCompat
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.constants.Permissions
import com.github.kr328.clash.remote.StatusClient
import com.github.kr328.clash.util.startClashService
import com.github.kr328.clash.util.stopClashService
import com.github.kr328.clash.service.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

@RequiresApi(Build.VERSION_CODES.N)
class TileService : TileService() {
    private var currentProfile = ""
    private var clashRunning = false
    private var serviceScope: CoroutineScope? = null
    private var receiverRegistered = false

    override fun onClick() {
        val tile = qsTile ?: return

        when (tile.state) {
            Tile.STATE_INACTIVE -> {
                val vpnRequest = try {
                    startClashService()
                } catch (_: Exception) {
                    Toast.makeText(this, com.github.kr328.clash.design.R.string.unable_to_start_vpn, Toast.LENGTH_LONG).show()
                    return
                }
                if (vpnRequest != null) {
                    vpnRequest.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            val pendingIntent = PendingIntent.getActivity(
                                this,
                                0,
                                vpnRequest,
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                            )
                            startActivityAndCollapse(pendingIntent)
                        } else {
                            @Suppress("DEPRECATION")
                            startActivityAndCollapse(vpnRequest)
                        }
                    } catch (_: Exception) {
                        Toast.makeText(this, com.github.kr328.clash.design.R.string.unable_to_start_vpn, Toast.LENGTH_LONG).show()
                    }
                }
            }
            Tile.STATE_ACTIVE -> {
                stopClashService()
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()

        serviceScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        serviceScope = scope

        registerReceiverCompat(
            receiver,
            IntentFilter().apply {
                addAction(Intents.ACTION_CLASH_STARTED)
                addAction(Intents.ACTION_CLASH_STOPPED)
                addAction(Intents.ACTION_PROFILE_LOADED)
                addAction(Intents.ACTION_SERVICE_RECREATED)
            },
            Permissions.RECEIVE_SELF_BROADCASTS,
            null
        )
        receiverRegistered = true

        updateTile()

        scope.launch {
            val name = StatusClient(this@TileService).queryCurrentProfile()
            clashRunning = name != null
            currentProfile = name ?: ""
            updateTile()
        }
    }

    override fun onStopListening() {
        serviceScope?.cancel()
        serviceScope = null

        if (receiverRegistered) {
            receiverRegistered = false
            runCatching { unregisterReceiver(receiver) }
        }

        super.onStopListening()
    }

    private fun updateTile() {
        val tile = qsTile ?: return

        tile.state = if (clashRunning)
            Tile.STATE_ACTIVE
        else
            Tile.STATE_INACTIVE

        tile.label = if (currentProfile.isEmpty())
            getText(R.string.launch_name)
        else
            currentProfile

        tile.icon = Icon.createWithResource(this, R.drawable.ic_logo_service)

        tile.updateTile()
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intents.ACTION_CLASH_STARTED -> {
                    clashRunning = true
                    if (currentProfile.isEmpty()) {
                        serviceScope?.launch {
                            val name = StatusClient(this@TileService).queryCurrentProfile()
                            if (name != null) {
                                currentProfile = name
                                updateTile()
                            }
                        }
                    }
                }
                Intents.ACTION_CLASH_STOPPED, Intents.ACTION_SERVICE_RECREATED -> {
                    clashRunning = false

                    currentProfile = ""
                }
                Intents.ACTION_PROFILE_LOADED -> {
                    serviceScope?.launch {
                        currentProfile = StatusClient(this@TileService).queryCurrentProfile() ?: ""
                        updateTile()
                    }
                    return
                }
            }

            updateTile()
        }
    }
}