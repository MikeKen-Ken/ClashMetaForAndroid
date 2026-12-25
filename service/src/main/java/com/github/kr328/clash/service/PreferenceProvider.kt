package com.github.kr328.clash.service

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.github.kr328.clash.common.compat.currentProcessName
import com.github.kr328.clash.common.constants.Authorities
import rikka.preference.MultiProcessPreference
import rikka.preference.PreferenceProvider

class PreferenceProvider : PreferenceProvider() {
    override fun onCreatePreference(context: Context): SharedPreferences {
        return context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
    }

    companion object {
        private const val FILE_NAME = "service"

        fun createSharedPreferencesFromContext(context: Context): SharedPreferences {
            val isBackgroundProcess =
                (context.applicationContext as? Application)?.currentProcessName?.endsWith(":background") == true
            return if (
                context is BaseService ||
                context is TunService ||
                isBackgroundProcess
            ) {
                context.getSharedPreferences(
                    FILE_NAME,
                    Context.MODE_PRIVATE
                )
            } else {
                MultiProcessPreference(
                    context,
                    Authorities.SETTINGS_PROVIDER
                )
            }
        }
    }
}