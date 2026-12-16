package com.payaq.opengatevpn

import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import com.payaq.opengatevpn.ui.main.MainScreen
import com.payaq.opengatevpn.ui.main.VpnViewModel
import com.payaq.opengatevpn.ui.theme.OpenGateVPNTheme

class MainActivity : ComponentActivity() {

    private val viewModel: VpnViewModel by lazy { VpnViewModel.forProcess(application) }

    private val vpnPermissionLauncher = registerForActivityResult(
        StartActivityForResult(),
        ::handleVpnPermissionResult
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            OpenGateVPNTheme {
                MainScreen(
                    viewModel = viewModel,
                    onConnectClicked = ::checkPermissionAndConnect
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.onUiStarted()
    }

    override fun onStop() {
        viewModel.onUiStopped()
        super.onStop()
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
