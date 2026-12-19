package com.github.kr328.clash.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdatePolicyTest {
    @Test
    fun `disabled auto check never runs`() {
        assertFalse(
            AppUpdatePolicy.shouldRunAutoCheck(
                enabled = false,
                lastSuccessAtMs = 0L,
                lastFailureAtMs = 0L,
                nowMs = 1_000_000L,
            ),
        )
    }

    @Test
    fun `runs on first launch and respects 6h cooldown`() {
        val t0 = 10_000_000L
        assertTrue(
            AppUpdatePolicy.shouldRunAutoCheck(
                enabled = true,
                lastSuccessAtMs = 0L,
                lastFailureAtMs = 0L,
                nowMs = t0,
            ),
        )
        assertFalse(
            AppUpdatePolicy.shouldRunAutoCheck(
                enabled = true,
                lastSuccessAtMs = t0,
                lastFailureAtMs = 0L,
                nowMs = t0 + AppUpdatePolicy.AUTO_CHECK_COOLDOWN_MS - 1L,
            ),
        )
        assertTrue(
            AppUpdatePolicy.shouldRunAutoCheck(
                enabled = true,
                lastSuccessAtMs = t0,
                lastFailureAtMs = 0L,
                nowMs = t0 + AppUpdatePolicy.AUTO_CHECK_COOLDOWN_MS,
            ),
        )
    }

    @Test
    fun `respects failure backoff and clock rollback`() {
        val t0 = 10_000_000L
        assertFalse(
            AppUpdatePolicy.shouldRunAutoCheck(
                enabled = true,
                lastSuccessAtMs = 0L,
                lastFailureAtMs = t0,
                nowMs = t0 + AppUpdatePolicy.AUTO_CHECK_FAILURE_BACKOFF_MS - 1L,
            ),
        )
        assertTrue(
            AppUpdatePolicy.shouldRunAutoCheck(
                enabled = true,
                lastSuccessAtMs = 0L,
                lastFailureAtMs = t0,
                nowMs = t0 + AppUpdatePolicy.AUTO_CHECK_FAILURE_BACKOFF_MS,
            ),
        )
        // Clock rollback relative to lastSuccessAtMs allows re-check
        assertTrue(
            AppUpdatePolicy.shouldRunAutoCheck(
                enabled = true,
                lastSuccessAtMs = t0 + 10_000L,
                lastFailureAtMs = 0L,
                nowMs = t0,
            ),
        )
    }

    @Test
    fun `ignored and session prompt rules suppress duplicate dialogs`() {
        val key = AppUpdatePolicy.versionKey(211065L, "2.11.23.42.Alpha")
        assertTrue(AppUpdatePolicy.isIgnored(key, 211065L, "2.11.23.42.Alpha"))
        assertFalse(AppUpdatePolicy.isIgnored(key, 211066L, "2.11.23.43.Alpha"))

        assertFalse(
            AppUpdatePolicy.shouldShowAutoPrompt(
                ignoredKey = key,
                promptedInSessionKey = null,
                versionCode = 211065L,
                versionName = "2.11.23.42.Alpha",
            ),
        )
        assertFalse(
            AppUpdatePolicy.shouldShowAutoPrompt(
                ignoredKey = "",
                promptedInSessionKey = key,
                versionCode = 211065L,
                versionName = "2.11.23.42.Alpha",
            ),
        )
        assertTrue(
            AppUpdatePolicy.shouldShowAutoPrompt(
                ignoredKey = key,
                promptedInSessionKey = key,
                versionCode = 211066L,
                versionName = "2.11.23.43.Alpha",
            ),
        )
    }

    @Test
    fun `parses 3-part and 4-part CI apk filenames`() {
        val threePart = AppUpdateChecker.parseVersionFromFileName("cmfa-2.11.23-alpha-arm64-v8a-release.apk")
        assertEquals("2.11.23.Alpha", threePart.versionName)
        assertEquals(211023L, threePart.versionCode)

        val fourPart = AppUpdateChecker.parseVersionFromFileName("cmfa-2.11.23.42-alpha-arm64-v8a-release.apk")
        assertEquals("2.11.23.42.Alpha", fourPart.versionName)
        assertEquals(211065L, fourPart.versionCode)
    }

    @Test
    fun `auto prefetch requires unmetered network, enabled switches, and non-ignored version`() {
        val ignored = AppUpdatePolicy.versionKey(211065L, "2.11.23.42.Alpha")
        assertTrue(
            AppUpdatePolicy.shouldAutoPrefetch(
                autoCheckEnabled = true,
                autoDownloadEnabled = true,
                isMeteredNetwork = false,
                ignoredKey = ignored,
                remoteVersionCode = 211066L,
                remoteVersionName = "2.11.23.43.Alpha",
            ),
        )
        assertFalse(
            AppUpdatePolicy.shouldAutoPrefetch(
                autoCheckEnabled = true,
                autoDownloadEnabled = true,
                isMeteredNetwork = true,
                ignoredKey = "",
                remoteVersionCode = 211066L,
                remoteVersionName = "2.11.23.43.Alpha",
            ),
        )
        assertFalse(
            AppUpdatePolicy.shouldAutoPrefetch(
                autoCheckEnabled = true,
                autoDownloadEnabled = false,
                isMeteredNetwork = false,
                ignoredKey = "",
                remoteVersionCode = 211066L,
                remoteVersionName = "2.11.23.43.Alpha",
            ),
        )
        assertFalse(
            AppUpdatePolicy.shouldAutoPrefetch(
                autoCheckEnabled = true,
                autoDownloadEnabled = true,
                isMeteredNetwork = false,
                ignoredKey = ignored,
                remoteVersionCode = 211065L,
                remoteVersionName = "2.11.23.42.Alpha",
            ),
        )
    }

    @Test
    fun `staged apk freshness and remote matching handle versionCode and rebuild timestamps`() {
        assertTrue(
            AppUpdatePolicy.isStagedApkNewerThanInstalled(
                stagedVersionCode = 211066L,
                stagedUpdatedAtMs = 1_000L,
                installedVersionCode = 211065L,
                installedUpdatedAtMs = 999_999L,
            ),
        )
        assertFalse(
            AppUpdatePolicy.isStagedApkNewerThanInstalled(
                stagedVersionCode = 211065L,
                stagedUpdatedAtMs = 100_000L,
                installedVersionCode = 211065L,
                installedUpdatedAtMs = 90_000L,
            ),
        )
        assertTrue(
            AppUpdatePolicy.isStagedApkNewerThanInstalled(
                stagedVersionCode = 211065L,
                stagedUpdatedAtMs = 200_000L,
                installedVersionCode = 211065L,
                installedUpdatedAtMs = 90_000L,
            ),
        )
        assertTrue(
            AppUpdatePolicy.doesStagedApkMatchRemote(
                stagedVersionCode = 211066L,
                stagedVersionName = "2.11.23.43.Alpha",
                stagedUpdatedAtMs = 200_000L,
                remoteVersionCode = 211066L,
                remoteVersionName = "2.11.23.43.Alpha",
                remoteUpdatedAtMs = 150_000L,
            ),
        )
        assertFalse(
            AppUpdatePolicy.doesStagedApkMatchRemote(
                stagedVersionCode = 211066L,
                stagedVersionName = "2.11.23.43.Alpha",
                stagedUpdatedAtMs = 100_000L,
                remoteVersionCode = 211066L,
                remoteVersionName = "2.11.23.43.Alpha",
                remoteUpdatedAtMs = 150_000L,
            ),
        )
    }
}
