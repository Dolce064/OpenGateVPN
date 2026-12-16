package com.payaq.opengatevpn.data.quality

import kotlin.math.pow

/** All scores are ranking points, not calibrated probabilities. */
object QualityRanker {
    const val DAY = 86_400_000L
    data class Observation(val result: String, val network: String, val timeMs: Long, val elapsedMs: Long)
    data class Rating(val points: Double, val state: String, val successes: Int, val failures: Int, val lastMs: Long,
        val failedUntil: Long = 0L)
    fun median(values: List<Long>): Double? {
        val sorted = values.sorted()
        if (sorted.isEmpty()) return null
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid].toDouble()
        else (sorted[mid - 1].toDouble() + sorted[mid].toDouble()) / 2.0
    }
    fun rate(observations: List<Observation>, network: String, now: Long, apiPoints: Double): Rating {
        val relevant = observations.filter { it.result == "SUCCESS" || it.result == "FAILURE" }
            .sortedByDescending { it.timeMs }
        val successes = relevant.count { it.result == "SUCCESS" }
        val failures = relevant.size - successes
        val last = relevant.firstOrNull()
        val handshake = observations.filter { it.result == "TUNNEL_ONLY" }
            .maxByOrNull { it.timeMs }
        val coldPoints = 35.0 + apiPoints.coerceIn(0.0, 100.0) * 0.3
        if (last == null) {
            val recentHandshake = handshake != null && now - handshake.timeMs <= DAY
            return Rating(if (recentHandshake) coldPoints + 5.0 else coldPoints,
                if (recentHandshake) "TUNNEL_ONLY" else "UNVERIFIED", 0, 0, 0)
        }
        fun posterior(rows: List<Observation>, prior: Double, strength: Double): Double {
            var success = 0.0
            var total = 0.0
            rows.forEach {
                val halfLife = if (it.result == "FAILURE") 6 * 60 * 60_000L else DAY
                val weight = 2.0.pow(-(now - it.timeMs).coerceAtLeast(0L).toDouble() / halfLife)
                total += weight
                if (it.result == "SUCCESS") success += weight
            }
            return (prior * strength + success) / (strength + total)
        }
        val overall = posterior(relevant, 0.7, 10.0)
        val local = relevant.filter { network != "UNKNOWN" && it.network == network }
        val localP = posterior(local, overall, 4.0)
        val localLatest = local.firstOrNull()
        val recentSuccess = relevant.filter { it.result == "SUCCESS" && now - it.timeMs <= DAY }
        val latency = recentSuccess.map { it.elapsedMs }.filter { it > 0 }.sorted()
        val speedPoints = median(latency)?.let { 1.0 / (1.0 + it / 3000.0) } ?: 0.5
        val mostRelevant = localLatest ?: last
        val age = (now - mostRelevant.timeMs).coerceAtLeast(0)
        val localHandshake = observations.filter { it.result == "TUNNEL_ONLY" && network != "UNKNOWN" && it.network == network }
            .maxByOrNull { it.timeMs }
        val newerHandshake = localHandshake != null && (localLatest == null || localHandshake.timeMs > localLatest.timeMs) && now - localHandshake.timeMs <= DAY
        val failedUntil = if (localLatest?.result == "FAILURE" && !newerHandshake) localLatest.timeMs + RetryPolicy.COOLDOWN_MS else 0L
        val failed = now < failedUntil
        val state = when {
            failed -> "FAILED"
            newerHandshake -> "TUNNEL_ONLY"
            localLatest?.result == "SUCCESS" && age <= DAY -> "VERIFIED"
            else -> "STALE"
        }
        // Session events are separate from connection outcomes; user stop is not a failure.
        val sessions = observations.filter { it.result == "SESSION_DROP" || it.result == "SESSION_END" }
        var stable = 0.0
        var dropped = 0.0
        sessions.forEach {
            val weight = 2.0.pow(-(now - it.timeMs).coerceAtLeast(0L).toDouble() / DAY)
            if (it.result == "SESSION_DROP") dropped += weight
            if (it.elapsedMs >= 120_000L) stable += weight
        }
        val stability = (2.0 + stable) / (4.0 + stable + dropped)
        val points = (60 * overall + 15 * localP + 10 * speedPoints + 10 * stability +
            5 * apiPoints.coerceIn(0.0,100.0)/100)
        val freshness = 2.0.pow(-age.toDouble() / DAY)
        val recentLocalFailures = local.count { it.result == "FAILURE" && now - it.timeMs in 0..(2 * 60 * 60_000L) }
        val penalty = if (localLatest?.result == "FAILURE" && recentLocalFailures >= 2) minOf(15.0, 5.0 * recentLocalFailures) else 0.0
        val adjusted = (35 + apiPoints.coerceIn(0.0, 100.0)*0.3) * (1-freshness) + points * freshness - penalty
        return Rating(if (failed) adjusted.coerceAtMost(25.0) else adjusted.coerceIn(0.0,100.0),
            state, successes, failures, relevant.firstOrNull { it.result == "SUCCESS" }?.timeMs ?: 0L, failedUntil)
    }
}
