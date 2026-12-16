package com.payaq.opengatevpn.data.quality

/** First sample establishes a baseline; counter reset or nonpositive interval is not a rate. */
class TrafficMeter {
    data class Reading(val downloadMbps: Double?, val uploadMbps: Double?, val totalMiB: Double)
    private var previous: Sample? = null
    private data class Sample(val received: Long, val sent: Long, val timeMs: Long)
    fun reset() { previous = null }
    fun sample(received: Long, sent: Long, timeMs: Long): Reading? {
        if (received < 0 || sent < 0) return null
        val old = previous
        if (old != null && timeMs <= old.timeMs) return null
        previous = Sample(received, sent, timeMs)
        val total = (received.toDouble() + sent.toDouble()) / 1048576.0
        if (old == null || received < old.received || sent < old.sent)
            return Reading(null, null, total)
        val interval = (timeMs - old.timeMs).toDouble()
        return Reading((received - old.received) * 0.008 / interval,
            (sent - old.sent) * 0.008 / interval, total)
    }
}
