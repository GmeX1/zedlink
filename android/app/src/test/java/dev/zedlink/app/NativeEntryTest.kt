package dev.zedlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeEntryTest {
    @Test fun gatewayIdentityIsIndependentOfRouteAddress() {
        val oldRoute = ConnectionProfile("Zed", "https://old.example", "gateway-1")
        val newRoute = ConnectionProfile("Zed", "https://new.example", "gateway-1")
        assertEquals(oldRoute.gatewayId, newRoute.gatewayId)
        assertTrue(oldRoute.endpoint != newRoute.endpoint)
    }

    @Test fun separatesReasoningFromAssistantAnswer() {
        val entry = NativeEntry.parse("## Assistant\n\n<thinking>\nInspecting\n</thinking>\n\nReady.")
        assertEquals(EntryKind.ASSISTANT, entry.kind)
        assertEquals(listOf("Inspecting"), entry.reasoning)
        assertEquals("Ready.", entry.body)
    }

    @Test fun keepsUnfinishedReasoningVisibleWithoutFakeBody() {
        val entry = NativeEntry.parse("## Assistant\n\n<thinking>\nStill working")
        assertEquals(listOf("Still working"), entry.reasoning)
        assertTrue(entry.body.isEmpty())
    }

    @Test fun toolOutputCannotSupplyAMissingStatus() {
        val entry = NativeEntry.parse("**Tool Call: Read**\n\nStatus: Completed")
        assertEquals(null, entry.toolStatus)
        assertTrue(entry.body.contains("Status: Completed"))
    }

    @Test fun readsToolMetadata() {
        val entry = NativeEntry.parse("**Tool Call: Run tests**\nStatus: InProgress\n\nTerminal:\n```\ncargo test\n```")
        assertEquals(EntryKind.TOOL, entry.kind)
        assertEquals("Run tests", entry.toolName)
        assertEquals("InProgress", entry.toolStatus)
        assertEquals("Run tests", entry.toolCommand)
        assertEquals("Terminal:\n```\ncargo test\n```", entry.toolDetails)
    }

    @Test fun preservesMultilineToolCommandAndExtractsCompactTitle() {
        val script = "python3 - <<'EOF'\n# **Heading**\n\nx = 2**10\nprint(x)\nEOF"
        val entry = NativeEntry.parse("**Tool Call: $script**\nStatus: Completed\n\n```\n1024\n```")
        assertEquals(EntryKind.TOOL, entry.kind)
        assertEquals("Completed", entry.toolStatus)
        assertEquals("python3 - <<'EOF' # **Heading** x = 2**10 print(x) EOF", entry.toolName)
        assertEquals(script, entry.toolCommand)
        assertEquals("```\n1024\n```", entry.toolDetails)

        val noStatusMultiline = NativeEntry.parse("**Tool Call: line1\nline2**")
        assertEquals(EntryKind.TOOL, noStatusMultiline.kind)
        assertEquals("line1\nline2", noStatusMultiline.toolCommand)
        assertEquals("line1 line2", noStatusMultiline.toolName)
        assertEquals(null, noStatusMultiline.toolStatus)
        assertEquals(null, noStatusMultiline.toolDetails)
    }

    @Test fun formatsContextUsageAndThresholds() {
        val normal = ContextUsage(usedTokens = 142_300L, maxTokens = 1_000_000L, inputTokens = 120_000L, outputTokens = 22_300L)
        assertTrue(normal.valid)
        assertEquals(14, normal.percent)
        assertTrue(!normal.isWarning && !normal.isExceeded)
        assertEquals("142.3k", formatTokenCount(normal.usedTokens))
        assertEquals("1M", formatTokenCount(normal.maxTokens))
        assertEquals("1M", formatTokenCount(999_980L))
        assertEquals("850", formatTokenCount(850L))
        assertEquals("12k", formatTokenCount(12_000L))
        assertEquals("1.2M", formatTokenCount(1_200_000L))

        val invalid = ContextUsage(usedTokens = 0L, maxTokens = 0L)
        assertTrue(!invalid.valid && !invalid.isWarning && !invalid.isExceeded)

        val warning = ContextUsage(usedTokens = 860_000L, maxTokens = 1_000_000L)
        assertTrue(warning.isWarning && !warning.isExceeded)

        val exceeded = ContextUsage(usedTokens = 1_000_000L, maxTokens = 1_000_000L)
        assertTrue(exceeded.isWarning && exceeded.isExceeded)
        assertEquals(0L, exceeded.remainingTokens)

        val fromSettings = ContextUsage.fromSettings(
            NativeThreadSettings(modelId = "m", providerId = "p", models = emptyList(), usedTokens = 50_000, maxTokens = 200_000)
        )
        assertEquals(25, fromSettings?.percent)
    }

    @Test fun collapsesLongCodeAndApprovalInputsCleanly() {
        val shortText = (1..5).joinToString("\n") { "line $it" }
        val shortPreview = CollapsibleTextPolicy.preview(
            shortText,
            CollapsibleTextPolicy.CODE_BLOCK_COLLAPSE_MIN_LINES,
            CollapsibleTextPolicy.CODE_BLOCK_PREVIEW_LINES,
            CollapsibleTextPolicy.CODE_BLOCK_COLLAPSE_MIN_CHARS,
            CollapsibleTextPolicy.CODE_BLOCK_PREVIEW_CHARS,
        )
        assertTrue(!shortPreview.truncated)
        assertEquals(shortText, shortPreview.text)

        val longLines = (1..25).joinToString("\n") { "echo step $it" }
        val longPreview = CollapsibleTextPolicy.preview(
            longLines,
            CollapsibleTextPolicy.CODE_BLOCK_COLLAPSE_MIN_LINES,
            CollapsibleTextPolicy.CODE_BLOCK_PREVIEW_LINES,
            CollapsibleTextPolicy.CODE_BLOCK_COLLAPSE_MIN_CHARS,
            CollapsibleTextPolicy.CODE_BLOCK_PREVIEW_CHARS,
        )
        assertTrue(longPreview.truncated)
        assertEquals(25, longPreview.totalLines)
        assertEquals(17, longPreview.hiddenLines)
        assertEquals(8, longPreview.text.lines().size)

        val longSingleLine = "a".repeat(600)
        val approvalPreview = CollapsibleTextPolicy.preview(
            longSingleLine,
            CollapsibleTextPolicy.APPROVAL_INPUT_COLLAPSE_MIN_LINES,
            CollapsibleTextPolicy.APPROVAL_INPUT_PREVIEW_LINES,
            CollapsibleTextPolicy.APPROVAL_INPUT_COLLAPSE_MIN_CHARS,
            CollapsibleTextPolicy.APPROVAL_INPUT_PREVIEW_CHARS,
        )
        assertTrue(approvalPreview.truncated)
        assertTrue(approvalPreview.text.endsWith("…"))
        assertTrue(approvalPreview.text.length <= CollapsibleTextPolicy.APPROVAL_INPUT_PREVIEW_CHARS + 1)
    }
}
