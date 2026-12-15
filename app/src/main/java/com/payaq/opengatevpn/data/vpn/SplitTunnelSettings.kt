package com.payaq.opengatevpn.data.vpn

import android.content.Context
import de.blinkt.openvpn.VpnProfile

/** Local application routing preferences, applied to the next VPN connection. */
object SplitTunnelSettings {
    private fun prefs(context: Context) =
        context.getSharedPreferences("split_tunnel", Context.MODE_PRIVATE)

    fun mode(context: Context): String =
        prefs(context).getString("mode", "all") ?: "all"

    fun packages(context: Context): Set<String> =
        prefs(context).getStringSet("packages", emptySet())?.toSet() ?: emptySet()

    fun save(context: Context, mode: String, packages: Set<String>) {
        require(mode in setOf("all", "include", "exclude"))
        require(mode != "include" || packages.isNotEmpty())
        prefs(context).edit().putString("mode", mode)
            .putStringSet("packages", packages.toSet()).apply()
    }

    fun applyTo(context: Context, profile: VpnProfile) {
        val mode = mode(context)
        val selected = packages(context)
        profile.mAllowedAppsVpn.clear()
        profile.mAllowedAppsVpnAreDisallowed = mode != "include"
        profile.mAllowAppVpnBypass = false
        if (mode != "all") profile.mAllowedAppsVpn.addAll(selected)
        require(mode != "include" || selected.isNotEmpty())
    }
}
