package com.github.kr328.clash

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.design.R
import com.github.kr328.clash.remote.StatusClient
import com.github.kr328.clash.util.startClashService
import com.github.kr328.clash.util.stopClashService
import com.github.kr328.clash.util.withProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class ExternalControlActivity : ComponentActivity(), CoroutineScope by MainScope() {
    private val requestVpnPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                try {
                    startClashService()
                    Toast.makeText(this, R.string.external_control_started, Toast.LENGTH_LONG).show()
                } catch (_: Exception) {
                    Toast.makeText(this, R.string.unable_to_start_vpn, Toast.LENGTH_LONG).show()
                }
            } else {
                Toast.makeText(this, R.string.unable_to_start_vpn, Toast.LENGTH_LONG).show()
            }

            finish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val forward = Intent(this, ImportSchemeActivity::class.java).apply {
                    data = intent.data
                }
                startActivity(forward)
                finish()
                return
            }

            Intents.ACTION_TOGGLE_CLASH -> {
                launch {
                    if (isClashRunning()) stopClash() else startClash()
                }
                return
            }

            Intents.ACTION_START_CLASH -> {
                launch {
                    if (!isClashRunning()) {
                        startClash()
                    } else {
                        Toast.makeText(
                            this@ExternalControlActivity,
                            R.string.external_control_started,
                            Toast.LENGTH_LONG,
                        ).show()
                        finish()
                    }
                }
                return
            }

            Intents.ACTION_STOP_CLASH -> {
                launch {
                    if (isClashRunning()) {
                        stopClash()
                    } else {
                        Toast.makeText(
                            this@ExternalControlActivity,
                            R.string.external_control_stopped,
                            Toast.LENGTH_LONG,
                        ).show()
                        finish()
                    }
                }
                return
            }

            else -> return finish()
        }
    }

    private suspend fun startClash() {
        val active = try {
            withProfile { queryActive() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (active == null) {
            Toast.makeText(this, R.string.no_profile_selected, Toast.LENGTH_LONG).show()
            finish()
            return
        }

        try {
            val vpnRequest = startClashService()
            if (vpnRequest != null) {
                requestVpnPermission.launch(vpnRequest)
                return
            }
            Toast.makeText(this, R.string.external_control_started, Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            Toast.makeText(this, R.string.unable_to_start_vpn, Toast.LENGTH_LONG).show()
        }

        finish()
    }

    private fun stopClash() {
        stopClashService()
        Toast.makeText(this, R.string.external_control_stopped, Toast.LENGTH_LONG).show()
        finish()
    }

    private suspend fun isClashRunning(): Boolean {
        return StatusClient(this).queryCurrentProfile() != null
    }

    override fun onDestroy() {
        cancel()
        super.onDestroy()
    }
}
