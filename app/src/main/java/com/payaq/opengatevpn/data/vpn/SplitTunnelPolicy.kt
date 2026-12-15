package com.payaq.opengatevpn.data.vpn

/** Resolve only currently available selections; never turn an empty include list into all apps. */
object SplitTunnelPolicy {
    fun resolve(mode: String, selected: Set<String>, available: (String) -> Boolean): Set<String> {
        require(mode in setOf("all", "include", "exclude")) { "Unknown split tunnel mode" }
        if (mode == "all") return emptySet()
        val valid = selected.filter(available).toSet()
        require(mode != "include" || valid.isNotEmpty()) {
            "No selected apps are available; select installed apps before connecting"
        }
        return valid
    }
}
