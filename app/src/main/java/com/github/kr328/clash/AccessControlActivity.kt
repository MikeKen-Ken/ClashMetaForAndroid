package com.github.kr328.clash

import android.Manifest.permission.INTERNET
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.design.AccessControlDesign
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.model.AppInfo
import com.github.kr328.clash.design.util.toAppInfo
import com.github.kr328.clash.service.model.AccessControlMode
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.util.startClashService
import com.github.kr328.clash.util.stopClashService
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

class AccessControlActivity : BaseActivity<AccessControlDesign>() {
    override suspend fun main() {
        val service = ServiceStore(this)

        val (initialMode, initialSelected) = withContext(Dispatchers.IO) {
            service.accessControlMode to service.accessControlPackages.toSet()
        }
        val selected = initialSelected.toMutableSet()
        var currentMode = initialMode

        defer {
            val shouldRestart = clashRunning && (
                currentMode != initialMode ||
                    (selected != initialSelected && currentMode != AccessControlMode.AcceptAll)
                )
            withContext(Dispatchers.IO) {
                service.accessControlMode = currentMode
                service.accessControlPackages = selected
            }
            if (shouldRestart) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@AccessControlActivity,
                        R.string.access_control_restarting_vpn,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                withContext(Dispatchers.IO) {
                    stopClashService()
                    // 最多等待 10 秒（50 * 200ms），防止 NonCancellable 上下文下服务未停止时死循环
                    var waitCount = 0
                    while (clashRunning && waitCount < 50) {
                        delay(200)
                        waitCount++
                    }
                    withContext(Dispatchers.Main) {
                        try {
                            val vpnRequest = startClashService()
                            if (vpnRequest != null) {
                                val result = startActivityForResult(
                                    ActivityResultContracts.StartActivityForResult(),
                                    vpnRequest
                                )

                                if (result.resultCode == RESULT_OK) {
                                    startClashService()
                                } else {
                                    Log.i("User denied VPN permission while restarting the service from access control")
                                }
                            }
                        } catch (e: Exception) {
                            Log.w("Unable to request VPN permission while restarting the service from access control: $e", e)
                        }
                    }
                }
            }
        }

        val design = AccessControlDesign(this, uiStore, selected, initialMode)

        setContentDesign(design)

        design.requests.send(AccessControlDesign.Request.ReloadApps)

        while (isActive) {
            select<Unit> {
                events.onReceive {

                }
                design.requests.onReceive {
                    when (it) {
                        is AccessControlDesign.Request.UpdateMode -> {
                            currentMode = it.mode
                            withContext(Dispatchers.IO) {
                                service.accessControlMode = it.mode
                            }
                        }

                        AccessControlDesign.Request.ReloadApps -> {
                            design.setLoading(true)
                            design.patchApps(loadApps(selected))
                        }

                        AccessControlDesign.Request.SelectAll -> {
                            val all = withContext(Dispatchers.Default) {
                                design.apps.map(AppInfo::packageName)
                            }

                            selected.clear()
                            selected.addAll(all)

                            design.rebindAll()
                        }

                        AccessControlDesign.Request.SelectNone -> {
                            selected.clear()

                            design.rebindAll()
                        }

                        AccessControlDesign.Request.SelectInvert -> {
                            val all = withContext(Dispatchers.Default) {
                                design.apps.map(AppInfo::packageName).toSet() - selected
                            }

                            selected.clear()
                            selected.addAll(all)

                            design.rebindAll()
                        }

                        AccessControlDesign.Request.Import -> {
                            val clipboard = getSystemService<ClipboardManager>()
                            val data = clipboard?.primaryClip

                            if (data != null && data.itemCount > 0) {
                                val packages = data.getItemAt(0).text
                                    ?.toString()
                                    ?.split("\n")
                                    ?.toSet()
                                    ?: emptySet()
                                val all = design.apps.map(AppInfo::packageName).intersect(packages)

                                selected.clear()
                                selected.addAll(all)
                            }

                            design.rebindAll()
                        }

                        AccessControlDesign.Request.Export -> {
                            val clipboard = getSystemService<ClipboardManager>()

                            val data = ClipData.newPlainText(
                                "packages",
                                selected.joinToString("\n")
                            )

                            clipboard?.setPrimaryClip(data)
                        }
                    }
                }
            }
        }
    }

    private suspend fun loadApps(selected: Set<String>): List<AppInfo> =
        withContext(Dispatchers.IO) {
            val reverse = uiStore.accessControlReverse
            val sort = uiStore.accessControlSort
            val systemApp = uiStore.accessControlSystemApp

            val base = compareByDescending<AppInfo> { it.packageName in selected }
            val comparator = if (reverse) base.thenDescending(sort) else base.then(sort)

            val pm = packageManager
            val packages = pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)

            packages.asSequence()
                .filter {
                    it.packageName != packageName
                }
                .filter {
                    it.applicationInfo != null
                }
                .filter {
                    it.requestedPermissions?.contains(INTERNET) == true || it.applicationInfo!!.uid < android.os.Process.FIRST_APPLICATION_UID
                }
                .filter {
                    systemApp || !it.isSystemApp
                }
                .map {
                    it.toAppInfo(pm)
                }
                .sortedWith(comparator)
                .toList()
        }

    private val PackageInfo.isSystemApp: Boolean
        get() {
            return applicationInfo?.flags?.and(ApplicationInfo.FLAG_SYSTEM) != 0
        }
}