package com.payaq.opengatevpn.data.quality

/** Latest-only mailbox. A single drain owns all writes, including clear snapshots. */
class LatestSnapshot<T : Any> {
    private var pending: T? = null
    private var scheduled = false
    @Synchronized fun offer(value: T): Boolean {
        pending = value
        if (scheduled) return false
        scheduled = true
        return true
    }
    @Synchronized fun take(): T? = pending.also { pending = null }
    @Synchronized fun finish(): Boolean {
        if (pending != null) return true
        scheduled = false
        return false
    }
}
