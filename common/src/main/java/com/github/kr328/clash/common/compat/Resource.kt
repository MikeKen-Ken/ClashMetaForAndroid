@file:Suppress("DEPRECATION")

package com.github.kr328.clash.common.compat

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.*

val Configuration.preferredLocale: Locale
    get() {
        return if (Build.VERSION.SDK_INT >= 24) {
            locales[0]
        } else {
            locale
        }
    }

fun Configuration.applySimplifiedChinese() {
    Locale.setDefault(Locale.SIMPLIFIED_CHINESE)
    if (Build.VERSION.SDK_INT >= 24) {
        setLocales(LocaleList(Locale.SIMPLIFIED_CHINESE))
    } else {
        setLocale(Locale.SIMPLIFIED_CHINESE)
    }
}

fun Context.wrapSimplifiedChinese(): Context {
    val config = Configuration(resources.configuration)
    config.applySimplifiedChinese()
    return createConfigurationContext(config)
}
