package com.payaq.opengatevpn.data.quality

import org.junit.Assert.*
import org.junit.Test

class RetryPolicyTest {
    private val candidates = listOf(
        RetryPolicy.Candidate("a", "JP", 90.0, false),
        RetryPolicy.Candidate("b", "JP", 80.0, false),
        RetryPolicy.Candidate("c", "JP", 70.0, true),
        RetryPolicy.Candidate("d", "US", 99.0, false),
        RetryPolicy.Candidate("e", "JP", 75.0, false)
    )
    @Test fun excludesTriedFailedAndOtherCountries() {
        assertEquals("b", RetryPolicy.next(candidates, "JP", setOf("a"), emptySet())?.id)
    }
    @Test fun skipsCoolingCandidate() {
        assertEquals("e", RetryPolicy.next(candidates, "JP", setOf("a"), setOf("b"))?.id)
    }
    @Test fun stopsWhenNoEligibleCandidate() {
        assertNull(RetryPolicy.next(candidates, "JP", setOf("a", "b", "e"), emptySet()))
    }
    @Test fun enforcesTimeBudget() {
        assertEquals(20_000L, RetryPolicy.remaining(1000L, 11_000L))
        assertEquals(0L, RetryPolicy.remaining(1000L, 31_000L))
    }
}
