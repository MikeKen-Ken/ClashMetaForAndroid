package com.github.kr328.clash

import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.connectivitysync.ConnectivitySyncSettingsMirror
import com.github.kr328.clash.common.util.setUUID
import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.design.ProfilesDesign
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.runtimeyaml.RuntimeYamlWebDav
import com.github.kr328.clash.service.connectivitysync.ProxyPricingStorage
import com.github.kr328.clash.service.model.Profile
import com.github.kr328.clash.service.runtimeyaml.RuntimeYamlProfileSlot
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.io.File
import java.util.*
import java.util.concurrent.TimeUnit

class ProfilesActivity : BaseActivity<ProfilesDesign>() {
    override suspend fun main() {
        val design = ProfilesDesign(this)

        setContentDesign(design)

        val ticker = ticker(TimeUnit.MINUTES.toMillis(1))

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart, Event.ProfileChanged -> {
                            design.fetch()
                        }
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        ProfilesDesign.Request.Create ->
                            startActivity(NewProfileActivity::class.intent)
                        ProfilesDesign.Request.UploadRuntimeYaml ->
                            uploadRuntimeYaml(design)
                        ProfilesDesign.Request.DownloadRuntimeYaml ->
                            downloadRuntimeYaml(design)
                        ProfilesDesign.Request.RuntimeYamlAutoDownloadChanged ->
                            ConnectivitySyncSettingsMirror.push(this@ProfilesActivity)
                        is ProfilesDesign.Request.RuntimeYamlFilterUdpChanged ->
                            handleRuntimeYamlFilterUdpChanged(design, it.enabled)
                        ProfilesDesign.Request.UpdateAll ->
                            withProfile {
                                try {
                                    queryAll().forEach { p ->
                                        if (p.imported && p.type != Profile.Type.File)
                                            update(p.uuid)
                                    }
                                }
                                finally {
                                    withContext(Dispatchers.Main) {
                                        design.finishUpdateAll();
                                    }
                                }
                            }
                        is ProfilesDesign.Request.Update ->
                            withProfile { update(it.profile.uuid) }
                        is ProfilesDesign.Request.Delete ->
                            withProfile {
                                delete(it.profile.uuid)
                                if (RuntimeYamlProfileSlot.isManagedPrimary(it.profile.source)) {
                                    queryAll()
                                        .firstOrNull { p -> RuntimeYamlProfileSlot.isHiddenCompanion(p.source) }
                                        ?.let { companion -> delete(companion.uuid) }
                                }
                            }
                        is ProfilesDesign.Request.Edit ->
                            startActivity(PropertiesActivity::class.intent.setUUID(it.profile.uuid))
                        is ProfilesDesign.Request.Active -> {
                            withProfile {
                                if (!it.profile.imported) {
                                    design.requestSave(it.profile)
                                } else if (
                                    RuntimeYamlProfileSlot.isManagedPrimary(it.profile.source) &&
                                    !uiStore.runtimeYamlFilterUdp
                                ) {
                                    val companion = queryAll().firstOrNull { p ->
                                        RuntimeYamlProfileSlot.isHiddenCompanion(p.source) && p.imported
                                    }
                                    setActive(companion ?: it.profile)
                                } else {
                                    setActive(it.profile)
                                }
                            }
                        }
                        is ProfilesDesign.Request.Duplicate -> {
                            val uuid = withProfile { clone(it.profile.uuid) }

                            startActivity(PropertiesActivity::class.intent.setUUID(uuid))
                        }
                    }
                }
                if (activityStarted) {
                    ticker.onReceive {
                        design.updateElapsed()
                    }
                }
            }
        }
    }

    private suspend fun ProfilesDesign.fetch() {
        withProfile {
            val all = queryAll()
            val companionActive = all.any {
                RuntimeYamlProfileSlot.isHiddenCompanion(it.source) && it.active
            }
            val visible = all
                .filterNot { RuntimeYamlProfileSlot.isHiddenCompanion(it.source) }
                .map { profile ->
                    if (companionActive && RuntimeYamlProfileSlot.isManagedPrimary(profile.source)) {
                        profile.copy(active = true)
                    } else {
                        profile
                    }
                }
            patchProfiles(visible)
        }
    }

    private suspend fun handleRuntimeYamlFilterUdpChanged(design: ProfilesDesign, enabled: Boolean) {
        ConnectivitySyncSettingsMirror.push(this@ProfilesActivity)
        withProfile {
            val all = queryAll()
            val primary = all.firstOrNull { RuntimeYamlProfileSlot.isManagedPrimary(it.source) && it.imported }
            val companion = all.firstOrNull { RuntimeYamlProfileSlot.isHiddenCompanion(it.source) && it.imported }
            if (enabled) {
                if (primary != null && companion?.active == true) {
                    setActive(primary)
                    design.fetch()
                }
            } else if (companion != null) {
                if (primary?.active == true && !companion.active) {
                    setActive(companion)
                    design.fetch()
                }
            } else {
                uiStore.runtimeYamlFilterUdp = true
                ConnectivitySyncSettingsMirror.push(this@ProfilesActivity)
                design.showToast(R.string.runtime_yaml_all_variant_missing, ToastDuration.Long)
            }
        }
    }

    private suspend fun uploadRuntimeYaml(design: ProfilesDesign) {
        if (blockIfWebDavUnavailable(design)) return
        if (!design.confirmRuntimeYamlUpload()) return
        if (!clashRunning) {
            design.showToast(R.string.runtime_yaml_requires_running, ToastDuration.Long)
            return
        }

        val exportFile = File(cacheDir, "runtime-yaml-export.yaml")
        try {
            val activeProfile = withProfile { queryActive() }
                ?: error(getString(R.string.running_config_no_active_profile))
            val profileDirectory = File(filesDir, "imported/${activeProfile.uuid}")
            val wrote = withClash {
                writeRuntimeYamlByProfile(profileDirectory.absolutePath, exportFile.absolutePath)
            }
            if (!wrote) {
                error(getString(R.string.runtime_yaml_not_available))
            }
            val bytes = withContext(Dispatchers.IO) { exportFile.readBytes() }
            if (bytes.isEmpty()) {
                error(getString(R.string.runtime_yaml_not_available))
            }
            val remoteFileName = if (RuntimeYamlProfileSlot.isHiddenCompanion(activeProfile.source)) {
                RuntimeYamlWebDav.FILE_NAME_ALL
            } else {
                RuntimeYamlWebDav.FILE_NAME
            }
            RuntimeYamlWebDav.upload(uiStore, bytes, remoteFileName)
            design.showToast(R.string.runtime_yaml_exported, ToastDuration.Long)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            design.showExceptionToast(e)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                exportFile.delete()
            }
        }
    }

    private suspend fun downloadRuntimeYaml(design: ProfilesDesign) {
        if (blockIfWebDavUnavailable(design)) return
        if (!design.confirmRuntimeYamlDownload()) return

        try {
            val cacheFile = File(filesDir, "runtime-yaml-import.yaml")
            val cacheFileAll = File(filesDir, "runtime-yaml-import-all.yaml")
            try {
                val bytes = RuntimeYamlWebDav.download(uiStore)
                val allBytes = RuntimeYamlWebDav.downloadAllOrNull(uiStore)
                runCatching {
                    ProxyPricingStorage.applyFetchResult(
                        this@ProfilesActivity,
                        RuntimeYamlWebDav.downloadPricing(uiStore),
                    )
                }
                withContext(Dispatchers.IO) {
                    cacheFile.writeBytes(bytes)
                    if (allBytes != null) {
                        cacheFileAll.writeBytes(allBytes)
                    }
                }
                withProfile {
                    val primaryUuid = importRuntimeYaml("Imported runtime YAML", cacheFile.absolutePath)
                    val companionUuid = if (allBytes != null) {
                        importRuntimeYamlAll("Imported runtime YAML (All)", cacheFileAll.absolutePath)
                    } else {
                        null
                    }
                    val targetUuid = if (!uiStore.runtimeYamlFilterUdp && companionUuid != null) {
                        companionUuid
                    } else {
                        primaryUuid
                    }
                    val profile = queryByUUID(targetUuid)
                        ?: error("Imported runtime YAML profile was not found")
                    setActive(profile)
                }
            } finally {
                cacheFile.delete()
                cacheFileAll.delete()
            }
            design.fetch()
            design.showToast(R.string.runtime_yaml_imported, ToastDuration.Long)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            design.showExceptionToast(e)
        }
    }

    private suspend fun blockIfWebDavUnavailable(design: ProfilesDesign): Boolean {
        if (!RuntimeYamlWebDav.hasCredentials(uiStore)) {
            design.showToast(R.string.webdav_not_configured, ToastDuration.Long)
            return true
        }
        if (!RuntimeYamlWebDav.isConfigured(uiStore)) {
            design.showToast(R.string.runtime_yaml_webdav_https_required, ToastDuration.Long)
            return true
        }
        return false
    }

    override fun onProfileUpdateCompleted(uuid: UUID?) {
        if(uuid == null)
            return;
        launch {
            var name: String? = null;
            withProfile {
                name = queryByUUID(uuid)?.name
            }
            design?.showToast(
                getString(R.string.toast_profile_updated_complete, name),
                ToastDuration.Long
            )
        }
    }
    override fun onProfileUpdateFailed(uuid: UUID?, reason: String?) {
        if(uuid == null)
            return;
        launch {
            var name: String? = null;
            withProfile {
                name = queryByUUID(uuid)?.name
            }
            design?.showToast(
                getString(R.string.toast_profile_updated_failed, name, reason),
                ToastDuration.Long
            ){
                setAction(R.string.edit) {
                    startActivity(PropertiesActivity::class.intent.setUUID(uuid))
                }
            }
        }
    }
}
