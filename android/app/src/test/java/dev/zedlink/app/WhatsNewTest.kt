package dev.zedlink.app

import org.junit.Assert.*
import org.junit.Test

class WhatsNewTest {
    @Test fun doesNotShowOnFreshInstall() {
        assertFalse(WhatsNew.shouldShowForState(lastSeenCode = 0, hasExistingUserData = false, latestReleaseCode = 41))
    }

    @Test fun showsWhenUpgradingFromPreTrackerVersionWithExistingData() {
        assertTrue(WhatsNew.shouldShowForState(lastSeenCode = 0, hasExistingUserData = true, latestReleaseCode = 41))
    }

    @Test fun showsWhenVersionCodeIncreasesAndHidesAfterSeen() {
        assertTrue(WhatsNew.shouldShowForState(lastSeenCode = 40, hasExistingUserData = true, latestReleaseCode = 41))
        assertFalse(WhatsNew.shouldShowForState(lastSeenCode = 41, hasExistingUserData = true, latestReleaseCode = 41))
        assertFalse(WhatsNew.shouldShowForState(lastSeenCode = 42, hasExistingUserData = true, latestReleaseCode = 41))
    }

    @Test fun supportsExpectedImageExtensionsAndDurationFormatting() {
        assertTrue(supportsImagePath("screenshots/frame.PNG"))
        assertTrue(supportsImagePath("photo.jpeg"))
        assertTrue(supportsImagePath("banner.webp"))
        assertFalse(supportsImagePath("vector.svg"))
        assertFalse(supportsImagePath("README.md"))
        assertEquals("0s", formatElapsedDuration(500L))
        assertEquals("42s", formatElapsedDuration(42_900L))
        assertEquals("2m 5s", formatElapsedDuration(125_000L))
        assertEquals("1h 1m", formatElapsedDuration(3_665_000L))
        assertNull(formatElapsedDuration(-1L))
        assertNull(formatElapsedDuration(null))
    }

    @Test fun catalogStartsWithLatestRelease() {
        assertTrue(WhatsNew.releases.isNotEmpty())
        assertEquals(41, WhatsNew.releases.first().versionCode)
        assertTrue(WhatsNew.releases.first().items.isNotEmpty())
        val codes = WhatsNew.releases.map { it.versionCode }
        assertEquals(codes.sortedDescending(), codes)
    }
}
