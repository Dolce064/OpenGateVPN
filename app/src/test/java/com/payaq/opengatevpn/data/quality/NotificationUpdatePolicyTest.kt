package com.payaq.opengatevpn.data.quality

import de.blinkt.openvpn.core.NotificationUpdatePolicy
import org.junit.Assert.*
import org.junit.Test

class NotificationUpdatePolicyTest {
    @Test fun interactiveTrafficUpdatesAtMostEveryTenSeconds() {
        assertTrue(NotificationUpdatePolicy.due(0, -1, true))
        assertFalse(NotificationUpdatePolicy.due(9_999, 0, true))
        assertTrue(NotificationUpdatePolicy.due(10_000, 0, true))
    }

    @Test fun idleTrafficUpdatesAtMostOncePerMinute() {
        assertFalse(NotificationUpdatePolicy.due(59_999, 0, false))
        assertTrue(NotificationUpdatePolicy.due(60_000, 0, false))
        var last = 0L
        var updates = 0
        for (now in 2_000L..16_032_000L step 2_000L) {
            if (NotificationUpdatePolicy.due(now, last, false)) {
                last = now
                updates++
            }
        }
        assertEquals(267, updates)
    }

    @Test fun screenWakeAndClockBoundaries() {
        assertFalse(NotificationUpdatePolicy.due(15_000, 0, false))
        assertTrue(NotificationUpdatePolicy.due(15_000, 0, true))
        assertFalse(NotificationUpdatePolicy.due(-1, 0, true))
        assertTrue(NotificationUpdatePolicy.due(0, 1, false))
    }
}
