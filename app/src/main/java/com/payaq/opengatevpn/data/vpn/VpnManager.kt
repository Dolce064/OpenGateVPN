package com.payaq.opengatevpn.data.vpn

import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import de.blinkt.openvpn.core.ConfigParser
import de.blinkt.openvpn.core.OpenVPNService
import de.blinkt.openvpn.core.ProfileManager
import de.blinkt.openvpn.core.ProfileManager.setTemporaryProfile
import de.blinkt.openvpn.core.VPNLaunchHelper.startOpenVpn
import de.blinkt.openvpn.core.VpnStatus
import java.io.StringReader
import com.payaq.opengatevpn.data.quality.AttemptTicket
import com.payaq.opengatevpn.data.quality.NetworkQuality
import com.payaq.opengatevpn.data.quality.ConfigIdentity

class VpnManager(private val context: Context) {

    private var activeConfig: String? = null
    private var activeFetchedAt = 0L
    private var attemptTicket: AttemptTicket? = null

    fun takeAttempt(): AttemptTicket? = attemptTicket.also { attemptTicket = null }

    /**
     * Launches the OpenVPN process for the given config.
     * @return true if the launch was initiated, false if config parsing/launch failed
     * (callers must surface that immediately instead of waiting on the watchdog).
     */
    fun startVpn(base64ConfigString: String, configKey: String? = null, fetchedAt: Long = 0L): Boolean {
        return try {
            require(com.payaq.opengatevpn.data.quality.DirectoryPolicy.usable(fetchedAt, System.currentTimeMillis())) { "Expired directory" }
            activeConfig = base64ConfigString
            activeFetchedAt = fetchedAt
            attemptTicket = AttemptTicket(base64ConfigString, android.os.SystemClock.elapsedRealtime(),
                System.currentTimeMillis(), NetworkQuality.snapshot(context), configKey = configKey)
            require(ConfigIdentity.valid(base64ConfigString)) { "Invalid VPN configuration" }
            val validatedAt = android.os.SystemClock.elapsedRealtime()

            val decodedBytes = Base64.decode(base64ConfigString, Base64.DEFAULT)
            var ovpnConfigText = String(decodedBytes, Charsets.UTF_8)

            // Inject fail-fast, clean dynamic socket port, and graceful exit directives
            if (!ovpnConfigText.contains("nobind")) {
                ovpnConfigText += "\nnobind\n"
            }
            if (!ovpnConfigText.contains("connect-retry-max")) {
                ovpnConfigText += "\nconnect-retry-max 2\nconnect-timeout 8\nresolv-retry 2\n"
            }
            if (!ovpnConfigText.contains("explicit-exit-notify")) {
                ovpnConfigText += "\nexplicit-exit-notify 2\n"
            }

            val parser = ConfigParser()
            parser.parseConfig(StringReader(ovpnConfigText))
            val profile = parser.convertProfile()
            val parsedAt = android.os.SystemClock.elapsedRealtime()

            profile.mUsername = "vpn"
            profile.mPassword = "vpn"
            profile.mProfileCreator = context.packageName
            SplitTunnelSettings.applyTo(context, profile)

            val selfRouted = if (profile.mAllowedAppsVpnAreDisallowed)
                context.packageName !in profile.mAllowedAppsVpn else context.packageName in profile.mAllowedAppsVpn
            attemptTicket = attemptTicket?.copy(generation = profile.uuidString, selfRouted = selfRouted)
            setTemporaryProfile(context, profile)
            val savedAt = android.os.SystemClock.elapsedRealtime()
            VpnStatus.beginSmartGateGeneration(profile.uuidString)
            VpnStatus.setDirectoryFetchedAt(profile.uuidString, fetchedAt)
            attemptTicket?.let { VpnStatus.markStage(profile.uuidString, "ATTEMPT_START", it.startedMs) }
            VpnStatus.markStage(profile.uuidString, "VALIDATED", validatedAt)
            VpnStatus.markStage(profile.uuidString, "PROFILE_PARSED", parsedAt)
            VpnStatus.markStage(profile.uuidString, "PROFILE_SAVED", savedAt)
            VpnStatus.markStageNow(profile.uuidString, "SERVICE_REQUEST")
            startOpenVpn(profile, context, "VPN Gate Connection", true)
            true

        } catch (e: Exception) {
            VpnStatus.invalidateSmartGateGeneration()
            Log.e(TAG, "startVpn failed: " + e.javaClass.simpleName)
            false
        }
    }

    /** @return true if a stop request was dispatched to the service. */
    fun stopVpn(): Boolean {
        return try {
            VpnStatus.invalidateSmartGateGeneration()
            ProfileManager.setConntectedVpnProfileDisconnected(context)

            val disconnectIntent = Intent(context, OpenVPNService::class.java).apply {
                action = OpenVPNService.DISCONNECT_VPN
            }
            context.startService(disconnectIntent)

            activeConfig = null
            activeFetchedAt = 0L
            attemptTicket = null
            true
        } catch (e: Exception) {
            Log.e(TAG, "stopVpn failed", e)
            false
        }
    }

    fun resumeNotificationPause(): Boolean {
        val generation = VpnStatus.getSmartGateGeneration() ?: return false
        return try {
            context.startService(Intent(context, OpenVPNService::class.java).apply {
                action = OpenVPNService.RESUME_VPN
                putExtra(de.blinkt.openvpn.VpnProfile.EXTRA_PROFILEUUID, generation)
            })
            true
        } catch (_: Exception) { false }
    }

    fun clearActiveConfig() {
        VpnStatus.invalidateSmartGateGeneration()
        activeConfig = null
        activeFetchedAt = 0L
        attemptTicket = null
    }

    /** Tears down the tunnel but remembers its config so resume can restart it. */
    fun pauseVpn(): Boolean {
        val lastRunning = activeConfig
        val lastFetchedAt = activeFetchedAt
        val stopped = stopVpn()
        // Keep memory of activeConfig so resume knows which one to restart
        if (stopped) {
            activeConfig = lastRunning
            activeFetchedAt = lastFetchedAt
        }
        return stopped
    }

    /**
     * Restarts the paused tunnel from its stored config.
     * @return false when there is no stored session to resume — the caller must fail
     * fast ("session expired") instead of showing RECONNECTING until the watchdog.
     */
    fun resumeVpn(fallbackConfig: String? = null, configKey: String? = null, fetchedAt: Long = 0L): Boolean {
        val configToResume = activeConfig ?: fallbackConfig
        val originalFetchedAt = if (activeConfig != null) activeFetchedAt else fetchedAt
        return if (configToResume != null) {
            startVpn(configToResume, configKey.takeIf { configToResume == fallbackConfig }, originalFetchedAt)
        } else {
            Log.w(TAG, "resumeVpn called with no stored or fallback config")
            false
        }
    }

    companion object {
        private const val TAG = "VpnManager"
    }
}
