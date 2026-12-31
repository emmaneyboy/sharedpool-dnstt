package com.sharedpool.dnstt.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.sharedpool.dnstt.data.ProfileStore
import com.sharedpool.dnstt.ui.theme.LocalSpColors
import com.sharedpool.dnstt.ui.theme.LocalThemeToggle
import com.sharedpool.dnstt.ui.theme.SharedPoolTheme
import com.sharedpool.dnstt.vpn.RuntimeState
import com.sharedpool.dnstt.vpn.VpnController
import com.sharedpool.dnstt.vpn.VpnPhase
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.sin

object Routes {
    const val COCKPIT = "cockpit"
    const val CLONES = "clones"
    const val RESOLVERS = "resolvers"
    const val PROFILES = "profiles"
    const val MONITOR = "monitor"
    const val LOGS = "logs"
    const val SETTINGS = "settings"
}

private data class NavTab(val route: String, val label: String, val icon: ImageVector)

private val TABS = listOf(
    NavTab(Routes.COCKPIT, "Cockpit", Icons.Filled.Home),
    NavTab(Routes.CLONES, "Clones", Icons.Filled.Build),
    NavTab(Routes.RESOLVERS, "Resolvers", Icons.Filled.Search),
    NavTab(Routes.PROFILES, "Profiles", Icons.Filled.List),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRoot(onConnectRequested: () -> Unit) {
    var darkTheme by rememberSaveable { mutableStateOf(true) }
    SharedPoolTheme(darkTheme = darkTheme) {
        val sc = LocalSpColors.current
        val context = LocalContext.current
        val store = remember { ProfileStore.getInstance(context) }
        val runtime by RuntimeState.runtime.collectAsStateWithLifecycle()
        val telemetry by RuntimeState.telemetry.collectAsStateWithLifecycle()
        val profiles by store.profiles.collectAsStateWithLifecycle()
        val activeId by store.activeProfileId.collectAsStateWithLifecycle()
        val activeProfile = profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()
        val navController = rememberNavController()
        val backStackEntry by navController.currentBackStackEntryAsState()
        val route = backStackEntry?.destination?.route ?: Routes.COCKPIT
        val snackbarHostState = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()
        val showMessage: (String) -> Unit = { message ->
            scope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarHostState.showSnackbar(message, withDismissAction = true)
            }
        }
        var moreOpen by remember { mutableStateOf(false) }

        val running = runtime.phase == VpnPhase.RUNNING
        val busy = runtime.phase == VpnPhase.STARTING || runtime.phase == VpnPhase.STOPPING
        val connectedClones = if (running) telemetry?.clones?.count { isCloneConnected(it.state) } ?: 0 else 0
        val totalClones = activeProfile?.clones?.size ?: 0
        val flows = if (running) telemetry?.aggregate?.activeRelays ?: 0L else 0L
        val poolResolvers = telemetry?.pool?.resolvers.orEmpty()
        val healthyResolvers = if (running) poolResolvers.count { it.state == "healthy" } else 0
        val totalResolvers = if (running) poolResolvers.size else activeProfile?.resolvers?.size ?: 0

        val statusText = when (runtime.phase) {
            VpnPhase.RUNNING -> "Connected · $flows flows"
            VpnPhase.STARTING -> "Connecting…"
            VpnPhase.STOPPING -> "Stopping…"
            VpnPhase.ERROR -> "Error"
            VpnPhase.STOPPED -> "Disconnected"
        }
        val statusColor = when (runtime.phase) {
            VpnPhase.RUNNING -> sc.green
            VpnPhase.STARTING, VpnPhase.STOPPING -> sc.blue
            VpnPhase.ERROR -> sc.red
            VpnPhase.STOPPED -> sc.muted
        }

        fun navigate(target: String) {
            moreOpen = false
            navController.navigate(target) {
                popUpTo(Routes.COCKPIT) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }

        CompositionLocalProvider(LocalThemeToggle provides { darkTheme = !darkTheme }) {
            Scaffold(
                containerColor = sc.bg,
                snackbarHost = { SnackbarHost(snackbarHostState) },
                topBar = {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(sc.pane)
                            .statusBarsPadding()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(58.dp)
                                .padding(start = 14.dp, end = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(30.dp)
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(Brush.linearGradient(listOf(sc.accentHi, sc.accent))),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text("S", color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 13.sp)
                                }
                                Spacer(Modifier.width(9.dp))
                                Column {
                                    Text(
                                        text = "SharedPool",
                                        color = sc.text,
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                    )
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Box(
                                            Modifier
                                                .size(7.dp)
                                                .clip(RoundedCornerShape(50))
                                                .background(statusColor)
                                        )
                                        Spacer(Modifier.width(5.dp))
                                        Text(
                                            text = statusText,
                                            color = if (running) sc.green else sc.muted,
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(sc.surface)
                                    .border(1.dp, sc.border, RoundedCornerShape(50))
                                    .clickable { darkTheme = !darkTheme },
                                contentAlignment = Alignment.Center,
                            ) {
                                ThemeGlyph(dark = darkTheme)
                            }
                            Spacer(Modifier.width(8.dp))
                            SpButton(
                                text = when (runtime.phase) {
                                    VpnPhase.RUNNING -> "Disconnect"
                                    VpnPhase.STARTING -> "Cancel"
                                    VpnPhase.STOPPING -> "Stopping"
                                    else -> "Connect"
                                },
                                onClick = {
                                    if (runtime.phase == VpnPhase.RUNNING || runtime.phase == VpnPhase.STARTING) {
                                        VpnController.stop(context)
                                    } else {
                                        onConnectRequested()
                                    }
                                },
                                enabled = runtime.phase != VpnPhase.STOPPING,
                                variant = if (runtime.phase == VpnPhase.RUNNING) SpButtonVariant.Danger else SpButtonVariant.Primary,
                                small = true,
                                pill = true,
                            )
                        }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(sc.border)
                        )
                    }
                },
                bottomBar = {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(sc.pane)
                            .navigationBarsPadding()
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(sc.border)
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(64.dp)
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TABS.forEach { tab ->
                                val selected = route == tab.route
                                val badge = when (tab.route) {
                                    Routes.CLONES -> if (running && totalClones > 0) "$connectedClones/$totalClones" else null
                                    Routes.RESOLVERS -> if (totalResolvers > 0) "$healthyResolvers/$totalResolvers" else null
                                    else -> null
                                }
                                NavItem(
                                    label = tab.label,
                                    icon = tab.icon,
                                    selected = selected,
                                    badge = badge,
                                    modifier = Modifier.weight(1f),
                                    onClick = { navigate(tab.route) },
                                )
                            }
                            val moreSelected = route == Routes.MONITOR || route == Routes.LOGS || route == Routes.SETTINGS
                            NavItem(
                                label = "More",
                                icon = Icons.Filled.MoreVert,
                                selected = moreSelected,
                                badge = null,
                                modifier = Modifier.weight(1f),
                                onClick = { moreOpen = true },
                            )
                        }
                    }
                },
            ) { innerPadding ->
                NavHost(
                    navController = navController,
                    startDestination = Routes.COCKPIT,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                ) {
                    composable(Routes.COCKPIT) {
                        CockpitScreen(
                            store = store,
                            onConnectRequested = onConnectRequested,
                            onDisconnect = { VpnController.stop(context) },
                            onSwitchProfile = { id -> VpnController.switchProfile(context, store, id) },
                            onMessage = showMessage,
                            onNavigate = { navigate(it) },
                        )
                    }
                    composable(Routes.CLONES) {
                        ClonesScreen(
                            store = store,
                            onMessage = showMessage,
                            onOpenProfiles = { navigate(Routes.PROFILES) },
                            onOpenSettings = { navigate(Routes.SETTINGS) },
                        )
                    }
                    composable(Routes.RESOLVERS) {
                        PoolScreen(store = store, onMessage = showMessage)
                    }
                    composable(Routes.PROFILES) {
                        ProfilesScreen(
                            store = store,
                            onSwitchProfile = { id -> VpnController.switchProfile(context, store, id) },
                            onMessage = showMessage,
                        )
                    }
                    composable(Routes.MONITOR) {
                        MonitorScreen(store = store, onMessage = showMessage)
                    }
                    composable(Routes.LOGS) {
                        LogsScreen(store = store, onMessage = showMessage)
                    }
                    composable(Routes.SETTINGS) {
                        SettingsScreen(store = store, onMessage = showMessage)
                    }
                }
            }
        }

        if (moreOpen) {
            ModalBottomSheet(
                onDismissRequest = { moreOpen = false },
                containerColor = sc.surface,
                contentColor = sc.text,
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 24.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "More",
                            color = sc.text,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    SheetMenuItem("Monitor & Diagnostics", Icons.Filled.Info) { navigate(Routes.MONITOR) }
                    SheetMenuItem("Logs", Icons.Filled.List) { navigate(Routes.LOGS) }
                    SheetMenuItem("Settings", Icons.Filled.Settings) { navigate(Routes.SETTINGS) }
                }
            }
        }
    }
}

