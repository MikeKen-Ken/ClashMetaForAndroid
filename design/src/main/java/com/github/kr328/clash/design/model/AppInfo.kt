package com.github.kr328.clash.design.model

import android.graphics.drawable.Drawable

data class AppInfo(
    val packageName: String,
    val label: String,
    val icon: Drawable? = null,
    val installTime: Long,
    val updateDate: Long,
)