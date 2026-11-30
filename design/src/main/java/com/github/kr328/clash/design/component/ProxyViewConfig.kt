package com.github.kr328.clash.design.component

import android.content.Context
import android.graphics.Color
import androidx.core.content.ContextCompat
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.util.getPixels
import com.github.kr328.clash.design.util.resolveThemedColor
import com.github.kr328.clash.design.util.resolveThemedResourceId

class ProxyViewConfig(val context: Context, var proxyLine: Int) {
    var showDetail: Boolean = true
    private val colorSurface = context.resolveThemedColor(com.google.android.material.R.attr.colorSurface)

    val clickableBackground =
        context.resolveThemedResourceId(android.R.attr.selectableItemBackground)

    val selectedControl = context.resolveThemedColor(com.google.android.material.R.attr.colorOnPrimary)
    val selectedBackground = context.resolveThemedColor(com.google.android.material.R.attr.colorPrimary)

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
    val unselectedBackground: Int
        get() = if (proxyLine == 1) Color.TRANSPARENT else colorSurface

    val layoutPadding = context.getPixels(R.dimen.proxy_layout_padding).toFloat()
    val contentPadding
        get() = if (proxyLine==2) context.getPixels(R.dimen.proxy_content_padding).toFloat() else context.getPixels(R.dimen.proxy_content_padding_grid3).toFloat()
    val textMargin
        get() = if (proxyLine==2) context.getPixels(R.dimen.proxy_text_margin).toFloat() else context.getPixels(R.dimen.proxy_text_margin_grid3).toFloat()
    val textSize
        get() = if (proxyLine==2) context.getPixels(R.dimen.proxy_text_size).toFloat() else context.getPixels(R.dimen.proxy_text_size_grid3).toFloat()

    val cardRadius = context.getPixels(R.dimen.proxy_card_radius).toFloat()
}