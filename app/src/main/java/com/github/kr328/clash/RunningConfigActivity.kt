package com.github.kr328.clash

import android.graphics.Bitmap
import android.graphics.Color
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.RunningConfigDesign
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.share.RuntimeLanShareServer
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.io.File

class RunningConfigActivity : BaseActivity<RunningConfigDesign>() {
    private var currentRuntimeYaml: String? = null
    private var qrDialog: AlertDialog? = null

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
        runCatching { qrDialog?.dismiss() }
        qrDialog = null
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
        val shareInfo = try {
            RuntimeLanShareServer.start(runtimeYaml)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            design.showToast(R.string.running_config_share_start_failed, ToastDuration.Long)
            return
        }
        val size = (resources.displayMetrics.density * 240).toInt()
        val qr = withContext(Dispatchers.Default) {
            createQrBitmap(shareInfo.primaryUrl, size, size)
        }
        showQrDialog(shareInfo.primaryUrl, shareInfo.ttlSecs, qr)
    }

    private fun showQrDialog(url: String, ttlSecs: Long, qr: Bitmap) {

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }
        val image = ImageView(this).apply { setImageBitmap(qr) }
        val text = TextView(this).apply {
            text = getString(R.string.running_config_share_url_hint, ttlSecs, url)
            setTextIsSelectable(true)
        }
        container.addView(image)
        container.addView(text)

        runCatching { qrDialog?.dismiss() }
        qrDialog = AlertDialog.Builder(this)
            .setTitle(R.string.share_qr_code)
            .setView(container)
            .setPositiveButton(android.R.string.ok, null)
            .show()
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
