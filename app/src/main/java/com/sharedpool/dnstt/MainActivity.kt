package com.sharedpool.dnstt

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.core.content.ContextCompat
import com.sharedpool.dnstt.core.messageOr
import com.sharedpool.dnstt.ui.AppRoot
import com.sharedpool.dnstt.ui.theme.SharedPoolTheme
import com.sharedpool.dnstt.vpn.VpnController

/**
 * Single-activity Compose host. Owns the one-time Android VPN consent prompt:
 * Connect asks for consent through VpnService.prepare(this) and only starts the
 * foreground service once the user allows it (or immediately if consent was
 * granted previously).
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SharedPoolTheme {
                val context = this
                val notificationPermissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) { /* Denial only hides the ongoing notification; the VPN still runs. */ }

                val vpnConsentLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult()
                ) { result ->
                    if (result.resultCode == Activity.RESULT_OK) {
                        VpnController.start(context)
                    } else {
                        Toast.makeText(
                            context,
                            "VPN permission is required to connect.",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }

                LaunchedEffect(Unit) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val granted = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.POST_NOTIFICATIONS,
                        ) == PackageManager.PERMISSION_GRANTED
                        if (!granted) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                }

                val onConnectRequested: () -> Unit = remember {
                    {
                        try {
                            val consent = VpnService.prepare(context)
                            if (consent != null) {
                                vpnConsentLauncher.launch(consent)
                            } else {
                                VpnController.start(context)
                            }
                        } catch (t: Throwable) {
                            Toast.makeText(
                                context,
                                "Could not request VPN permission: ${t.messageOr()}",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                }

                AppRoot(onConnectRequested = onConnectRequested)
            }
        }
    }
}
