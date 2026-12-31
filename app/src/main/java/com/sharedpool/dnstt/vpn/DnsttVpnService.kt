package com.sharedpool.dnstt.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.sharedpool.dnstt.MainActivity
import com.sharedpool.dnstt.R
import com.sharedpool.dnstt.core.EngineBridge
import com.sharedpool.dnstt.core.EngineConfigBuilder
import com.sharedpool.dnstt.core.Telemetry
import com.sharedpool.dnstt.core.formatBitsPerSecond
import com.sharedpool.dnstt.core.int
import com.sharedpool.dnstt.core.messageOr
import com.sharedpool.dnstt.core.str
import com.sharedpool.dnstt.data.Profile
import com.sharedpool.dnstt.data.ProfileStore
import com.sharedpool.dnstt.data.TunSettings
import com.sharedpool.dnstt.mobile.Protector
import hev.htproxy.TProxyService
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Foreground VpnService that stitches the pieces together:
 *
 *   Android TUN fd ──HEV──▶ local SOCKS5 balancer (Go) ──▶ clone SOCKS5
 *        (hev-socks5-tunnel)       127.0.0.1:port             │
 *                                                            ▼
 *                                      dnstt (KCP + Noise) ─▶ SSH direct-tcpip
 *                                                            ├─ TCP CONNECT
 *                                                            └─ CMD 0x05 ─▶ udpgw
 *
 * Startup order:
 *  1. Start Go core (pool + balancer + clones); resolver UDP sockets are
 *     protected through this VpnService's protect(fd).
 *  2. Establish the TUN interface with strict leak-proof routes/DNS and split
 *     tunneling, then hand its fd to HEV (borrowed, HEV does not close it).
 *  3. Start the 1 Hz telemetry poller that feeds RuntimeState and updates the
 *     ongoing notification.
 *
 * Teardown order is the reverse: stop HEV, close TUN, stop Go core. Any failure
 * rolls back every resource acquired so far and reports an error state to UI.
 */
