package com.payaq.opengatevpn.ui.main

import org.junit.Assert.assertNotEquals
import org.junit.Test

class LogEntryTest {
    @Test fun sameTimestampAndEventHaveDifferentIds() {
        val first = LogEntry(timestamp = 123L, event = "READY", detail = "first")
        val second = LogEntry(timestamp = 123L, event = "READY", detail = "second")
        assertNotEquals(first.id, second.id)
    }
}
