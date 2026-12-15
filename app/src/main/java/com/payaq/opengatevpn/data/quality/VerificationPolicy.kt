package com.payaq.opengatevpn.data.quality

/** Shared monotonic budget for a verification, including DNS and HTTP. */
object VerificationPolicy {
    const val BUDGET_MS = 6500L
    const val HTTP_TIMEOUT_MS = 2500
    fun remaining(started: Long, now: Long): Long =
        (BUDGET_MS - (now - started).coerceAtLeast(0L)).coerceAtLeast(0L)
    fun httpTimeout(remaining: Long): Int =
        remaining.coerceIn(1L, HTTP_TIMEOUT_MS.toLong()).toInt()
    fun acceptsResult(origin: String?, current: String?, sameNetwork: Boolean, remaining: Long): Boolean =
        origin != null && origin == current && sameNetwork && remaining > 0
}
