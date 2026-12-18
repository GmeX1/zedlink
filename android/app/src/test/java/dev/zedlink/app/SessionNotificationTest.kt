package dev.zedlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionNotificationTest {
    @Test fun formatsPushNotificationWithSessionTitle() {
        assertEquals(
            "Session completed" to "Fix Android notifications",
            SessionTitleCache.formatPushNotification(
                "ZedLink",
                "A Zed Agent session completed.",
                "Fix Android notifications",
            ),
        )
        assertEquals(
            "Approval needed" to "Deploy Cloudflare relay",
            SessionTitleCache.formatPushNotification(
                "ZedLink",
                "A Zed Agent session needs your approval.",
                "Deploy Cloudflare relay",
            ),
        )
        assertEquals(
            "Input needed" to "Setup Windows build",
            SessionTitleCache.formatPushNotification(
                "ZedLink",
                "A Zed Agent session needs your input.",
                "Setup Windows build",
            ),
        )
        assertEquals(
            "Session failed" to "Debug probe socket",
            SessionTitleCache.formatPushNotification(
                "ZedLink",
                "A Zed Agent session failed.",
                "Debug probe socket",
            ),
        )
    }

    @Test fun fallsBackCleanlyWhenSessionTitleMissingOrTestPush() {
        assertEquals(
            "ZedLink" to "A Zed Agent session completed.",
            SessionTitleCache.formatPushNotification(
                "ZedLink",
                "A Zed Agent session completed.",
                null,
            ),
        )
        assertEquals(
            "ZedLink" to "Native push is ready for this device.",
            SessionTitleCache.formatPushNotification(
                "ZedLink",
                "Native push is ready for this device.",
                "Ignored Title",
            ),
        )
    }

    @Test fun formatsLocalNotificationsAndSanitizesTitles() {
        assertEquals(
            "Session completed" to "Refactor gateway",
            SessionTitleCache.formatLocalNotification(
                "Session completed",
                "Fallback text",
                "  Refactor\n\tgateway  ",
            ),
        )
        assertEquals(
            "ZedLink · Session completed" to "Fallback text",
            SessionTitleCache.formatLocalNotification(
                "Session completed",
                "Fallback text",
                "   ",
            ),
        )
        assertNull(SessionTitleCache.sanitizeTitle("  \n\t "))
        assertTrue(SessionTitleCache.isGenericTitle("Untitled Agent thread"))
        assertTrue(SessionTitleCache.isGenericTitle("New Thread"))
        assertFalse(SessionTitleCache.isGenericTitle("Fix login flow"))
    }
}
