package com.payaq.opengatevpn

import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.activity.viewModels
import com.payaq.opengatevpn.ui.main.MainScreen
import com.payaq.opengatevpn.ui.main.VpnViewModel
import com.payaq.opengatevpn.ui.theme.OpenGateVPNTheme
import de.blinkt.openvpn.core.ConnectionStatus
import de.blinkt.openvpn.core.VpnStatus

class MainActivity : ComponentActivity() {

    private val viewModel: VpnViewModel by viewModels()

    private val vpnPermissionLauncher = registerForActivityResult(
        StartActivityForResult(),
        ::handleVpnPermissionResult
    )

    /**
     * Single field-based listener: registered in [onCreate], removed in [onDestroy].
     * The previous anonymous-listener-per-onCreate leaked into VpnStatus's static
     * registry and stacked duplicates across Activity recreations.
     */
    private val vpnStateListener = object : VpnStatus.StateListener {
        override fun updateState(
            state: String?,
            logmessage: String?,
            localizedResId: Int,
            level: ConnectionStatus?,
            intent: Intent?
        ) {
            runOnUiThread {
                viewModel.updateVpnStatus(state, logmessage, level)
            }
        }

        override fun setConnectedVPN(uuid: String?) {}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Listen for live OpenVPN status updates and forward them to the ViewModel
        VpnStatus.addStateListener(vpnStateListener)

        setContent {
            OpenGateVPNTheme {
                MainScreen(
                    viewModel = viewModel,
                    onConnectClicked = ::checkPermissionAndConnect
                )
            }
        }
    }

    override fun onDestroy() {
        VpnStatus.removeStateListener(vpnStateListener)
        super.onDestroy()
    }

    private fun handleVpnPermissionResult(result: ActivityResult) {
        val config = viewModel.pendingConfig
        viewModel.pendingConfig = null

        if (config == null) return // cancelled or superseded request
        if (result.resultCode == RESULT_OK) viewModel.launchVpn(config)
        else viewModel.onPermissionDenied()
    }

    private fun checkPermissionAndConnect(configBase64: String) {
        if (viewModel.pendingConfig != null) return
        val intent = VpnService.prepare(this)
        if (intent != null) {
            viewModel.pendingConfig = configBase64
            vpnPermissionLauncher.launch(intent)
        } else viewModel.launchVpn(configBase64)
    }
}
