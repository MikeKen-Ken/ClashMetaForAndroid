package com.github.kr328.clash

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.view.Gravity
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.getSystemService
import androidx.lifecycle.lifecycleScope
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.RunningConfigDesign
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.share.RuntimeLanShareInfo
import com.github.kr328.clash.share.RuntimeLanShareServer
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.ref.WeakReference
import java.net.Inet4Address

class RunningConfigActivity : BaseActivity<RunningConfigDesign>() {
    private var currentRuntimeYaml: String? = null
    private var activeQrDialog: AlertDialog? = null

    override suspend fun main() {
        val design = RunningConfigDesign(this)
        setContentDesign(design)
        design.setConfigText(loadConfigText())

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ClashStart, Event.ClashStop, Event.ServiceRecreated, Event.ProfileChanged, Event.ProfileLoaded, Event.RuntimeConfigUpdated -> {
                            design.setConfigText(loadConfigText())
                        }
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        RunningConfigDesign.Request.ShareByQr -> {
                            showRuntimeShareQr(design)
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        runCatching { activeQrDialog?.dismiss() }
        activeQrDialog = null
        RuntimeLanShareServer.stopAsync()
        super.onDestroy()
    }

    private suspend fun loadConfigText(): String {
        val activeProfile = withProfile { queryActive() }
            ?: return getString(R.string.running_config_no_active_profile)
        val configFile = File(filesDir, "imported/${activeProfile.uuid}/config.yaml")
        if (!configFile.exists() || !configFile.isFile) {
            return getString(R.string.running_config_file_not_found)
        }

        val profileYaml = withContext(Dispatchers.IO) { configFile.readText() }
        if (!clashRunning) {
            currentRuntimeYaml = null
            return if (profileYaml.isBlank()) getString(R.string.running_config_empty) else profileYaml
        }

        val exportFile = File(cacheDir, "running-config-export.yaml")
        val runtimeYaml = try {
            val wrote = withClash {
                writeRuntimeYamlByProfile((configFile.parentFile ?: filesDir).absolutePath, exportFile.absolutePath)
            }
            if (wrote) withContext(Dispatchers.IO) { exportFile.readText(Charsets.UTF_8) } else ""
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                exportFile.delete()
            }
        }
        currentRuntimeYaml = runtimeYaml.takeIf { it.isNotBlank() }
        val display = if (runtimeYaml.isBlank()) profileYaml else runtimeYaml
        return if (display.isBlank()) getString(R.string.running_config_empty) else display
    }

