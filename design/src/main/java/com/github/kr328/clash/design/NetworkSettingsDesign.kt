package com.github.kr328.clash.design

import android.content.Context
import android.os.Build
import android.text.InputType
import android.view.View
import android.widget.EditText
import com.github.kr328.clash.common.secret.SecretString
import com.github.kr328.clash.design.databinding.DesignSettingsCommonBinding
import com.github.kr328.clash.design.preference.*
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.bindAppBarElevation
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root
import com.github.kr328.clash.service.model.AccessControlMode
import com.github.kr328.clash.service.store.ServiceStore
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class NetworkSettingsDesign(
    context: Context,
    uiStore: UiStore,
    srvStore: ServiceStore,
    running: Boolean,
    allowLan: Boolean,
    strictRoute: Boolean,
    lanAddresses: List<String>,
) : Design<NetworkSettingsDesign.Request>(context) {
    private class AllowLanState(initialEnabled: Boolean) {
        var enabled: Boolean = initialEnabled
    }

    private class StrictRouteState(initialEnabled: Boolean) {
        var enabled: Boolean = initialEnabled
    }

    sealed class Request {
        object StartAccessControlList : Request()
        object StartLanDevices : Request()
        object RefreshLanPort : Request()
        data class UpdateAllowLan(val enabled: Boolean) : Request()
        data class UpdateStrictRoute(val enabled: Boolean) : Request()
        data class CopyLanAddress(val address: String) : Request()
        data class UpdateTailscaleEnabled(val enabled: Boolean) : Request()
        data class UpdateTailscaleAuthKey(val authKey: String) : Request()
        data class UpdateTailscaleHostname(val hostname: String) : Request()
    }

    private var tailscaleAuthKeyPreference: ClickablePreference? = null
    private var tailscaleHostnamePreference: ClickablePreference? = null

    fun refreshTailscaleSummary(srvStore: ServiceStore) {
        tailscaleAuthKeyPreference?.summary = context.getString(
            if (SecretString.hasContent(srvStore.tailscaleAuthKeyStored)) {
                R.string.tailscale_auth_key_configured
            } else {
                R.string.tailscale_auth_key_unconfigured
            }
        )
        val hostname = srvStore.tailscaleHostname.trim().ifEmpty { "mihomo-client" }
        tailscaleHostnamePreference?.summary = hostname
    }

    suspend fun requestTailscaleAuthKeyDialog(): String? {
        return suspendCancellableCoroutine { ctx ->
            val input = EditText(context).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                hint = context.getString(R.string.tailscale_auth_key_hint)
                setSingleLine(true)
            }
            val dialog = showManagedDialog(
                MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.tailscale_auth_key)
                    .setView(input)
                    .setPositiveButton(R.string.ok) { _, _ ->
                        if (ctx.isActive) ctx.resume(input.text?.toString()?.trim().orEmpty())
                    }
                    .setNeutralButton(R.string.tailscale_auth_key_clear) { _, _ ->
                        if (ctx.isActive) ctx.resume("")
                    }
                    .setNegativeButton(R.string.cancel) { _, _ ->
                        if (ctx.isActive) ctx.resume(null)
                    }
            )

            dialog.setOnDismissListener {
                if (ctx.isActive) ctx.resume(null)
            }
            ctx.invokeOnCancellation {
                runCatching { dialog.dismiss() }
            }
        }
    }

    suspend fun requestTailscaleHostnameDialog(current: String): String? {
        return suspendCancellableCoroutine { ctx ->
            val input = EditText(context).apply {
                inputType = InputType.TYPE_CLASS_TEXT
                setText(current.trim().ifEmpty { "mihomo-client" })
                setSingleLine(true)
                setSelection(text?.length ?: 0)
            }
            val dialog = showManagedDialog(
                MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.tailscale_hostname)
                    .setMessage(R.string.tailscale_hostname_summary)
                    .setView(input)
                    .setPositiveButton(R.string.ok) { _, _ ->
                        val next = input.text?.toString()?.trim().orEmpty().ifEmpty { "mihomo-client" }
                        if (ctx.isActive) ctx.resume(next)
                    }
                    .setNegativeButton(R.string.cancel) { _, _ ->
                        if (ctx.isActive) ctx.resume(null)
                    }
            )

            dialog.setOnDismissListener {
                if (ctx.isActive) ctx.resume(null)
            }
            ctx.invokeOnCancellation {
                runCatching { dialog.dismiss() }
            }
        }
    }

    private val shownLanAddresses = lanAddresses.toMutableList()
    private var lanAddressPreference: ClickablePreference? = null

    fun replaceLanPort(port: Int) {
        if (port !in 1..65535) return
        for (index in shownLanAddresses.indices) {
            val host = shownLanAddresses[index].substringBeforeLast(':')
            shownLanAddresses[index] = "$host:$port"
        }
        val preference = lanAddressPreference ?: return
        val first = shownLanAddresses.firstOrNull() ?: return
        preference.summary = first
        preference.enabled = true
    }

    private val binding = DesignSettingsCommonBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    init {
        binding.surface = surface

        binding.activityBarLayout.applyFrom(context)

        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)

        val screen = preferenceScreen(context) {
            val vpnDependencies: MutableList<Preference> = mutableListOf()
            val allowLanState = AllowLanState(allowLan)
            val strictRouteState = StrictRouteState(if (allowLan) false else strictRoute)

            category(R.string.network_category_lan)

            val lanSwitch = switch(
                value = allowLanState::enabled,
                title = R.string.allow_lan,
                summary = R.string.allow_lan_summary,
            )

            val lanAddress = clickable(
                title = R.string.lan_address,
                summary = if (allowLanState.enabled) R.string.tap_to_copy else R.string.lan_address_disabled,
            ) {
                lanAddressPreference = this
                enabled = allowLanState.enabled && shownLanAddresses.isNotEmpty()
                trailingAction(
                    icon = R.drawable.ic_baseline_sync,
                    contentDescription = context.getString(R.string.refresh_lan_port),
                ) {
                    requests.trySend(Request.RefreshLanPort)
                }
                trailingVisible = allowLanState.enabled
                clicked {
                    val firstAddress = shownLanAddresses.firstOrNull() ?: return@clicked
                    requests.trySend(Request.CopyLanAddress(firstAddress))
                    this@NetworkSettingsDesign.launch {
                        showToast(R.string.copied, ToastDuration.Short)
                    }
                }
            }

            val lanDevices = clickable(
                title = R.string.lan_connected_devices,
                summary = R.string.lan_connected_devices_summary,
            ) {
                enabled = allowLanState.enabled
                clicked {
                    requests.trySend(Request.StartLanDevices)
                }
            }

            if (allowLanState.enabled && shownLanAddresses.isNotEmpty()) {
                lanAddress.summary = shownLanAddresses.first()
            } else if (allowLanState.enabled) {
                lanAddress.summary = context.getString(R.string.lan_address_unavailable)
                lanAddress.enabled = false
            }

            category(R.string.network_category_app_routing)

            selectableList(
                value = srvStore::accessControlMode,
                values = AccessControlMode.values(),
                valuesText = arrayOf(
                    R.string.allow_all_apps,
                    R.string.allow_selected_apps,
                    R.string.deny_selected_apps
                ),
                title = R.string.access_control_mode,
                configure = vpnDependencies::add,
            )

            val modeLabel = context.getString(
                when (srvStore.accessControlMode) {
                    AccessControlMode.AcceptSelected -> R.string.access_control_mode_allow
                    AccessControlMode.DenySelected -> R.string.access_control_mode_deny
                    AccessControlMode.AcceptAll -> R.string.access_control_mode_all
                }
            )
            clickable(
                title = R.string.access_control_packages,
            ) {
                summary = context.getString(
                    R.string.access_control_packages_summary_with_mode,
                    modeLabel,
                    srvStore.accessControlPackages.size,
                )
                clicked {
                    requests.trySend(Request.StartAccessControlList)
                }
            }

            category(R.string.network_category_vpn_routing)

            val vpn = switch(
                value = uiStore::enableVpn,
                icon = R.drawable.ic_baseline_vpn_lock,
                title = R.string.route_system_traffic,
                summary = R.string.routing_via_vpn_service
            ) {
                listener = OnChangedListener {
                    vpnDependencies.forEach {
                        it.enabled = uiStore.enableVpn
                    }
                }
            }

            val strictRouteSwitch = switch(
                value = strictRouteState::enabled,
                title = R.string.strict_route,
                summary = R.string.strict_route_summary,
            ) {
                listener = OnChangedListener {
                    if (!allowLanState.enabled) {
                        requests.trySend(Request.UpdateStrictRoute(strictRouteState.enabled))
                    }
                }
            }

            lanSwitch.listener = OnChangedListener {
                requests.trySend(Request.UpdateAllowLan(allowLanState.enabled))
                if (!allowLanState.enabled) {
                    lanAddress.summary = context.getString(R.string.lan_address_disabled)
                    lanAddress.enabled = false
                    lanAddress.trailingVisible = false
                    lanDevices.enabled = false
                    strictRouteState.enabled = true
                    strictRouteSwitch.checked = true
                    strictRouteSwitch.enabled = true
                    strictRouteSwitch.summary = context.getString(R.string.strict_route_summary)
                } else {
                    lanDevices.enabled = true
                    lanAddress.trailingVisible = true
                    val firstAddress = shownLanAddresses.firstOrNull()
                    if (firstAddress == null) {
                        lanAddress.summary = context.getString(R.string.lan_address_unavailable)
                        lanAddress.enabled = false
                    } else {
                        lanAddress.summary = firstAddress
                        lanAddress.enabled = true
                    }
                    strictRouteState.enabled = false
                    strictRouteSwitch.checked = false
                    strictRouteSwitch.enabled = false
                    strictRouteSwitch.summary =
                        context.getString(R.string.strict_route_summary_mutex_with_allow_lan)
                }
            }

            if (allowLanState.enabled) {
                strictRouteSwitch.enabled = false
                strictRouteSwitch.summary =
                    context.getString(R.string.strict_route_summary_mutex_with_allow_lan)
            }

            switch(
                value = srvStore::bypassPrivateNetwork,
                title = R.string.bypass_private_network,
                summary = R.string.bypass_private_network_summary,
                configure = vpnDependencies::add,
            )

            switch(
                value = srvStore::dnsHijacking,
                title = R.string.dns_hijacking,
                summary = R.string.dns_hijacking_summary,
                configure = vpnDependencies::add,
            )

            switch(
                value = srvStore::allowIpv6,
                title = R.string.allow_ipv6,
                summary = R.string.allow_ipv6_summary,
                configure = vpnDependencies::add,
            )

            category(R.string.network_category_vpn_advanced)

            selectableList(
                value = srvStore::tunStackMode,
                values = arrayOf(
                    "system",
                    "gvisor",
                    "mixed"
                ),
                valuesText = arrayOf(
                    R.string.tun_stack_system,
                    R.string.tun_stack_gvisor,
                    R.string.tun_stack_mixed
                ),
                title = R.string.tun_stack_mode,
                configure = vpnDependencies::add,
            )

            switch(
                value = srvStore::allowBypass,
                title = R.string.allow_bypass,
                summary = R.string.allow_bypass_summary,
                configure = vpnDependencies::add,
            )

            if (Build.VERSION.SDK_INT >= 29) {
                switch(
                    value = srvStore::systemProxy,
                    title = R.string.system_proxy,
                    summary = R.string.system_proxy_summary,
                    configure = vpnDependencies::add,
                )
            }

            // 不加入 vpnDependencies：允许 VPN 运行中随时开关或填写 Tailscale Auth Key 并即时热重载
            category(R.string.network_category_tailscale)

            switch(
                value = srvStore::tailscaleCoexistEnabled,
                title = R.string.tailscale_coexist_enable,
                summary = R.string.tailscale_coexist_summary,
            ) {
                listener = OnChangedListener {
                    requests.trySend(Request.UpdateTailscaleEnabled(srvStore.tailscaleCoexistEnabled))
                }
            }

            clickable(
                title = R.string.tailscale_auth_key,
                summary = if (SecretString.hasContent(srvStore.tailscaleAuthKeyStored)) {
                    R.string.tailscale_auth_key_configured
                } else {
                    R.string.tailscale_auth_key_unconfigured
                },
            ) {
                tailscaleAuthKeyPreference = this
                clicked {
                    this@NetworkSettingsDesign.launch {
                        val nextKey = requestTailscaleAuthKeyDialog() ?: return@launch
                        requests.trySend(Request.UpdateTailscaleAuthKey(nextKey))
                    }
                }
            }

            clickable(
                title = R.string.tailscale_hostname,
                summary = R.string.tailscale_hostname_summary,
            ) {
                tailscaleHostnamePreference = this
                summary = srvStore.tailscaleHostname.trim().ifEmpty { "mihomo-client" }
                clicked {
                    this@NetworkSettingsDesign.launch {
                        val nextHost = requestTailscaleHostnameDialog(srvStore.tailscaleHostname) ?: return@launch
                        requests.trySend(Request.UpdateTailscaleHostname(nextHost))
                    }
                }
            }

            if (running) {
                vpn.enabled = false

                vpnDependencies.forEach {
                    it.enabled = false
                }
            } else {
                vpn.listener?.onChanged()
            }
        }

        binding.content.addView(screen.root)

        if (running) {
            launch {
                showToast(R.string.options_unavailable, ToastDuration.Indefinite)
            }
        }
    }
}