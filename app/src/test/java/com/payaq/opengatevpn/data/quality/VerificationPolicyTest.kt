package com.payaq.opengatevpn.data.quality

import org.junit.Assert.*
import org.junit.Test

class VerificationPolicyTest {
    @Test fun deadlineCoversWholeProbe() {
        assertEquals(6500L, VerificationPolicy.remaining(100L, 100L))
        assertEquals(100L, VerificationPolicy.remaining(100L, 6500L))
        assertEquals(0L, VerificationPolicy.remaining(100L, 6600L))
        assertEquals(0L, VerificationPolicy.remaining(100L, 99999L))
        assertEquals(100, VerificationPolicy.httpTimeout(100L))
        assertEquals(2500, VerificationPolicy.httpTimeout(6000L))
    }
    @Test fun rejectsOldGenerationChangedNetworkAndLateResult() {
        assertTrue(VerificationPolicy.acceptsResult("a", "a", true, 1L))
        assertFalse(VerificationPolicy.acceptsResult("a", "b", true, 100L))
        assertFalse(VerificationPolicy.acceptsResult("a", null, true, 100L))
        assertFalse(VerificationPolicy.acceptsResult(null, null, true, 100L))
        assertFalse(VerificationPolicy.acceptsResult("a", "a", false, 100L))
        assertFalse(VerificationPolicy.acceptsResult("a", "a", true, 0L))
    }
    @Test fun attemptBudgetIncludesStartupAndSequenceLimit() {
        assertEquals(9000L, RetryPolicy.attemptRemaining(1000L, 0L, 2000L))
        assertEquals(1000L, RetryPolicy.attemptRemaining(28000L, 0L, 29000L))
        assertEquals(0L, RetryPolicy.attemptRemaining(28000L, 0L, 30000L))
        assertEquals(0L, RetryPolicy.attemptRemaining(1000L, 0L, 11000L))
    }
}
