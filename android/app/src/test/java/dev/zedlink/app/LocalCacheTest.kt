package dev.zedlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalCacheTest {
    @Test fun prunesExpiredAndOldestFilesByBudget() {
        val now = 10_000_000L
        val maxAge = 1_000_000L
        val files = listOf(
            CacheFileEntry("expired", 100L, now - maxAge - 1L),
            CacheFileEntry("old", 400L, now - 500_000L),
            CacheFileEntry("mid", 400L, now - 200_000L),
            CacheFileEntry("new", 400L, now - 50_000L),
        )
        // After dropping "expired", remaining total is 1200 > 900 bytes, so "old" must also be pruned.
        val victims = LocalCachePolicy.pruneFilesByBudget(
            files = files,
            maxFiles = 10,
            maxBytes = 900L,
            maxAgeMs = maxAge,
            nowMs = now,
        )
        assertEquals(listOf("expired", "old"), victims)

        // Enforces maxFiles count even when bytes are under budget.
        val byCount = LocalCachePolicy.pruneFilesByBudget(
            files = files.drop(1),
            maxFiles = 2,
            maxBytes = 10_000L,
            maxAgeMs = maxAge,
            nowMs = now,
        )
        assertEquals(listOf("old"), byCount)
    }

    @Test fun validatesSnapshotFreshnessAgainstThreadList() {
        val snapshot = ThreadSnapshot(
            threadId = "t1",
            title = "Refactor cache",
            status = "Idle",
            currentTurnId = null,
            instanceId = "inst-1",
            epoch = "ep-1",
            lastSequence = 42,
            entries = listOf("## User\n\nHi"),
            entryStartIndex = 0,
            totalEntries = 1,
            hasOlderEntries = false,
            activityEntries = emptyList(),
            truncated = false,
            activityTruncated = false,
            approvals = emptyList(),
            rewindPoints = emptyList(),
            subagents = emptyList(),
        )
        val thread = NativeThread(
            id = "t1",
            title = "Refactor cache",
            status = "Idle",
            currentTurnId = null,
            lastSequence = 42,
        )
        assertTrue(LocalCachePolicy.isSnapshotFreshForThread(snapshot, "inst-1", "ep-1", thread))
        assertFalse(LocalCachePolicy.isSnapshotFreshForThread(snapshot, "inst-2", "ep-1", thread))
        assertFalse(LocalCachePolicy.isSnapshotFreshForThread(snapshot, "inst-1", "ep-2", thread))
        assertFalse(LocalCachePolicy.isSnapshotFreshForThread(snapshot, "inst-1", "ep-1", thread.copy(lastSequence = 43)))
        assertFalse(LocalCachePolicy.isSnapshotFreshForThread(snapshot, "inst-1", "ep-1", thread.copy(lastSequence = null)))
        assertFalse(LocalCachePolicy.isSnapshotFreshForThread(snapshot, "inst-1", "ep-1", thread.copy(status = "Generating")))
        assertFalse(LocalCachePolicy.isSnapshotFreshForThread(snapshot.copy(status = "Generating"), "inst-1", "ep-1", thread.copy(status = "Generating")))
        assertFalse(LocalCachePolicy.isSnapshotFreshForThread(snapshot, "inst-1", "ep-1", thread.copy(title = "Renamed")))
        assertFalse(LocalCachePolicy.isSnapshotFreshForThread(snapshot, "inst-1", "ep-1", thread.copy(approvalCount = 1)))
        assertFalse(LocalCachePolicy.isSnapshotFreshForThread(snapshot, "inst-1", "ep-1", thread.copy(inputCount = 1)))
        val pendingApproval = NativeApproval("a1", 1, "Bash", "Run", null, false, null, "permission_grant", emptyList())
        assertFalse(LocalCachePolicy.isSnapshotFreshForThread(snapshot.copy(approvals = listOf(pendingApproval)), "inst-1", "ep-1", thread))
        val activeChild = NativeSubagent("c1", "Helper", "running", 1, emptyList())
        assertFalse(LocalCachePolicy.isSnapshotFreshForThread(snapshot.copy(subagents = listOf(activeChild)), "inst-1", "ep-1", thread))
        val idleChild = NativeSubagent("c2", "Helper", "completed", null, emptyList())
        assertTrue(LocalCachePolicy.isSnapshotFreshForThread(snapshot.copy(subagents = listOf(idleChild)), "inst-1", "ep-1", thread))
    }

    @Test fun formatsSizesAndHashesDeterministically() {
        assertEquals("Empty", LocalCachePolicy.formatBytes(0L))
        assertEquals("512 B", LocalCachePolicy.formatBytes(512L))
        assertEquals("41 KB", LocalCachePolicy.formatBytes(42_000L))
        assertEquals("3.3 MB", LocalCachePolicy.formatBytes(3_500_000L))
        assertEquals(24, LocalCachePolicy.stableHash("gateway-1").length)
        assertEquals(LocalCachePolicy.stableHash("gateway-1"), LocalCachePolicy.stableHash("gateway-1"))
        assertNotEquals(LocalCachePolicy.stableHash("gateway-1"), LocalCachePolicy.stableHash("gateway-2"))
    }

    @Test fun cachesParsedMarkdownAndHandlesLargeInput() {
        MarkdownDocument.clearCache()
        val sample = "## Title\n\nHello **world** with `code`."
        val first = MarkdownDocument.parse(sample)
        val second = MarkdownDocument.parse(sample)
        assertSame(first, second)
        try {
            (first as MutableList<MarkdownBlock>).add(MarkdownBlock.Rule)
            org.junit.Assert.fail("Expected unmodifiable list")
        } catch (_: UnsupportedOperationException) {
            // expected
        }

        val large = "paragraph line\n\n".repeat(4500)
        assertTrue(large.length > 65_536)
        val parsedLarge = MarkdownDocument.parse(large)
        assertTrue(parsedLarge.isNotEmpty())

        MarkdownDocument.clearCache()
        assertEquals(0, MarkdownDocument.cachedEntryCount())
    }

    @Test fun boundsParseCachesByCharBudgetAndClearsNativeEntries() {
        MarkdownDocument.clearCache()
        val chunk = "x".repeat(60_000)
        repeat(15) { i ->
            MarkdownDocument.parse("$i\n$chunk")
        }
        assertTrue(MarkdownDocument.cachedEntryCount() <= 9)
        MarkdownDocument.clearCache()
        assertEquals(0, MarkdownDocument.cachedEntryCount())

        NativeEntry.clearCache()
        val entryText = "## Assistant\n\n" + "y".repeat(60_000)
        repeat(15) { i ->
            NativeEntry.parse("$entryText$i", "Agent")
        }
        assertTrue(NativeEntry.cachedEntryCount() <= 9)
        NativeEntry.clearCache()
        assertEquals(0, NativeEntry.cachedEntryCount())
    }
}
