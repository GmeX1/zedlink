package dev.zedlink.app

import org.junit.Assert.*
import org.junit.Test

class SessionActivityTest {
    @Test fun respectsNativeActivityAttentionAndRetryPrecedence() {
        val thread = NativeThread("fixture", "Demo", "Unknown", null)
        assertEquals(SessionActivity.UNKNOWN, SessionActivity.from(thread))
        assertEquals(SessionActivity.READY, SessionActivity.from(thread.copy(status = "Idle")))
        assertEquals(SessionActivity.FAILED, SessionActivity.from(thread.copy(status = "Idle", failed = true)))
        assertEquals(SessionActivity.GENERATING, SessionActivity.from(thread.copy(status = "Generating", failed = true)))
        assertEquals(SessionActivity.RETRYING, SessionActivity.from(thread.copy(retrying = true)))
        assertEquals(SessionActivity.INPUT, SessionActivity.from(thread.copy(inputCount = 1)))
        assertEquals(SessionActivity.APPROVAL, SessionActivity.from(thread.copy(retrying = true, approvalCount = 2)))
    }

    @Test fun ignoresClockJitterAndNullZeroTransitionsForNewActivity() {
        val base = NativeThread(
            id = "t1",
            title = "Refactor gateway",
            status = "Idle",
            currentTurnId = 4,
            approvalCount = null,
            inputCount = null,
            updatedAtMs = 1_700_000_000_000L,
        )
        // 1-2ms Instant::elapsed() jitter must not trigger "New activity".
        assertFalse(hasNewSessionActivity(base, base.copy(updatedAtMs = 1_700_000_000_002L)))
        assertFalse(hasNewSessionActivity(base, base.copy(updatedAtMs = 1_699_999_999_999L)))
        // Fetching 0 approvals/inputs after previously skipping counts (null -> 0) is not new activity.
        assertFalse(hasNewSessionActivity(base, base.copy(approvalCount = 0, inputCount = 0)))
        assertFalse(hasNewSessionActivity(base.copy(approvalCount = 0), base.copy(approvalCount = null)))
        // Resolving an approval on desktop (1 -> 0) should not mark as new activity.
        assertFalse(hasNewSessionActivity(base.copy(approvalCount = 1), base.copy(approvalCount = 0)))

        // Real changes must still trigger "New activity".
        assertTrue(hasNewSessionActivity(base, base.copy(status = "Generating")))
        assertTrue(hasNewSessionActivity(base, base.copy(currentTurnId = 5)))
        assertTrue(hasNewSessionActivity(base.copy(approvalCount = 0), base.copy(approvalCount = 1)))
        assertTrue(hasNewSessionActivity(base.copy(inputCount = 0), base.copy(inputCount = 1)))
        assertTrue(hasNewSessionActivity(base, base.copy(failed = true)))
        assertTrue(hasNewSessionActivity(base, base.copy(updatedAtMs = 1_700_000_010_000L)))
        assertTrue(hasNewSessionActivity(base.copy(lastSequence = 10), base.copy(lastSequence = 11)))
        assertFalse(hasNewSessionActivity(base.copy(lastSequence = 10), base.copy(lastSequence = 10)))
    }

    @Test fun surfacesCompletionAfterClosingThreadWhileIgnoringIdleJitter() {
        val idle = NativeThread(
            id = "t1",
            title = "Refactor",
            status = "Idle",
            currentTurnId = null,
            updatedAtMs = 1_700_000_000_000L,
            lastSequence = 20,
        )
        // Pure timestamp shift on an already-idle thread right after close stays suppressed.
        assertFalse(hasAuthoritativeProgressAfterClose(idle, idle.copy(updatedAtMs = 1_700_000_020_000L)))
        // Finishing a turn (Generating -> Idle) or advancing lastSequence after close MUST surface "New activity".
        val running = idle.copy(status = "Generating", currentTurnId = 5)
        assertTrue(hasAuthoritativeProgressAfterClose(running, idle))
        assertTrue(hasAuthoritativeProgressAfterClose(idle, idle.copy(lastSequence = 21)))
    }
}
