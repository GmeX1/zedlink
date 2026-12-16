package dev.zedlink.app

import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontStyle
import org.junit.Assert.*
import org.junit.Test

class PinnedTlsTest {
    @Test
    fun privateIpLiteralAcceptsLanAndHotspotAndRejectsPublic() {
        for (allowed in listOf("127.0.0.1", "10.250.184.24", "192.168.1.42", "172.16.0.5", "100.101.23.36", "169.254.1.2", "[fe80::1]", "::1")) {
            assertTrue("expected private: $allowed", PinnedTls.isPrivateIpLiteral(allowed))
        }
        for (denied in listOf("8.8.8.8", "1.1.1.1", "cachyos-pc.tail07c587.ts.net", "example.com", "")) {
            assertFalse("expected denied: $denied", PinnedTls.isPrivateIpLiteral(denied))
        }
    }

    @Test
    fun normalizePinValidates64Hex() {
        val valid = "A".repeat(64)
        assertEquals("a".repeat(64), PinnedTls.normalizePin("  $valid  "))
        assertNull(PinnedTls.normalizePin("short"))
        assertNull(PinnedTls.normalizePin("z".repeat(64)))
        assertNull(PinnedTls.normalizePin(null))
    }

    @Test
    fun relativeTimeFormatsExpectedUnits() {
        val now = 1_700_000_000_000L
        assertEquals("just now", formatRelativeTime(now - 10_000L, now))
        assertEquals("5m ago", formatRelativeTime(now - 5 * 60_000L, now))
        assertEquals("2h ago", formatRelativeTime(now - 2 * 3_600_000L, now))
        assertEquals("3d ago", formatRelativeTime(now - 3 * 86_400_000L, now))
        assertNull(formatRelativeTime(null, now))
    }

    @Test
    fun parsesMultilineToolCallHeaders() {
        val md = "**Tool Call: python3 - <<'PY'\nprint('hi')\n**\nStatus: Completed\n\nhi"
        val entry = NativeEntry.parse(md)
        assertEquals(EntryKind.TOOL, entry.kind)
        assertEquals("Completed", entry.toolStatus)
        assertTrue(entry.toolName.orEmpty().contains("python3"))
    }

    @Test
    fun markdownLinksCreateClickableWebAnnotationsAndIgnoreFileUrls() {
        val rendered = inlineMarkdown("Open [Firebase Console](https://console.firebase.google.com/) and [Settings](file:///tmp/a.kt).")
        assertEquals("Open Firebase Console and Settings.", rendered.text)
        val links = rendered.getLinkAnnotations(0, rendered.length)
        assertEquals(1, links.size)
        val url = (links[0].item as LinkAnnotation.Url).url
        assertEquals("https://console.firebase.google.com/", url)
        assertEquals("Firebase Console", rendered.text.substring(links[0].start, links[0].end))
    }

    @Test
    fun bareUrlsAreClickableAndSnakeCaseIsNotItalic() {
        val rendered = inlineMarkdown("Check https://example.com/a_b_c. and fcm_service_account.json")
        val links = rendered.getLinkAnnotations(0, rendered.length)
        assertEquals(1, links.size)
        assertEquals("https://example.com/a_b_c", (links[0].item as LinkAnnotation.Url).url)
        assertTrue("snake_case must not become italic", rendered.spanStyles.none { it.item.fontStyle == FontStyle.Italic })
    }
}
