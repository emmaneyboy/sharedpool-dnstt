package com.sharedpool.dnstt.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.sharedpool.dnstt.data.ProfileStore
import com.sharedpool.dnstt.vpn.RuntimeState
import com.sharedpool.dnstt.vpn.VpnController
import com.sharedpool.dnstt.vpn.VpnPhase
import kotlinx.coroutines.launch

private enum class Destination(val route: String, val label: String, val icon: ImageVector) {
    Dashboard("dashboard", "Dashboard", Icons.Filled.Home),
    Pool("pool", "Pool", Icons.Filled.Share),
    Profiles("profiles", "Profiles", Icons.Filled.Build),
    Logs("logs", "Logs", Icons.Filled.List),
    Settings("settings", "Settings", Icons.Filled.Settings),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRoot(onConnectRequested: () -> Unit) {
    val context = LocalContext.current
    val store = remember { ProfileStore.getInstance(context) }
    val runtime by RuntimeState.runtime.collectAsStateWithLifecycle()
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: Destination.Dashboard.route
    val currentDestination = Destination.entries.firstOrNull { it.route == currentRoute } ?: Destination.Dashboard
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val showMessage: (String) -> Unit = { message ->
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message, withDismissAction = true)
        }
    }

    val statusText = when (runtime.phase) {
        VpnPhase.RUNNING -> "Connected"
        VpnPhase.STARTING -> "Connecting"
        VpnPhase.STOPPING -> "Stopping"
        VpnPhase.ERROR -> "Error"
        VpnPhase.STOPPED -> "Disconnected"
    }
    val statusColor = when (runtime.phase) {
        VpnPhase.RUNNING -> androidx.compose.ui.graphics.Color(0xFF43A047)
        VpnPhase.STARTING, VpnPhase.STOPPING -> androidx.compose.ui.graphics.Color(0xFF1E88E5)
        VpnPhase.ERROR -> androidx.compose.ui.graphics.Color(0xFFE53935)
        VpnPhase.STOPPED -> androidx.compose.ui.graphics.Color(0xFF9E9E9E)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
                title = {
                    Column {
                        Text(
                            text = "SharedPool DNSTT",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = currentDestination.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    Pill(
                        text = statusText,
                        color = statusColor,
                        modifier = Modifier.padding(end = 12.dp),
                    )
                },
            )
        },
        bottomBar = {
            NavigationBar {
                Destination.entries.forEach { dest ->
                    NavigationBarItem(
                        selected = currentRoute == dest.route,
                        onClick = {
                            navController.navigate(dest.route) {
                                popUpTo(navController.graph.findStartDestination().id) {
                                    saveState = true
                                }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(dest.icon, contentDescription = dest.label) },
                        label = { Text(dest.label, maxLines = 1) },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Destination.Dashboard.route,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            composable(Destination.Dashboard.route) {
                DashboardScreen(
                    store = store,
                    onConnectRequested = onConnectRequested,
                    onDisconnect = { VpnController.stop(context) },
                    onSwitchProfile = { id -> VpnController.switchProfile(context, store, id) },
                    onMessage = showMessage,
                )
            }
            composable(Destination.Pool.route) {
                PoolScreen(store = store, onMessage = showMessage)
            }
            composable(Destination.Profiles.route) {
                ProfilesScreen(
                    store = store,
                    onSwitchProfile = { id -> VpnController.switchProfile(context, store, id) },
                    onMessage = showMessage,
                )
            }
            composable(Destination.Logs.route) {
                LogsScreen(store = store, onMessage = showMessage)
            }
            composable(Destination.Settings.route) {
                SettingsScreen(store = store, onMessage = showMessage)
            }
        }
    }
}
