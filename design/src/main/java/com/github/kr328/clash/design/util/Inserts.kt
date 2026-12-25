package com.github.kr328.clash.design.util

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.github.kr328.clash.design.ui.Insets

fun View.setOnInsertsChangedListener(
    adaptLandscape: Boolean = true,
    includeIme: Boolean = true,
    listener: (Insets) -> Unit,
) {
    setOnApplyWindowInsetsListener { v, ins ->
        val compat = WindowInsetsCompat.toWindowInsetsCompat(ins, v)
        val bars = compat.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
        val imeBottom = if (includeIme) {
            compat.getInsets(WindowInsetsCompat.Type.ime()).bottom
        } else {
            0
        }
        val bottom = maxOf(bars.bottom, imeBottom)

        val rInsets = if (ViewCompat.getLayoutDirection(v) == ViewCompat.LAYOUT_DIRECTION_LTR) {
            Insets(
                bars.left,
                bars.top,
                bars.right,
                bottom,
            )
        } else {
            Insets(
                bars.right,
                bars.top,
                bars.left,
                bottom,
            )
        }

        listener(if (adaptLandscape) rInsets.landscape(v.context) else rInsets)

        compat.toWindowInsets()!!
    }

    requestApplyInsets()
}