class DnsttVpnService : VpnService(), Protector {
    private val controlExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dnstt-vpn-control").apply { isDaemon = true }
    }
    private val poller: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "dnstt-vpn-telemetry").apply { isDaemon = true }
    }
    private val lifecycleLock = Any()

    private var tunFd: ParcelFileDescriptor? = null
    private var hevStarted = false
    private var pollTask: ScheduledFuture<*>? = null
    private var hevConfigFile: File? = null
    @Volatile
    private var lastRate: RateSample? = null

    private data class RateSample(val tx: Long, val rx: Long, val elapsedMs: Long)

    // VpnService.protect(int) marks underlay sockets so they bypass this VPN.
    // Implementing the gomobile Protector interface this way lets the Go pool
    // call back into VpnService.protect for every resolver UDP socket.
    // gomobile maps Go `int` to Java `long`, so the generated interface method
    // is `protect(long fd)`.
    override fun protect(fd: Long): Boolean = super.protect(fd.toInt())

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundCompat(buildNotification("Preparing tunnel…", null, showStop = false))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == null) {
            // Not restarted automatically (START_NOT_STICKY); nothing to do.
            stopSelf()
            return START_NOT_STICKY
        }
        when (action) {
            VpnController.ACTION_STOP -> controlExecutor.execute {
                releaseResources(resetRuntimeState = true)
                stopForegroundCompat()
                stopSelf()
            }

            VpnController.ACTION_START, VpnController.ACTION_RESTART -> {
                val restart = action == VpnController.ACTION_RESTART
                if (!restart && RuntimeState.runtime.value.phase == VpnPhase.RUNNING) {
                    // Already connected; repeated start is a no-op.
                    return START_NOT_STICKY
                }
                RuntimeState.updateRuntime { current ->
                    if (restart || current.phase == VpnPhase.RUNNING) VpnRuntime(
                        phase = VpnPhase.STARTING,
                        profileName = current.profileName,
                        message = if (restart) "Switching profile…" else "Starting tunnel…",
                    ) else current.copy(
                        phase = VpnPhase.STARTING,
                        message = if (restart) "Switching profile…" else "Starting tunnel…",
                        error = "",
                    )
                }
                startForegroundCompat(
                    buildNotification(
                        "Connecting…",
                        RuntimeState.runtime.value.profileName.takeIf { it.isNotBlank() }?.let { "Profile: $it" } ?: "Starting tunnel",
                        showStop = false,
                    )
                )
                controlExecutor.execute { handleStart(restart) }
            }

            else -> Log.w(TAG, "Unknown action: $action")
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        controlExecutor.execute {
            releaseResources(resetRuntimeState = true)
            stopForegroundCompat()
            stopSelf()
        }
        super.onRevoke()
    }

    override fun onDestroy() {
        // If the system destroys the service while connected, tear everything
        // down in the background. Preserve ERROR state so the UI can still show
        // the failure reason.
        try {
            controlExecutor.execute { releaseResources(resetRuntimeState = true) }
        } catch (_: Throwable) {
            releaseResources(resetRuntimeState = true)
        }
        controlExecutor.shutdown()
        poller.shutdownNow()
        super.onDestroy()
    }

    // -----------------------------------------------------------------------
    // Lifecycle (all called on controlExecutor)
    // -----------------------------------------------------------------------

    private fun handleStart(restart: Boolean) {
        releaseResources(resetRuntimeState = false)
        if (!restart && RuntimeState.runtime.value.phase == VpnPhase.RUNNING) return
        val store = ProfileStore.getInstance(this)
        val profile = store.activeProfile()
        RuntimeState.setRuntime(
            VpnRuntime(
                phase = VpnPhase.STARTING,
                profileId = profile.id,
                profileName = profile.name,
                message = "Validating profile…",
            )
        )
        updateNotification("Connecting…", "Profile: ${profile.name}", showStop = false)

        val validationError = HevConfig.validate(profile)
        if (validationError != null) {
            failStart(profile, validationError)
            return
        }

        updateNotification("Connecting…", "Starting shared resolver pool and clones…", showStop = false)
        val startInfo = EngineBridge.start(EngineConfigBuilder.engineConfig(profile), this)
            .getOrElse { error ->
                failStart(profile, "Core failed to start: ${error.messageOr()}")
                return
            }
        val socksPort = startInfo.int("socksPort")
        val listenAddr = startInfo.str("listenAddr")
        if (socksPort !in 1..65535) {
            failStart(profile, "Core started without a usable SOCKS balancer port.")
            return
        }
        RuntimeState.updateRuntime {
            it.copy(
                message = "Establishing TUN interface…",
                listenAddr = listenAddr,
                socksPort = socksPort,
            )
        }

        val fd = try {
            buildTun(profile)
        } catch (t: Throwable) {
            failStart(profile, "Could not establish TUN: ${t.messageOr()}")
            return
        }
        if (fd == null) {
            failStart(profile, "VPN permission was not granted. Tap Connect and allow the VPN request.")
            return
        }
        tunFd = fd

        val yamlFile = File(filesDir, "hev-config.yml")
        val hevOk = try {
            yamlFile.writeText(HevConfig.buildYaml(profile, socksPort))
            hevConfigFile = yamlFile
            TProxyService.TProxyStartService(yamlFile.absolutePath, fd.fd)
        } catch (t: Throwable) {
            Log.e(TAG, "HEV start threw: ${t.messageOr()}")
            false
        }
        if (!hevOk) {
            failStart(profile, "hev-socks5-tunnel failed to start. Check that the native libraries match this device ABI.")
            return
        }
        hevStarted = true

        val startedAt = System.currentTimeMillis()
        RuntimeState.setRuntime(
            VpnRuntime(
                phase = VpnPhase.RUNNING,
                profileId = profile.id,
                profileName = profile.name,
                message = "Connected",
                startedAtMs = startedAt,
                listenAddr = listenAddr,
                socksPort = socksPort,
                tunEstablished = true,
                hevRunning = true,
                mtu = profile.tun.mtu,
                ipv4Address = profile.tun.ipv4Address,
                ipv6Address = if (profile.tun.ipv6LeakProtection) profile.tun.ipv6Address else "",
                dnsAddress = profile.tun.dnsServers().joinToString(", "),
                splitMode = profile.tun.splitTunnelMode,
            )
        )
        updateNotification(
            "SharedPool DNSTT · ${profile.name}",
            "Connected · measuring throughput…",
            showStop = true,
        )
        startPoller()
        Log.i(TAG, "Tunnel started (socksPort=$socksPort, mtu=${profile.tun.mtu})")
    }

    private fun buildTun(profile: Profile): ParcelFileDescriptor? {
        val tun = profile.tun
        val builder = Builder()
            .setSession("SharedPool DNSTT")
            .setMtu(tun.mtu)
            .addAddress(tun.ipv4Address, 30)
            .addRoute("0.0.0.0", 0)
            .setConfigureIntent(configureIntent())
        // HEV mapdns mode uses the synthetic virtual DNS address. Standard
        // mode skips mapdns and hands Android real DNS servers (8.8.8.8 and
        // 8.8.4.4 by default); their packets still travel inside the tunnel.
        tun.dnsServers().forEach { builder.addDnsServer(it) }

        if (tun.ipv6LeakProtection) {
            // Capture the entire IPv6 address space inside the tunnel. HEV
            // handles IPv6 over the same SOCKS5 data path, so nothing leaks.
            builder.addAddress(tun.ipv6Address, 64)
            builder.addRoute("::", 0)
        }
        when (tun.splitTunnelMode) {
            TunSettings.SPLIT_ALLOW -> tun.splitPackages.forEach { pkg ->
                runCatching { builder.addAllowedApplication(pkg) }
            }
            TunSettings.SPLIT_DISALLOW -> tun.splitPackages.forEach { pkg ->
                // Never disallow our own package: protected underlay sockets and
                // loopback traffic belong to this app.
                if (pkg != packageName) runCatching { builder.addDisallowedApplication(pkg) }
            }
        }
        return builder.establish()
    }

    private fun failStart(profile: Profile, message: String) {
        releaseResources(resetRuntimeState = false)
        RuntimeState.setRuntime(
            VpnRuntime(
                phase = VpnPhase.ERROR,
                profileId = profile.id,
                profileName = profile.name,
                message = "Connection failed",
                error = message,
            )
        )
        Log.w(TAG, "Start failed: $message")
        stopForegroundCompat()
        stopSelf()
    }

    /** Releases HEV, TUN and the Go core. Idempotent. */
    private fun releaseResources(resetRuntimeState: Boolean) {
        synchronized(lifecycleLock) {
            stopPoller()
            if (hevStarted) {
                runCatching { TProxyService.TProxyStopService() }
                    .onFailure { Log.w(TAG, "HEV stop: ${it.messageOr()}") }
                hevStarted = false
            }
            tunFd?.let { fd -> runCatching { fd.close() } }
            tunFd = null
            hevConfigFile?.let { runCatching { it.delete() } }
            hevConfigFile = null
            if (EngineBridge.isRunning()) {
                EngineBridge.stop().onFailure { Log.w(TAG, "Core stop: ${it.messageOr()}") }
            }
            RuntimeState.setTelemetry(null)
            lastRate = null
            if (resetRuntimeState && RuntimeState.runtime.value.phase != VpnPhase.ERROR) {
                RuntimeState.setRuntime(VpnRuntime(phase = VpnPhase.STOPPED))
            }
        }
    }

    // -----------------------------------------------------------------------
    // Telemetry poller and foreground notification
    // -----------------------------------------------------------------------

    private fun startPoller() {
        stopPoller()
        lastRate = null
        pollTask = poller.scheduleWithFixedDelay({ pollOnce() }, 250L, 1000L, TimeUnit.MILLISECONDS)
    }

    private fun stopPoller() {
        pollTask?.cancel(false)
        pollTask = null
    }

    private fun pollOnce() {
        if (RuntimeState.runtime.value.phase != VpnPhase.RUNNING) return
        val telemetry = EngineBridge.telemetry() ?: return
        if (!telemetry.running) return
        RuntimeState.setTelemetry(telemetry)
        notifyTelemetry(telemetry)
    }

    private fun notifyTelemetry(t: Telemetry) {
        val nowMono = SystemClock.elapsedRealtime()
        val prev = lastRate
        val txRate: Double
        val rxRate: Double
        if (prev == null || nowMono <= prev.elapsedMs) {
            txRate = 0.0
            rxRate = 0.0
        } else {
            val seconds = (nowMono - prev.elapsedMs) / 1000.0
            txRate = ((t.aggregate.txBytes - prev.tx).coerceAtLeast(0L)) / seconds
            rxRate = ((t.aggregate.rxBytes - prev.rx).coerceAtLeast(0L)) / seconds
        }
        lastRate = RateSample(t.aggregate.txBytes, t.aggregate.rxBytes, nowMono)

        val profileName = RuntimeState.runtime.value.profileName.ifBlank { "Profile" }
        val up = t.clones.count { it.state == "connected" }
        val text = buildString {
            append("↓ ").append(formatBitsPerSecond(rxRate))
            append("  ↑ ").append(formatBitsPerSecond(txRate))
            append(" · ").append(t.aggregate.activeRelays).append(" relays")
            append(" · ").append(up).append('/').append(t.clones.size).append(" clones")
        }
        updateNotification("SharedPool DNSTT · $profileName", text, showStop = true)
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_vpn_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.channel_vpn_description)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    private fun configureIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(this, 1, intent, pendingFlags())
    }

    private fun stopPendingIntent(): PendingIntent {
        val intent = Intent(this, DnsttVpnService::class.java).setAction(VpnController.ACTION_STOP)
        return PendingIntent.getService(this, 2, intent, pendingFlags())
    }

    private fun pendingFlags(): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    private fun buildNotification(title: String, text: String?, showStop: Boolean): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            pendingFlags(),
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_vpn)
            .setContentTitle(title)
            .setContentText(text ?: "")
            .setStyle(NotificationCompat.BigTextStyle().bigText(text ?: ""))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(contentIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (showStop) {
            builder.addAction(0, getString(R.string.notification_stop), stopPendingIntent())
        }
        return builder.build()
    }

    private fun updateNotification(title: String, text: String?, showStop: Boolean) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID, buildNotification(title, text, showStop))
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        stopForeground(Service.STOP_FOREGROUND_REMOVE)
    }

    companion object {
        private const val TAG = "DnsttVpn"
        private const val CHANNEL_ID = "sharedpool_vpn"
        private const val NOTIF_ID = 1001
    }
}
