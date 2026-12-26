package com.github.kr328.clash

import android.content.res.Configuration
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.github.kr328.clash.common.Global
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.common.util.setUUID
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.model.DarkMode
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.remote.Remote
import com.github.kr328.clash.service.model.Profile
import com.github.kr328.clash.util.withProfile
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.net.URI
import java.util.Locale

internal data class ImportSchemeRequest(
    val type: Profile.Type,
    val url: String,
    val name: String?,
)

internal fun validateImportUrl(type: Profile.Type, rawUrl: String?): Boolean {
    val trimmed = rawUrl?.trim().orEmpty()
    if (trimmed.isEmpty()) return false
    return when (type) {
        Profile.Type.Url -> {
            val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return false
            val scheme = parsed.scheme?.lowercase(Locale.ROOT)
            (scheme == "http" || scheme == "https") && !parsed.host.isNullOrBlank()
        }
        Profile.Type.File -> {
            val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return false
            parsed.scheme?.lowercase(Locale.ROOT) == "content"
        }
        Profile.Type.External -> false
    }
}

internal fun parseImportSchemeRequest(
    typeParam: String?,
    urlParam: String?,
    nameParam: String?,
): ImportSchemeRequest? {
    val type = when (typeParam?.lowercase(Locale.ROOT)) {
        "file" -> Profile.Type.File
        else -> Profile.Type.Url
    }
    val url = urlParam?.trim().orEmpty()
    if (!validateImportUrl(type, url)) return null
    val name = nameParam?.trim()?.takeIf { it.isNotEmpty() }
    return ImportSchemeRequest(type = type, url = url, name = name)
}

class ImportSchemeActivity : AppCompatActivity(), CoroutineScope by MainScope() {
    private var confirming = false
    private var importDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        applyThemeFromStore()
        super.onCreate(savedInstanceState)

        val uri = intent?.data ?: return finish()
        val request = parseImportSchemeRequest(
            typeParam = uri.getQueryParameter("type"),
            urlParam = uri.getQueryParameter("url"),
            nameParam = uri.getQueryParameter("name"),
        )
        if (request == null) {
            Toast.makeText(this, R.string.invalid_url, Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val profileName = request.name ?: getString(R.string.new_profile)
        val message = "$profileName\n${request.url}"

        importDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.import_)
            .setMessage(message)
            .setPositiveButton(R.string.ok) { _, _ ->
                confirming = true
                importProfile(request, profileName)
            }
            .setNegativeButton(R.string.cancel) { _, _ ->
                finish()
            }
            .setOnCancelListener {
                if (!confirming) {
                    finish()
                }
            }
            .setOnDismissListener {
                if (!confirming && !isFinishing && !isDestroyed) {
                    finish()
                }
            }
            .show()
    }

    private fun importProfile(request: ImportSchemeRequest, profileName: String) {
        val activityRef = WeakReference(this)
        val appContext = applicationContext
        Global.launch(Dispatchers.IO) {
            try {
                // 使用 withTemporaryBind + NonCancellable 确保 create+patch 原子完成，不因页面关闭留下孤立 Pending
                val uuid = withContext(NonCancellable) {
                    Remote.service.withTemporaryBind {
                        withProfile {
                            create(request.type, profileName).also {
                                patch(it, profileName, request.url, 0)
                            }
                        }
                    }
                }
                withContext(Dispatchers.Main) {
                    val host = activityRef.get()
                    if (host != null && !host.isFinishing && !host.isDestroyed) {
                        host.startActivity(PropertiesActivity::class.intent.setUUID(uuid))
                        host.finish()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    val msg = e.message?.takeIf { it.isNotBlank() }
                        ?: appContext.getString(R.string.invalid_url)
                    Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show()
                    val host = activityRef.get()
                    if (host != null && !host.isFinishing && !host.isDestroyed) {
                        host.finish()
                    }
                }
            }
        }
    }

    private fun applyThemeFromStore() {
        val isDark = when (UiStore(this).darkMode) {
            DarkMode.Auto ->
                (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
            DarkMode.ForceDark -> true
            DarkMode.ForceLight -> false
        }
        setTheme(if (isDark) R.style.AppThemeDark else R.style.AppThemeLight)
    }

    override fun onDestroy() {
        importDialog?.let { dialog ->
            dialog.setOnDismissListener(null)
            dialog.setOnCancelListener(null)
            runCatching { dialog.dismiss() }
        }
        importDialog = null
        cancel()
        super.onDestroy()
    }
}
