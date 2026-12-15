package com.payaq.opengatevpn.data.quality

import org.junit.Assert.*
import org.junit.Test

class QualityRankerTest {
    private val now = 10 * QualityRanker.DAY
    private fun row(result: String, network: String = "WIFI-DUAL", age: Long = 0L) =
        QualityRanker.Observation(result, network, now - age, 1500)
    @Test fun verifiedBeatsUnknown() {
        val unknown = QualityRanker.rate(emptyList(), "WIFI-DUAL", now, 50.0)
        val verified = QualityRanker.rate(listOf(row("SUCCESS")), "WIFI-DUAL", now, 50.0)
        assertEquals("UNVERIFIED", unknown.state)
        assertEquals("VERIFIED", verified.state)
        assertTrue(verified.points > unknown.points)
    }
    @Test fun failedOnlyOnRelevantNetwork() {
        val records = listOf(row("FAILURE"))
        assertEquals("FAILED", QualityRanker.rate(records, "WIFI-DUAL", now, 50.0).state)
        assertNotEquals("FAILED", QualityRanker.rate(records, "CELL-DUAL", now, 50.0).state)
    }
    @Test fun unknownDoesNotPenalize() {
        val rating = QualityRanker.rate(listOf(row("UNKNOWN")), "WIFI-DUAL", now, 50.0)
        assertEquals("UNVERIFIED", rating.state)
        assertEquals(0, rating.failures)
    }
    @Test fun oldFailureCanBeReconsidered() {
        val rating = QualityRanker.rate(listOf(row("FAILURE", age = QualityRanker.DAY)), "WIFI-DUAL", now, 50.0)
        assertEquals("STALE", rating.state)
    }
    @Test fun handshakeIsNotInternetVerification() {
        val rating = QualityRanker.rate(listOf(row("TUNNEL_ONLY")), "WIFI-DUAL", now, 50.0)
        assertEquals("TUNNEL_ONLY", rating.state)
        assertEquals(0, rating.successes)
    }
    @Test fun earlyDropReducesRank() {
        val base = listOf(row("SUCCESS"))
        val stable = QualityRanker.rate(base, "WIFI-DUAL", now, 50.0)
        val dropped = QualityRanker.rate(base + row("SESSION_DROP"), "WIFI-DUAL", now, 50.0)
        assertTrue(dropped.points < stable.points)
    }
}
