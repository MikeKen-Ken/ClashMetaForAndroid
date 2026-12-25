package com.github.kr328.clash.service.clash.module

import android.app.Service
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.github.kr328.clash.common.ProxyGroupRefresh
import com.github.kr328.clash.common.compat.getColorCompat
import com.github.kr328.clash.core.bridge.Bridge
import com.github.kr328.clash.core.bridge.HealthCheckCallback
import com.github.kr328.clash.service.R
import com.github.kr328.clash.service.util.mainTaskPendingIntent
import com.github.kr328.clash.service.util.sendProxyGroupRefresh
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import org.json.JSONObject

class HealthCheckNotificationModule(service: Service) : Module<Unit>(service) {
    private val notificationManager = NotificationManagerCompat.from(service)

    companion object {
        const val CHANNEL_ID = "health_check_channel"
        const val NOTIFICATION_ID = 1001
        private const val GROUP_REFRESH_DEBOUNCE_MS = 150L
        private const val MAX_CONNECT_TIMES_PREFIX = "max-connect-times\t"
        private const val PROXY_GROUP_REFRESH_PREFIX = "proxy-group-refresh\t"

        fun createNotificationChannel(service: Service) {
            NotificationManagerCompat.from(service).createNotificationChannel(
                NotificationChannelCompat.Builder(
                    CHANNEL_ID,
                    NotificationManagerCompat.IMPORTANCE_DEFAULT
                ).setName(service.getString(R.string.health_check_notification_channel))
                    .setDescription(service.getString(R.string.health_check_notification_channel_description))
                    .build()
            )
        }
    }

    private sealed class GroupNotification {
        abstract val groupName: String

        data class HealthCheck(override val groupName: String) : GroupNotification()

        data class MaxConnectTimesTest(
            override val groupName: String,
            val proxyName: String
        ) : GroupNotification()
    }

    override suspend fun run() = coroutineScope {
        val events = Channel<GroupNotification>(Channel.UNLIMITED)
        val refreshRequests = Channel<String>(Channel.UNLIMITED)

        // Coalesce high-frequency group refresh callbacks during startup delay tests
        // instead of firing hundreds of system-wide AMS broadcasts per second.
        launch {
            val pendingGroups = linkedSetOf<String>()
            while (isActive) {
                val first = refreshRequests.receive()
                if (first.isNotBlank()) {
                    pendingGroups.add(first)
                }
                delay(GROUP_REFRESH_DEBOUNCE_MS)
                while (true) {
                    val next = refreshRequests.tryReceive().getOrNull() ?: break
                    if (next.isNotBlank()) {
                        pendingGroups.add(next)
                    }
                }
                if (pendingGroups.isNotEmpty()) {
                    pendingGroups.forEach { group ->
                        refreshGroup(group)
                    }
                    pendingGroups.clear()
                }
            }
        }

        // Register callback
        Bridge.nativeSubscribeHealthCheck(object : HealthCheckCallback {
            override fun onHealthCheckTriggered(groupName: String) {
                when (val parsed = parseEvent(groupName)) {
                    is ParsedEvent.Refresh -> {
                        refreshRequests.trySend(parsed.groupName)
                    }
                    is ParsedEvent.Notify -> {
                        events.trySend(parsed.notification)
                        refreshRequests.trySend(parsed.notification.groupName)
                    }
                }
            }
        })

        try {
            while (true) {
                select<Unit> {
                    events.onReceive { notification ->
                        showNotification(notification)
                    }
                }
            }
        } finally {
            Bridge.nativeUnsubscribeHealthCheck()
        }
    }

    private fun refreshGroup(groupName: String) {
        if (groupName.isBlank()) return

        ProxyGroupRefresh.notifyGroupChanged(groupName)
        service.sendProxyGroupRefresh(groupName)
    }

    private sealed class ParsedEvent {
        data class Refresh(val groupName: String) : ParsedEvent()
        data class Notify(val notification: GroupNotification) : ParsedEvent()
    }

    /**
     * Prefer versioned JSON from core; keep legacy tab-prefix parsing for older cores.
     */
    private fun parseEvent(payload: String): ParsedEvent {
        val trimmed = payload.trim()
        if (trimmed.startsWith("{")) {
            try {
                val json = JSONObject(trimmed)
                val type = json.optString("type")
                val group = json.optString("group")
                val proxy = json.optString("proxy")
                return when (type) {
                    "proxy-group-refresh" -> ParsedEvent.Refresh(group)
                    "max-connect-times" -> ParsedEvent.Notify(
                        GroupNotification.MaxConnectTimesTest(group, proxy)
                    )
                    else -> ParsedEvent.Notify(GroupNotification.HealthCheck(group.ifBlank { trimmed }))
                }
            } catch (_: Exception) {
                // fall through to legacy
            }
        }

        if (trimmed.startsWith(PROXY_GROUP_REFRESH_PREFIX)) {
            return ParsedEvent.Refresh(trimmed.removePrefix(PROXY_GROUP_REFRESH_PREFIX))
        }

        return ParsedEvent.Notify(parseLegacyNotification(trimmed))
    }

    private fun parseLegacyNotification(payload: String): GroupNotification {
        if (!payload.startsWith(MAX_CONNECT_TIMES_PREFIX)) {
            return GroupNotification.HealthCheck(payload)
        }

        val parts = payload.removePrefix(MAX_CONNECT_TIMES_PREFIX).split('\t', limit = 2)
        val groupName = parts.getOrNull(0).orEmpty()
        val proxyName = parts.getOrNull(1).orEmpty()

        return GroupNotification.MaxConnectTimesTest(groupName, proxyName)
    }

    private fun showNotification(notification: GroupNotification) {
        val (title, message) = when (notification) {
            is GroupNotification.HealthCheck -> {
                service.getString(R.string.health_check_triggered_title) to
                    service.getString(R.string.health_check_triggered_message, notification.groupName)
            }
            is GroupNotification.MaxConnectTimesTest -> {
                service.getString(R.string.max_connect_times_test_triggered_title) to
                    service.getString(
                        R.string.max_connect_times_test_triggered_message,
                        notification.groupName,
                        notification.proxyName
                    )
            }
        }
        val builtNotification = NotificationCompat.Builder(service, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_logo_service)
            .setColor(service.getColorCompat(R.color.color_clash))
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle()
                .bigText(message))
            .setAutoCancel(true)
            .setContentIntent(service.mainTaskPendingIntent(NOTIFICATION_ID))
            .build()

        notificationManager.notify(NOTIFICATION_ID, builtNotification)
    }
}
