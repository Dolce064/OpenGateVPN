package com.payaq.opengatevpn.data.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class SplitTunnelPolicyTest {
    private val selected = setOf("com.example.present", "com.example.deleted")
    private val installed: (String) -> Boolean = { it == "com.example.present" }

    @Test fun allModeIgnoresOldSelections() {
        assertEquals(emptySet<String>(), SplitTunnelPolicy.resolve("all", selected, installed))
    }
    @Test fun includeRetainsOnlyAvailableSelectedApps() {
        assertEquals(setOf("com.example.present"), SplitTunnelPolicy.resolve("include", selected, installed))
    }
    @Test fun includeWithNoAvailableAppsFailsClosed() {
        try {
            SplitTunnelPolicy.resolve("include", selected) { false }
            fail("Empty include mode must not connect")
        } catch (_: IllegalArgumentException) {}
    }
    @Test fun excludeIgnoresDeletedPackageWithoutModifyingPreferences() {
        assertEquals(setOf("com.example.present"), SplitTunnelPolicy.resolve("exclude", selected, installed))
        assertEquals(2, selected.size)
        assertEquals(emptySet<String>(), SplitTunnelPolicy.resolve("exclude", selected) { false })
    }
    @Test fun invalidModeFailsClosed() {
        try {
            SplitTunnelPolicy.resolve("invalid", selected, installed)
            fail("Invalid routing mode must not connect")
        } catch (_: IllegalArgumentException) {}
    }
}
