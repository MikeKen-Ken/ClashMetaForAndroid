package com.github.kr328.clash.design.store

import android.content.Context
import com.github.kr328.clash.common.secret.SecretString
import com.github.kr328.clash.common.store.Store
import com.github.kr328.clash.common.store.asStoreProvider
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.design.model.AppInfoSort
import com.github.kr328.clash.design.model.DarkMode

class UiStore(context: Context) {
    private val store = Store(
        context
            .getSharedPreferences(PREFERENCE_NAME, Context.MODE_PRIVATE)
            .asStoreProvider()
    )

    var enableVpn: Boolean by store.boolean(
        key = "enable_vpn",
        defaultValue = true
    )

    var darkMode: DarkMode by store.enum(
        key = "dark_mode",
        defaultValue = DarkMode.Auto,
        values = DarkMode.values()
    )

    var hideAppIcon: Boolean by store.boolean(
        key = "hide_app_icon",
        defaultValue = false
    )

    /** WebDAV 同步连接配置。 */
    var webdavUrl: String by store.string(
        key = "webdav_url",
        defaultValue = ""
    )

    var webdavUsername: String by store.string(
        key = "webdav_username",
        defaultValue = ""
    )

    private var webdavPasswordStored: String by store.string(
        key = "webdav_password",
        defaultValue = ""
    )

    var webdavPassword: String
        get() {
            val stored = webdavPasswordStored
            val plain = SecretString.unwrap(stored)
            if (plain.isNotEmpty() &&
                (!SecretString.isWrapped(stored) || plain == stored) &&
                SecretString.canWrap()
            ) {
                webdavPasswordStored = SecretString.wrap(plain)
            }
            return plain
        }
        set(value) {
            webdavPasswordStored = SecretString.wrap(value)
        }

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

    var proxyExcludeNotSelectable by store.boolean(
        key = "proxy_exclude_not_selectable",
        defaultValue = false,
    )

    var proxyHideUnavailable by store.boolean(
        key = "proxy_hide_unavailable",
        defaultValue = false,
    )

    /** Region emoji selected on the proxy page. Empty shows every country. */
    var proxyRegionFilter: String by store.string(
        key = "proxy_region_filter",
        defaultValue = "",
    )

    /** When false, node cards hide the type/UDP subtitle. Effective delay stays. */
    var proxyShowDetail by store.boolean(
        key = "proxy_show_detail",
        defaultValue = true,
    )

    /** True shows 0-100 score badge on proxy cards; false shows effective average delay (ms). */
    var proxyBadgeShowScore by store.boolean(
        key = "proxy_badge_show_score",
        defaultValue = true,
    )

    var proxyLine: Int by store.int(
        key = "proxy_line",
        defaultValue = 3
    )

    var proxySort: ProxySort by store.enum(
        key = "proxy_sort",
        defaultValue = ProxySort.Default,
        values = ProxySort.values()
    )

    var proxyLastGroup: String by store.string(
        key = "proxy_last_group",
        defaultValue = ""
    )

    /** Last panel left in front. Empty until the user opens one. */
    var lastPanel: String by store.string(
        key = "last_panel",
        defaultValue = "",
    )

    /** 前端自己记录代理页模式（规则/全局/直连），用于按钮选中状态，与电脑端一致不依赖 core 返回的 mode */
    var proxyUiMode: TunnelState.Mode by store.enum(
        key = "proxy_ui_mode",
        defaultValue = TunnelState.Mode.Rule,
        values = TunnelState.Mode.values()
    )

    var accessControlSort: AppInfoSort by store.enum(
        key = "access_control_sort",
        defaultValue = AppInfoSort.Label,
        values = AppInfoSort.values(),
    )

    var accessControlReverse: Boolean by store.boolean(
        key = "access_control_reverse",
        defaultValue = false
    )

    var accessControlSystemApp: Boolean by store.boolean(
        key = "access_control_system_app",
        defaultValue = false,
    )

    /** 已关闭连接保留条数上限，可选 1000/5000/10000/20000，默认 5000 */
    var connectionsClosedLimit: Int by store.int(
        key = "connections_closed_limit",
        defaultValue = 5000,
    )

    /** 已禁用的局域网来源 IP（用于设备级拦截） */
    var lanBlockedSourceIps: Set<String> by store.stringSet(
        key = "lan_blocked_source_ips",
        defaultValue = emptySet(),
    )

    /** 延迟测速超时时间（毫秒），可选 500、1000、2000、3000、5000，默认 2000 */
    var proxyDelayTestTimeoutMs: Int by store.int(
        key = "proxy_delay_test_timeout_ms",
        defaultValue = 2000,
    )

    /** 延迟测速并发节点数，可选 10、20、30、50、100（与订阅健康检查共用），默认 30 */
    var proxyDelayTestConcurrency: Int by store.int(
        key = "proxy_delay_test_concurrency",
        defaultValue = 30,
    )

    /** 只测当前节点的可选定时器，默认关闭。 */
    var autoDelayDetection: Boolean by store.boolean(
        key = "auto_delay_detection",
        defaultValue = false,
    )

    var autoDelayDetectionIntervalMinutes: Int by store.int(
        key = "auto_delay_detection_interval_minutes",
        defaultValue = 5,
    )

    var autoCheckAppUpdate: Boolean by store.boolean(
        key = "auto_check_app_update",
        defaultValue = true,
    )

    var autoDownloadAppUpdate: Boolean by store.boolean(
        key = "auto_download_app_update",
        defaultValue = true,
    )

    var promptedReadyAppUpdateVersion: String by store.string(
        key = "prompted_ready_app_update_version",
        defaultValue = "",
    )

    var lastAppUpdateCheckAt: Long by store.long(
        key = "last_app_update_check_at",
        defaultValue = 0L,
    )

    var ignoredAppUpdateVersion: String by store.string(
        key = "ignored_app_update_version",
        defaultValue = "",
    )

    companion object {
        private const val PREFERENCE_NAME = "ui"
    }
}
