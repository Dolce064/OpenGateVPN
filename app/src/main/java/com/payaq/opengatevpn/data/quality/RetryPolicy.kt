package com.payaq.opengatevpn.data.quality

/** Pure selection policy: no server is retried in a single connection sequence. */
object RetryPolicy {
    const val MAX_ATTEMPTS = 3
    const val TOTAL_BUDGET_MS = 30_000L
    const val ATTEMPT_TIMEOUT_MS = 10_000L
    const val COOLDOWN_MS = 30 * 60_000L
    data class Candidate(val id: String, val country: String, val points: Double, val failed: Boolean)
    fun next(candidates: List<Candidate>, country: String, tried: Set<String>, cooling: Set<String>): Candidate? =
        candidates.asSequence().filter {
            it.country == country && it.id !in tried && it.id !in cooling && !it.failed
        }.maxByOrNull { it.points }
    fun attemptRemaining(attemptStarted: Long, sequenceStarted: Long, now: Long): Long =
        minOf((ATTEMPT_TIMEOUT_MS - (now - attemptStarted).coerceAtLeast(0L)).coerceAtLeast(0L),
            remaining(sequenceStarted, now))
    fun remaining(started: Long, now: Long): Long =
        (TOTAL_BUDGET_MS - (now - started).coerceAtLeast(0L)).coerceAtLeast(0L)
}
