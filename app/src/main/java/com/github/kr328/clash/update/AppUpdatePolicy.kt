package com.github.kr328.clash.update

/**
 * Pure scheduling and suppression rules for background app update checks.
 */
internal object AppUpdatePolicy {
    const val AUTO_CHECK_COOLDOWN_MS = 6L * 60 * 60 * 1000
    const val AUTO_CHECK_FAILURE_BACKOFF_MS = 15L * 60 * 1000
    const val AUTO_CHECK_STARTUP_DELAY_MS = 3_000L

    fun shouldRunAutoCheck(
        enabled: Boolean,
        lastSuccessAtMs: Long,
        lastFailureAtMs: Long,
        nowMs: Long,
        cooldownMs: Long = AUTO_CHECK_COOLDOWN_MS,
        failureBackoffMs: Long = AUTO_CHECK_FAILURE_BACKOFF_MS,
    ): Boolean {
        if (!enabled) return false
        if (lastFailureAtMs > 0L && nowMs >= lastFailureAtMs && nowMs - lastFailureAtMs < failureBackoffMs) {
            return false
        }
        return lastSuccessAtMs <= 0L || nowMs < lastSuccessAtMs || nowMs - lastSuccessAtMs >= cooldownMs
    }

    fun versionKey(versionCode: Long, versionName: String): String {
        return "$versionCode:$versionName"
    }

    fun isIgnored(ignoredKey: String, versionCode: Long, versionName: String): Boolean {
        if (ignoredKey.isBlank()) return false
        return ignoredKey == versionKey(versionCode, versionName)
    }

    fun shouldShowAutoPrompt(
        ignoredKey: String,
        promptedInSessionKey: String?,
        versionCode: Long,
        versionName: String,
    ): Boolean {
        val key = versionKey(versionCode, versionName)
        if (ignoredKey == key) return false
        return promptedInSessionKey != key
    }
}
