package com.github.kr328.clash.design.component

import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.design.ProxyDesign
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.databinding.DialogProxyToolsBinding
import com.github.kr328.clash.design.dialog.AppBottomSheetDialog
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.design.util.layoutInflater
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.switchmaterial.SwitchMaterial

/**
 * One button for mode, delay timeout, ad blocking, and concurrency.
 * The choices open in a bottom drawer so the proxy list keeps the space.
 */
class ProxyToolsDrawer(
    private val button: MaterialButton,
    private val uiStore: UiStore,
    initialMode: TunnelState.Mode?,
    initialAdsBlock: Boolean,
    private val onBadgeModeChanged: (Boolean) -> Unit,
    private val onRequest: (ProxyDesign.Request) -> Unit,
) {
    private var mode: TunnelState.Mode? = initialMode
    private var adsBlock: Boolean = initialAdsBlock
    private var suppressMode = false
    private var modeGroup: MaterialButtonToggleGroup? = null

    init {
        val normalizedTimeout = normalizeTimeout(uiStore.proxyDelayTestTimeoutMs)
        if (normalizedTimeout != uiStore.proxyDelayTestTimeoutMs) {
            uiStore.proxyDelayTestTimeoutMs = normalizedTimeout
        }
        val normalized = normalizeConcurrency(uiStore.proxyDelayTestConcurrency)
        if (normalized != uiStore.proxyDelayTestConcurrency) {
            uiStore.proxyDelayTestConcurrency = normalized
        }
        button.setOnClickListener { open() }
        refreshButton()
    }

    fun syncMode(mode: TunnelState.Mode) {
        this.mode = mode
        refreshButton()
        val group = modeGroup ?: return
        suppressMode = true
        try {
            checkMode(group, mode)
        } finally {
            suppressMode = false
        }
    }

    private fun open() {
        val context = button.context
        val dialog = AppBottomSheetDialog(context)
        val binding = DialogProxyToolsBinding.inflate(context.layoutInflater)
        bind(binding, dialog)
        dialog.setOnDismissListener { modeGroup = null }
        dialog.setContentView(binding.root)
        dialog.show()
        dialog.behavior.isDraggable = false
    }

    private fun bind(binding: DialogProxyToolsBinding, dialog: AppBottomSheetDialog) {
        checkMode(binding.modeToggleGroup, mode)
        when (normalizeTimeout(uiStore.proxyDelayTestTimeoutMs)) {
            500 -> binding.timeoutToggleGroup.check(R.id.timeout_500_btn)
            1000 -> binding.timeoutToggleGroup.check(R.id.timeout_1000_btn)
            3000 -> binding.timeoutToggleGroup.check(R.id.timeout_3000_btn)
            5000 -> binding.timeoutToggleGroup.check(R.id.timeout_5000_btn)
            else -> binding.timeoutToggleGroup.check(R.id.timeout_2000_btn)
        }
        binding.adsToggleGroup.check(if (adsBlock) R.id.ads_on_btn else R.id.ads_off_btn)
        binding.badgeModeToggleGroup.check(
            if (uiStore.proxyBadgeShowScore) R.id.badge_score_btn else R.id.badge_delay_btn
        )
        when (normalizeConcurrency(uiStore.proxyDelayTestConcurrency)) {
            10 -> binding.concurrencyToggleGroup.check(R.id.concurrency_10_btn)
            20 -> binding.concurrencyToggleGroup.check(R.id.concurrency_20_btn)
            50 -> binding.concurrencyToggleGroup.check(R.id.concurrency_50_btn)
            100 -> binding.concurrencyToggleGroup.check(R.id.concurrency_100_btn)
            else -> binding.concurrencyToggleGroup.check(R.id.concurrency_30_btn)
        }

        modeGroup = binding.modeToggleGroup
        addAutoDelayRow(binding.root as LinearLayout)
        binding.modeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressMode || !isChecked) return@addOnButtonCheckedListener
            val next = when (checkedId) {
                R.id.rule_mode_btn -> TunnelState.Mode.Rule
                R.id.global_mode_btn -> TunnelState.Mode.Global
                R.id.direct_mode_btn -> TunnelState.Mode.Direct
                R.id.offline_mode_btn -> TunnelState.Mode.Offline
                else -> return@addOnButtonCheckedListener
            }
            mode = next
            refreshButton()
            onRequest(ProxyDesign.Request.PatchMode(next))
        }
        binding.timeoutToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val timeoutMs = when (checkedId) {
                R.id.timeout_500_btn -> 500
                R.id.timeout_1000_btn -> 1000
                R.id.timeout_2000_btn -> 2000
                R.id.timeout_3000_btn -> 3000
                R.id.timeout_5000_btn -> 5000
                else -> return@addOnButtonCheckedListener
            }
            uiStore.proxyDelayTestTimeoutMs = timeoutMs
            onRequest(ProxyDesign.Request.PatchTimeout(timeoutMs))
        }
        binding.adsToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val enabled = when (checkedId) {
                R.id.ads_on_btn -> true
                R.id.ads_off_btn -> false
                else -> return@addOnButtonCheckedListener
            }
            adsBlock = enabled
            onRequest(ProxyDesign.Request.PatchAdsBlock(enabled))
        }
        binding.badgeModeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val showScore = when (checkedId) {
                R.id.badge_score_btn -> true
                R.id.badge_delay_btn -> false
                else -> return@addOnButtonCheckedListener
            }
            if (uiStore.proxyBadgeShowScore != showScore) {
                uiStore.proxyBadgeShowScore = showScore
                onBadgeModeChanged(showScore)
            }
        }
        binding.concurrencyToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val concurrency = when (checkedId) {
                R.id.concurrency_10_btn -> 10
                R.id.concurrency_20_btn -> 20
                R.id.concurrency_30_btn -> 30
                R.id.concurrency_50_btn -> 50
                R.id.concurrency_100_btn -> 100
                else -> return@addOnButtonCheckedListener
            }
            uiStore.proxyDelayTestConcurrency = concurrency
            onRequest(ProxyDesign.Request.PatchConcurrency(concurrency))
        }
        binding.connectivityStatsBtn.setOnClickListener {
            dialog.dismiss()
            onRequest(ProxyDesign.Request.ClearConnectivityStats)
        }
        binding.flushFakeIpBtn.setOnClickListener {
            dialog.dismiss()
            onRequest(ProxyDesign.Request.FlushFakeIpCache)
        }
    }

    private fun addAutoDelayRow(parent: LinearLayout) {
        val context = parent.context
        val pad = (8 * context.resources.displayMetrics.density).toInt()
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, 0)
        }
        val label = TextView(context).apply {
            text = context.getString(R.string.auto_delay_detection) +
                " · " + context.getString(R.string.auto_delay_detection_interval)
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val toggle = SwitchMaterial(context).apply {
            isChecked = uiStore.autoDelayDetection
            setOnCheckedChangeListener { _, checked ->
                uiStore.autoDelayDetection = checked
                val minutes = uiStore.autoDelayDetectionIntervalMinutes.coerceAtLeast(1)
                onRequest(ProxyDesign.Request.PatchAutoDelay(checked, minutes))
            }
        }
        row.addView(label)
        row.addView(toggle)
        val insertIndex = (parent.childCount - 2).coerceAtLeast(0)
        parent.addView(row, insertIndex)
    }

    private fun checkMode(group: MaterialButtonToggleGroup, mode: TunnelState.Mode?) {
        when (mode) {
            TunnelState.Mode.Rule -> group.check(R.id.rule_mode_btn)
            TunnelState.Mode.Global -> group.check(R.id.global_mode_btn)
            TunnelState.Mode.Direct -> group.check(R.id.direct_mode_btn)
            TunnelState.Mode.Offline -> group.check(R.id.offline_mode_btn)
            else -> group.clearChecked()
        }
    }

    private fun refreshButton() {
        button.text = button.context.getString(
            when (mode) {
                TunnelState.Mode.Global -> R.string.proxy_global
                TunnelState.Mode.Direct -> R.string.proxy_direct
                TunnelState.Mode.Offline -> R.string.proxy_offline
                TunnelState.Mode.Rule -> R.string.proxy_rule
                else -> R.string.mode
            }
        )
    }

    private fun normalizeTimeout(value: Int): Int = when (value) {
        500, 1000, 2000, 3000, 5000 -> value
        else -> 2000
    }

    private fun normalizeConcurrency(value: Int): Int = when (value) {
        10, 20, 30, 50, 100 -> value
        else -> 30
    }
}
