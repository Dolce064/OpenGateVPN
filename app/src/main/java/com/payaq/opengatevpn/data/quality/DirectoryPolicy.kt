package com.payaq.opengatevpn.data.quality

object DirectoryPolicy {
    const val STALE_MS = 6 * 60 * 60_000L
    const val MAX_AGE_MS = 24 * 60 * 60_000L
    fun usable(fetchedAt: Long, now: Long): Boolean =
        fetchedAt > 0 && now >= fetchedAt && now - fetchedAt < MAX_AGE_MS
    fun stale(fetchedAt: Long, now: Long): Boolean =
        !usable(fetchedAt, now) || now - fetchedAt >= STALE_MS

    /** Validation precedes display deduplication so an invalid high-score row cannot hide a valid one. */
    fun <T> validPerIp(rows: List<T>, valid: (T) -> Boolean, ip: (T) -> String, score: (T) -> Long): List<T> =
        rows.filter(valid).groupBy(ip).values.mapNotNull { it.maxByOrNull(score) }
}
