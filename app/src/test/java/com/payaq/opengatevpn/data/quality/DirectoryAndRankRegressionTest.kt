package com.payaq.opengatevpn.data.quality

import org.junit.Assert.*
import org.junit.Test

class DirectoryAndRankRegressionTest {
    private val now = 10 * QualityRanker.DAY
    private fun row(result: String, age: Long = 0L, network: String = "WIFI-DUAL", duration: Long = 1500L) =
        QualityRanker.Observation(result, network, now - age, duration)
    @Test fun medianUsesBothMiddleValues() {
        assertEquals(2000.0, QualityRanker.median(listOf(3000L, 1000L))!!, 0.0)
        assertEquals(2000.0, QualityRanker.median(listOf(1000L, 3000L, 2000L))!!, 0.0)
        assertNull(QualityRanker.median(emptyList()))
    }
    @Test fun validationPrecedesDeduplication() {
        data class Row(val ip: String, val score: Long, val valid: Boolean)
        val bad = Row("a", 100, false)
        val good = Row("a", 80, true)
        assertEquals(listOf(good), DirectoryPolicy.validPerIp(listOf(bad, good), { it.valid }, { it.ip }, { it.score }))
    }
    @Test fun cacheExpiresAndRejectsFutureTimestamps() {
        assertTrue(DirectoryPolicy.usable(now - DirectoryPolicy.MAX_AGE_MS + 1, now))
        assertFalse(DirectoryPolicy.usable(now - DirectoryPolicy.MAX_AGE_MS, now))
        assertFalse(DirectoryPolicy.usable(now + 1, now))
        assertTrue(DirectoryPolicy.stale(now - DirectoryPolicy.STALE_MS, now))
    }
    @Test fun failureExpiresAndNewHandshakeCanRecover() {
        val failed = QualityRanker.rate(listOf(row("FAILURE")), "WIFI-DUAL", now, 50.0)
        assertEquals("FAILED", failed.state)
        assertEquals(now + RetryPolicy.COOLDOWN_MS, failed.failedUntil)
        assertEquals("STALE", QualityRanker.rate(listOf(row("FAILURE")), "WIFI-DUAL", now + RetryPolicy.COOLDOWN_MS, 50.0).state)
        val recovered = QualityRanker.rate(listOf(row("FAILURE", 1000), row("TUNNEL_ONLY")), "WIFI-DUAL", now, 50.0)
        assertEquals("TUNNEL_ONLY", recovered.state)
    }
    @Test fun anotherNetworkIsNotVerified() {
        assertNotEquals("VERIFIED", QualityRanker.rate(listOf(row("SUCCESS")), "CELL-V4", now, 50.0).state)
    }
    @Test fun longAbnormalDropIsNotRewardedLikeNormalEnd() {
        val good = QualityRanker.rate(listOf(row("SUCCESS"), row("SESSION_END", duration = 121000)), "WIFI-DUAL", now, 50.0)
        val drop = QualityRanker.rate(listOf(row("SUCCESS"), row("SESSION_DROP", duration = 121000)), "WIFI-DUAL", now, 50.0)
        assertTrue(drop.points < good.points)
    }
}
