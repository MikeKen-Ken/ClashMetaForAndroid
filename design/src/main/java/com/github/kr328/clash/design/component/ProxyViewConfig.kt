package com.github.kr328.clash.design.component

import android.content.Context
import android.graphics.Color
import androidx.core.content.ContextCompat
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.util.getPixels
import com.github.kr328.clash.design.util.resolveThemedColor
import com.github.kr328.clash.design.util.resolveThemedResourceId

class ProxyViewConfig(val context: Context, proxyLine: Int) {
    var showDetail: Boolean = true
    var showScoreBadge: Boolean = true
    val scoreBadgeFormat: String = context.getString(R.string.proxy_score_badge_format)
    private val colorSurface = context.resolveThemedColor(com.google.android.material.R.attr.colorSurface)

    val clickableBackground =
        context.resolveThemedResourceId(android.R.attr.selectableItemBackground)

    val selectedControl = context.resolveThemedColor(com.google.android.material.R.attr.colorOnPrimary)
    val selectedBackground = context.resolveThemedColor(R.attr.colorProxySelectedBg)
    val selectedStrokeColor = context.resolveThemedColor(R.attr.colorProxySelectedStroke)

    val unselectedControl = context.resolveThemedColor(com.google.android.material.R.attr.colorOnSurface)
    val delayTimeoutColor = context.resolveThemedColor(R.attr.colorDelayTimeout)
    val selectedDelayTimeoutColor = ContextCompat.getColor(
        context,
        R.color.color_delay_timeout_selected,
    )
    val delayFastColor = context.resolveThemedColor(R.attr.colorDelayFast)
    val selectedDelayFastColor = ContextCompat.getColor(
        context,
        R.color.color_delay_fast_selected,
    )
    val delayMediumColor = context.resolveThemedColor(R.attr.colorDelayMedium)
    val selectedDelayMediumColor = ContextCompat.getColor(
        context,
        R.color.color_delay_medium_selected,
    )
    val delaySlowColor = context.resolveThemedColor(R.attr.colorDelaySlow)
    val selectedDelaySlowColor = ContextCompat.getColor(
        context,
        R.color.color_delay_slow_selected,
    )
    val cardStrokeColor = context.resolveThemedColor(R.attr.colorCardStroke)

    private val contentPadding2 = context.getPixels(R.dimen.proxy_content_padding).toFloat()
    private val contentPadding3 = context.getPixels(R.dimen.proxy_content_padding_grid3).toFloat()
    private val textMargin2 = context.getPixels(R.dimen.proxy_text_margin).toFloat()
    private val textMargin3 = context.getPixels(R.dimen.proxy_text_margin_grid3).toFloat()
    private val textSize2 = context.getPixels(R.dimen.proxy_text_size).toFloat()
    private val textSize3 = context.getPixels(R.dimen.proxy_text_size_grid3).toFloat()

    var unselectedBackground: Int = if (proxyLine == 1) Color.TRANSPARENT else colorSurface
        private set
    val layoutPadding = context.getPixels(R.dimen.proxy_layout_padding).toFloat()
    var contentPadding: Float = if (proxyLine == 2) contentPadding2 else contentPadding3
        private set
    var textMargin: Float = if (proxyLine == 2) textMargin2 else textMargin3
        private set
    var textSize: Float = if (proxyLine == 2) textSize2 else textSize3
        private set

    var proxyLine: Int = proxyLine
        set(value) {
            if (field == value) return
            field = value
            unselectedBackground = if (value == 1) Color.TRANSPARENT else colorSurface
            contentPadding = if (value == 2) contentPadding2 else contentPadding3
            textMargin = if (value == 2) textMargin2 else textMargin3
            textSize = if (value == 2) textSize2 else textSize3
        }

    val cardRadius = context.getPixels(R.dimen.proxy_card_radius).toFloat()
}