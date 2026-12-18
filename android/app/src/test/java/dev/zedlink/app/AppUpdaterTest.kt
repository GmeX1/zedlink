package dev.zedlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {
    @Test fun comparesSemanticVersionsNumerically() {
        assertTrue(AppUpdater.isNewerVersion("0.3.10", "0.3.9"))
        assertTrue(AppUpdater.isNewerVersion("0.4.0", "0.3.9-fcm"))
        assertTrue(AppUpdater.isNewerVersion("1.0.0", "0.9.9"))
        assertFalse(AppUpdater.isNewerVersion("0.3.9", "0.3.9-fcm"))
        assertFalse(AppUpdater.isNewerVersion("0.3.8", "0.3.9-foss"))
    }

    @Test fun selectsMatchingFlavorApkAndChecksumsFromReleaseAssets() {
        val assets = listOf(
            AppUpdater.ReleaseAsset(
                name = "SHA256SUMS",
                downloadUrl = "https://github.com/GmeX1/zedlink/releases/download/v1.32.0-zedlink.4/SHA256SUMS",
                size = 512L,
            ),
            AppUpdater.ReleaseAsset(
                name = "zedlink-android-0.4.0-fcm.apk",
                downloadUrl = "https://github.com/GmeX1/zedlink/releases/download/v1.32.0-zedlink.4/zedlink-android-0.4.0-fcm.apk",
                size = 3_200_000L,
            ),
            AppUpdater.ReleaseAsset(
                name = "zedlink-android-0.4.0-foss.apk",
                downloadUrl = "https://github.com/GmeX1/zedlink/releases/download/v1.32.0-zedlink.4/zedlink-android-0.4.0-foss.apk",
                size = 2_900_000L,
            ),
        )

        val fcmUpdate = AppUpdater.selectBestUpdate(
            releaseTag = "v1.32.0-zedlink.4",
            htmlUrl = "https://github.com/GmeX1/zedlink/releases/tag/v1.32.0-zedlink.4",
            draft = false,
            notes = "Bugfixes and auto-updater",
            assets = assets,
            flavor = "fcm",
            currentVersion = "0.3.9",
        )
        assertNotNull(fcmUpdate)
        assertEquals("0.4.0", fcmUpdate!!.version)
        assertEquals("zedlink-android-0.4.0-fcm.apk", fcmUpdate.assetName)
        assertNotNull(fcmUpdate.sha256SumsUrl)

        val fossUpdate = AppUpdater.selectBestUpdate(
            releaseTag = "v1.32.0-zedlink.4",
            htmlUrl = "https://github.com/GmeX1/zedlink/releases/tag/v1.32.0-zedlink.4",
            draft = false,
            notes = "Bugfixes and auto-updater",
            assets = assets,
            flavor = "foss",
            currentVersion = "0.3.9",
        )
        assertNotNull(fossUpdate)
        assertEquals("zedlink-android-0.4.0-foss.apk", fossUpdate!!.assetName)

        // Already on 0.4.0 -> returns null
        assertNull(
            AppUpdater.selectBestUpdate(
                releaseTag = "v1.32.0-zedlink.4",
                htmlUrl = null,
                draft = false,
                notes = "",
                assets = assets,
                flavor = "fcm",
                currentVersion = "0.4.0",
            ),
        )
        // Draft release -> returns null
        assertNull(
            AppUpdater.selectBestUpdate(
                releaseTag = "v1.32.0-zedlink.4",
                htmlUrl = null,
                draft = true,
                notes = "",
                assets = assets,
                flavor = "fcm",
                currentVersion = "0.3.9",
            ),
        )
    }

    @Test fun rejectsUntrustedDownloadUrlsAndParsesSha256Sums() {
        assertTrue(AppUpdater.isTrustedDownloadUrl("https://github.com/GmeX1/zedlink/releases/download/v1/app.apk"))
        assertTrue(AppUpdater.isTrustedDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset/123"))
        assertTrue(AppUpdater.isTrustedDownloadUrl("https://release-assets.githubusercontent.com/github-production-release-asset/123"))
        assertTrue(AppUpdater.isTrustedDownloadUrl("https://github-releases.githubusercontent.com/github-production-release-asset/123"))
        assertFalse(AppUpdater.isTrustedDownloadUrl("http://github.com/GmeX1/zedlink/releases/download/v1/app.apk"))
        assertFalse(AppUpdater.isTrustedDownloadUrl("https://evil.example/app.apk"))
        assertFalse(AppUpdater.isTrustedDownloadUrl("https://github.com/other/repo/releases/download/v1/app.apk"))

        val validHash = "a".repeat(64)
        val sums = """
            $validHash  zedlink-android-0.4.0-fcm.apk
            ${"b".repeat(64)}  zedlink-android-0.4.0-foss.apk
        """.trimIndent()
        assertEquals(validHash, AppUpdater.parseExpectedSha256(sums, "zedlink-android-0.4.0-fcm.apk"))
        assertNull(AppUpdater.parseExpectedSha256(sums, "missing.apk"))
    }

    @Test fun computesScheduledIntervalCooldownAndLegacyMigration() {
        assertEquals(UpdateCheckMode.ON_OPEN, UpdateCheckMode.fromKey(null))
        assertEquals(UpdateCheckMode.SCHEDULED, UpdateCheckMode.fromKey("daily"))
        assertEquals(UpdateCheckMode.SCHEDULED, UpdateCheckMode.fromKey("scheduled"))
        assertEquals(UpdateCheckMode.MANUAL, UpdateCheckMode.fromKey("manual"))

        assertEquals(5 * 60 * 1000L, AppUpdater.cooldownMs(UpdateCheckMode.ON_OPEN, 24))
        assertEquals(6 * 3_600_000L, AppUpdater.cooldownMs(UpdateCheckMode.SCHEDULED, 6))
        assertEquals(72 * 3_600_000L, AppUpdater.cooldownMs(UpdateCheckMode.SCHEDULED, 72))
        assertEquals(1 * 3_600_000L, AppUpdater.cooldownMs(UpdateCheckMode.SCHEDULED, 0))
        assertEquals(720 * 3_600_000L, AppUpdater.cooldownMs(UpdateCheckMode.SCHEDULED, 999))
        assertNull(AppUpdater.cooldownMs(UpdateCheckMode.MANUAL, 24))

        assertEquals("6h", AppUpdater.formatInterval(6))
        assertEquals("24h", AppUpdater.formatInterval(24))
        assertEquals("3d", AppUpdater.formatInterval(72))
        assertEquals("7d", AppUpdater.formatInterval(168))
    }
}