@Composable
private fun ThemeGlyph(dark: Boolean) {
    val sc = LocalSpColors.current
    Canvas(Modifier.size(18.dp)) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val col = sc.text
        if (dark) {
            // Sun: switch to the light palette.
            drawCircle(col, radius = size.minDimension * 0.21f, style = Stroke(width = 1.6.dp.toPx()))
            for (i in 0 until 8) {
                val a = Math.toRadians(i * 45.0)
                val r1 = size.minDimension * 0.34f
                val r2 = size.minDimension * 0.47f
                drawLine(
                    color = col,
                    start = Offset(cx + cos(a).toFloat() * r1, cy + sin(a).toFloat() * r1),
                    end = Offset(cx + cos(a).toFloat() * r2, cy + sin(a).toFloat() * r2),
                    strokeWidth = 1.6.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
        } else {
            // Moon: crescent carved from the button surface colour.
            val r = size.minDimension * 0.38f
            drawCircle(col, radius = r, center = Offset(cx, cy))
            drawCircle(sc.surface, radius = r * 0.86f, center = Offset(cx + r * 0.52f, cy - r * 0.32f))
        }
    }
}

@Composable
private fun NavItem(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    badge: String?,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val sc = LocalSpColors.current
    Column(
        modifier = modifier
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box {
            Box(
                modifier = Modifier
                    .size(width = 52.dp, height = 28.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (selected) sc.accentSoft else Color.Transparent),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = if (selected) sc.accentHi else sc.muted,
                    modifier = Modifier.size(19.dp),
                )
            }
            if (badge != null) {
                Text(
                    text = badge,
                    color = if (selected) Color.White else sc.text,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 8.dp, y = (-4).dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (selected) sc.accent else sc.surface3)
                        .border(1.dp, if (selected) Color.Transparent else sc.border2, RoundedCornerShape(8.dp))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
        }
        Text(
            text = label,
            color = if (selected) sc.text else sc.muted,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@Composable
private fun SheetMenuItem(label: String, icon: ImageVector, onClick: () -> Unit) {
    val sc = LocalSpColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = sc.muted, modifier = Modifier.size(19.dp))
        Spacer(Modifier.width(12.dp))
        Text(label, color = sc.text, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
    }
}