    private suspend fun showRuntimeShareQr(design: RunningConfigDesign) {
        if (!clashRunning) {
            design.showToast(R.string.running_config_share_only_when_running, ToastDuration.Long)
            return
        }

        if (currentRuntimeYaml.isNullOrBlank()) {
            loadConfigText().also { design.setConfigText(it) }
        }
        val runtimeYaml = currentRuntimeYaml
        if (runtimeYaml.isNullOrBlank()) {
            design.showToast(R.string.running_config_share_start_failed, ToastDuration.Long)
            return
        }

        val preferredIpv4 = resolvePreferredLanIpv4()
        val activityRef = WeakReference(this)
        var consumedViewRef: WeakReference<TextView>? = null
        var qrViewRef: WeakReference<ImageView>? = null

        val shareInfo = try {
            RuntimeLanShareServer.start(
                runtimeYaml = runtimeYaml,
                preferredLanIpv4 = preferredIpv4,
                onConsumed = {
                    val activity = activityRef.get() ?: return@start
                    if (activity.isDestroyed || activity.isFinishing) return@start
                    activity.runOnUiThread {
                        if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                        consumedViewRef?.get()?.text = activity.getString(R.string.running_config_share_consumed)
                        qrViewRef?.get()?.alpha = 0.35f
                    }
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            design.showToast(R.string.running_config_share_start_failed, ToastDuration.Long)
            return
        }

        val size = (resources.displayMetrics.density * 240).toInt()
        val initialQr = withContext(Dispatchers.Default) {
            createQrBitmap(shareInfo.primaryUrl, size, size)
        }
        val refs = showQrDialog(shareInfo, initialQr, size, design)
        consumedViewRef = WeakReference(refs.first)
        qrViewRef = WeakReference(refs.second)
    }

    private fun showQrDialog(
        shareInfo: RuntimeLanShareInfo,
        initialQr: Bitmap,
        qrSizePx: Int,
        design: RunningConfigDesign,
    ): Pair<TextView, ImageView> {
        runCatching { activeQrDialog?.dismiss() }

        var currentUrl = shareInfo.primaryUrl
        var usingIpv6 = shareInfo.lanUrls.isEmpty() && shareInfo.ipv6Urls.isNotEmpty()
        var ipv6Index = 0
        var lanIndex = 0

        val density = resources.displayMetrics.density
        val padH = (20 * density).toInt()
        val padV = (12 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV)
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val statusView = TextView(this).apply {
            textSize = 13f
            setPadding(0, 0, 0, (8 * density).toInt())
        }

        val image = ImageView(this).apply {
            setImageBitmap(initialQr)
            adjustViewBounds = true
        }

        val urlText = TextView(this).apply {
            setTextIsSelectable(true)
            textSize = 12f
            setPadding(0, (12 * density).toInt(), 0, 0)
        }

        fun updateTexts(url: String, isIpv6: Boolean) {
            currentUrl = url
            urlText.text = getString(R.string.running_config_share_url_hint, shareInfo.ttlSecs, url)
            statusView.text = if (isIpv6) {
                getString(R.string.running_config_share_ipv6_hint)
            } else {
                getString(R.string.running_config_share_lan_hint)
            }
        }

        fun renderQrFor(url: String, isIpv6: Boolean) {
            updateTexts(url, isIpv6)
            lifecycleScope.launch {
                val bitmap = withContext(Dispatchers.Default) {
                    createQrBitmap(url, qrSizePx, qrSizePx)
                }
                if (!isDestroyed && !isFinishing) {
                    image.setImageBitmap(bitmap)
                }
            }
        }

        updateTexts(currentUrl, usingIpv6)

        if (shareInfo.lanUrls.isNotEmpty() && shareInfo.ipv6Urls.isNotEmpty()) {
            val switchRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, (8 * density).toInt())
            }
            val lanBtn = Button(this).apply {
                text = getString(R.string.running_config_share_mode_lan)
            }
            val ipv6Btn = Button(this).apply {
                text = getString(R.string.running_config_share_mode_ipv6)
            }
            fun syncButtons() {
                lanBtn.isEnabled = usingIpv6 || shareInfo.lanUrls.size > 1
                ipv6Btn.isEnabled = !usingIpv6 || shareInfo.ipv6Urls.size > 1
            }
            lanBtn.setOnClickListener {
                if (!usingIpv6 && shareInfo.lanUrls.size > 1) {
                    lanIndex = (lanIndex + 1) % shareInfo.lanUrls.size
                }
                usingIpv6 = false
                renderQrFor(shareInfo.lanUrls[lanIndex], false)
                syncButtons()
            }
            ipv6Btn.setOnClickListener {
                if (usingIpv6 && shareInfo.ipv6Urls.size > 1) {
                    ipv6Index = (ipv6Index + 1) % shareInfo.ipv6Urls.size
                }
                usingIpv6 = true
                renderQrFor(shareInfo.ipv6Urls[ipv6Index], true)
                syncButtons()
            }
            syncButtons()
            switchRow.addView(lanBtn)
            switchRow.addView(ipv6Btn)
            container.addView(switchRow)
        }

        container.addView(statusView)
        container.addView(image)
        container.addView(urlText)

        val scroll = ScrollView(this).apply {
            addView(container)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.share_qr_code)
            .setView(scroll)
            .setNeutralButton(R.string.running_config_share_copy_url, null)
            .setPositiveButton(android.R.string.ok, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                getSystemService<ClipboardManager>()?.setPrimaryClip(
                    ClipData.newPlainText("runtime_share_url", currentUrl)
                )
                lifecycleScope.launch {
                    design.showToast(R.string.copied, ToastDuration.Short)
                }
            }
        }
        dialog.setOnDismissListener {
            if (activeQrDialog === dialog) {
                activeQrDialog = null
            }
            RuntimeLanShareServer.stopAsync()
        }

        activeQrDialog = dialog
        dialog.show()
        return statusView to image
    }

    private fun resolvePreferredLanIpv4(): String? {
        val cm = getSystemService<ConnectivityManager>() ?: return null
        val active = cm.activeNetwork
        if (active != null) {
            val caps = cm.getNetworkCapabilities(active)
            if (isWifiNetwork(caps) && !isVpnNetwork(caps)) {
                cm.getLinkProperties(active)?.let { props ->
                    extractIpv4Address(props)?.let { return it }
                }
            }
        }
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (!isWifiNetwork(caps) || isVpnNetwork(caps)) continue
            cm.getLinkProperties(network)?.let { props ->
                extractIpv4Address(props)?.let { return it }
            }
        }
        return null
    }

    private fun isWifiNetwork(caps: NetworkCapabilities?): Boolean {
        return caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    private fun isVpnNetwork(caps: NetworkCapabilities?): Boolean {
        return caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }

    private fun extractIpv4Address(props: LinkProperties): String? {
        for (linkAddr in props.linkAddresses) {
            val addr = linkAddr.address
            if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                return addr.hostAddress
            }
        }
        return null
    }

    private fun createQrBitmap(content: String, width: Int, height: Int): Bitmap {
        val matrix = MultiFormatWriter().encode(content, BarcodeFormat.QR_CODE, width, height)
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val offset = y * width
            for (x in 0 until width) {
                pixels[offset + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565).apply {
            setPixels(pixels, 0, width, 0, 0, width, height)
        }
    }
}
