package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import com.github.kr328.clash.design.databinding.DesignSettingsCommonBinding
import com.github.kr328.clash.design.model.Behavior
import com.github.kr328.clash.design.model.DarkMode
import com.github.kr328.clash.design.preference.*
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.bindAppBarElevation
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root
import com.github.kr328.clash.service.store.ServiceStore

class AppSettingsDesign(
    context: Context,
    uiStore: UiStore,
    srvStore: ServiceStore,
    behavior: Behavior,
    running: Boolean,
    onHideIconChange: (hide: Boolean) -> Unit,
    processLookupEnabled: Boolean = true,
    onProcessLookupChange: (enabled: Boolean) -> Unit = {},
) : Design<AppSettingsDesign.Request>(context) {
    enum class Request {
        ReCreateAllActivities,
        PushConnectivitySyncSettings,
    }

    private val binding = DesignSettingsCommonBinding
        .inflate(context.layoutInflater, context.root, false)

    private var processLookupState: Boolean = processLookupEnabled

    override val root: View
        get() = binding.root

    init {
        binding.surface = surface

        binding.activityBarLayout.applyFrom(context)

        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)

        val screen = preferenceScreen(context) {
            category(R.string.interface_)

            selectableList(
                value = uiStore::darkMode,
                values = DarkMode.values(),
                valuesText = arrayOf(
                    R.string.follow_system_android_10,
                    R.string.always_light,
                    R.string.always_dark
                ),
                icon = R.drawable.ic_baseline_brightness_4,
                title = R.string.dark_mode
            ) {
                listener = OnChangedListener {
                    requests.trySend(Request.ReCreateAllActivities)
                }
            }

            switch(
                value = uiStore::hideAppIcon,
                icon = R.drawable.ic_baseline_hide,
                title = R.string.hide_app_icon_title,
                summary = R.string.hide_app_icon_desc,
            ) {
                listener = OnChangedListener {
                    onHideIconChange(uiStore::hideAppIcon.get())
                }
            }

            category(R.string.settings_category_updates)

            switch(
                value = uiStore::autoCheckAppUpdate,
                icon = R.drawable.ic_baseline_update,
                title = R.string.auto_check_app_update,
                summary = R.string.auto_check_app_update_summary,
            )

            switch(
                value = uiStore::autoDownloadAppUpdate,
                icon = R.drawable.ic_baseline_update,
                title = R.string.auto_download_app_update,
                summary = R.string.auto_download_app_update_summary,
            )

            category(R.string.webdav_sync)

            val pushSyncSettings: () -> Unit = {
                requests.trySend(Request.PushConnectivitySyncSettings)
            }

            editableText(
                value = uiStore::webdavUrl,
                adapter = StoredStringAdapter,
                icon = R.drawable.ic_baseline_public,
                title = R.string.webdav_url,
                placeholder = R.string.webdav_not_set,
                onCommit = pushSyncSettings,
            )

            editableText(
                value = uiStore::webdavUsername,
                adapter = StoredStringAdapter,
                icon = R.drawable.ic_baseline_assignment,
                title = R.string.webdav_username,
                placeholder = R.string.webdav_not_set,
                onCommit = pushSyncSettings,
            )

            editableText(
                value = uiStore::webdavPassword,
                adapter = StoredStringAdapter,
                icon = R.drawable.ic_baseline_vpn_lock,
                title = R.string.webdav_password,
                placeholder = R.string.webdav_not_set,
                secret = true,
                secretSummary = R.string.webdav_password_set,
                onCommit = pushSyncSettings,
            )

            category(R.string.settings_category_service_performance)

            switch(
                value = behavior::autoRestart,
                icon = R.drawable.ic_baseline_restore,
                title = R.string.auto_restart,
                summary = R.string.allow_clash_auto_restart,
            )

            switch(
                value = srvStore::dynamicNotification,
                icon = R.drawable.ic_baseline_domain,
                title = R.string.show_traffic,
                summary = R.string.show_traffic_summary
            ) {
                enabled = !running
            }

            switch(
                value = this@AppSettingsDesign::processLookupState,
                icon = R.drawable.ic_baseline_view_list,
                title = R.string.process_lookup_title,
                summary = R.string.process_lookup_summary,
            ) {
                listener = OnChangedListener {
                    onProcessLookupChange(processLookupState)
                }
            }
        }

        binding.content.addView(screen.root)
    }

    companion object {
        private val StoredStringAdapter = object : NullableTextAdapter<String> {
            override fun from(value: String): String? = value.ifBlank { null }
            override fun to(text: String?): String = text?.trim().orEmpty()
        }
    }
}