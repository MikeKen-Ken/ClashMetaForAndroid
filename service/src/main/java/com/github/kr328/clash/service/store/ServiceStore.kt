package com.github.kr328.clash.service.store

import android.content.Context
import com.github.kr328.clash.common.secret.SecretString
import com.github.kr328.clash.common.store.Store
import com.github.kr328.clash.common.store.asStoreProvider
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.service.PreferenceProvider
import com.github.kr328.clash.service.model.AccessControlMode
import java.util.*

class ServiceStore(context: Context) {
    private val store = Store(
        PreferenceProvider
            .createSharedPreferencesFromContext(context)
            .asStoreProvider()
    )

    var activeProfile: UUID? by store.typedString(
        key = "active_profile",
        from = { if (it.isBlank()) null else UUID.fromString(it) },
        to = { it?.toString() ?: "" }
    )

    var bypassPrivateNetwork: Boolean by store.boolean(
        key = "bypass_private_network",
        defaultValue = true
    )

    var accessControlMode: AccessControlMode by store.enum(
        key = "access_control_mode",
        defaultValue = AccessControlMode.AcceptAll,
        values = AccessControlMode.values()
    )

    var accessControlPackages by store.stringSet(
        key = "access_control_packages",
        defaultValue = emptySet()
    )

    var dnsHijacking by store.boolean(
        key = "dns_hijacking",
        defaultValue = true
    )

    var systemProxy by store.boolean(
        key = "system_proxy",
        defaultValue = true
    )

    var allowBypass by store.boolean(
        key = "allow_bypass",
        defaultValue = false
    )

    var allowIpv6 by store.boolean(
        key = "allow_ipv6",
        defaultValue = false
    )

    var tunStackMode by store.string(
        key = "tun_stack_mode",
        defaultValue = "mixed"
    )

    var dynamicNotification by store.boolean(
        key = "dynamic_notification",
        defaultValue = true
    )

    /**
     * 与 VPN 同进程持久化，供配置加载前恢复 Session 的 mode（主进程 UiStore 在 :background 下不可靠）。
     * 空串表示尚未写入，由 ConfigurationModule 从主进程 ui 偏好迁移一次。
     */
    var persistedProxyUiMode: String by store.string(
        key = "persisted_proxy_ui_mode",
        defaultValue = "",
    )

    var persistedProxyDelayTestTimeoutMs: Int by store.int(
        key = "persisted_proxy_delay_test_timeout_ms",
        defaultValue = 0,
    )

    var persistedProxyDelayTestConcurrency: Int by store.int(
        key = "persisted_proxy_delay_test_concurrency",
        defaultValue = 0,
    )

    var persistedAutoDelayDetectionSet: Boolean by store.boolean(
        key = "persisted_auto_delay_detection_set",
        defaultValue = false,
    )

    var persistedAutoDelayDetection: Boolean by store.boolean(
        key = "persisted_auto_delay_detection",
        defaultValue = false,
    )

    var persistedAutoDelayDetectionIntervalMinutes: Int by store.int(
        key = "persisted_auto_delay_detection_interval_minutes",
        defaultValue = 0,
    )

    var connectivityWebdavUrl: String by store.string(
        key = "connectivity_webdav_url",
        defaultValue = "",
    )

    var connectivityWebdavUsername: String by store.string(
        key = "connectivity_webdav_username",
        defaultValue = "",
    )

    var connectivityWebdavPasswordStored: String by store.string(
        key = "connectivity_webdav_password",
        defaultValue = "",
    )

    val connectivityWebdavPassword: String
        get() = SecretString.unwrap(connectivityWebdavPasswordStored)

    var connectivitySyncIntervalHours: Int by store.int(
        key = "connectivity_sync_interval_hours",
        defaultValue = 24,
    )

    /** Default 6h automatic runtime YAML downloads. 0 disables. Allowed values: 0, 1, 6, 12, 24. */
    var runtimeYamlAutoDownloadIntervalHours: Int by store.int(
        key = "runtime_yaml_auto_download_interval_hours",
        defaultValue = 6,
    )

    /** True uses UDP-capable synced profile; false uses all-nodes synced companion profile. */
    var runtimeYamlFilterUdp: Boolean by store.boolean(
        key = "runtime_yaml_filter_udp",
        defaultValue = true,
    )

    /** True after the UI has published WebDAV settings, or after the one-time UI preference copy. */
    var connectivitySyncSettingsReady: Boolean by store.boolean(
        key = "connectivity_sync_settings_ready",
        defaultValue = false,
    )

    /** Android-local built-in Tailscale coexistence toggle (never exported to WebDAV). */
    var tailscaleCoexistEnabled: Boolean by store.boolean(
        key = "tailscale_coexist_enabled",
        defaultValue = false,
    )

    /** Tailnet device hostname advertised by Mihomo tsnet outbound. */
    var tailscaleHostname: String by store.string(
        key = "tailscale_hostname",
        defaultValue = "mihomo-client",
    )

    /** Encrypted Tailscale auth-key stored locally via AndroidKeyStore SecretString. */
    var tailscaleAuthKeyStored: String by store.string(
        key = "tailscale_auth_key",
        defaultValue = "",
    )

    var tailscaleAuthKey: String
        get() = SecretString.unwrap(tailscaleAuthKeyStored)
        set(value) {
            val trimmed = value.trim()
            tailscaleAuthKeyStored = if (trimmed.isEmpty()) "" else SecretString.wrap(trimmed)
        }

    fun persistedProxyModeOrDefault(): TunnelState.Mode {
        if (persistedProxyUiMode.isEmpty()) return TunnelState.Mode.Rule
        return TunnelState.Mode.values().find { it.name == persistedProxyUiMode } ?: TunnelState.Mode.Rule
    }
}