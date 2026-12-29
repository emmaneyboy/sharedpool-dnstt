package com.sharedpool.dnstt.vpn

import com.sharedpool.dnstt.core.Telemetry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class VpnPhase {
    STOPPED,
    STARTING,
    RUNNING,
    STOPPING,
    ERROR,
}

/** Observable lifecycle/status of the foreground VpnService. */
data class VpnRuntime(
    val phase: VpnPhase = VpnPhase.STOPPED,
    val profileId: String = "",
    val profileName: String = "",
    val message: String = "",
    val error: String = "",
    val startedAtMs: Long = 0L,
    val listenAddr: String = "",
    val socksPort: Int = 0,
    val tunEstablished: Boolean = false,
    val hevRunning: Boolean = false,
    val mtu: Int = 0,
    val ipv4Address: String = "",
    val ipv6Address: String = "",
    val dnsAddress: String = "",
    val splitMode: String = "off",
) {
    val active: Boolean get() = phase == VpnPhase.RUNNING || phase == VpnPhase.STARTING
}

/**
 * Process-wide state shared by the VpnService, foreground notification poller
 * and Compose UI. The service owns all writes; screens only collect.
 */
object RuntimeState {
    private val _runtime = MutableStateFlow(VpnRuntime())
    val runtime: StateFlow<VpnRuntime> = _runtime.asStateFlow()

    private val _telemetry = MutableStateFlow<Telemetry?>(null)
    val telemetry: StateFlow<Telemetry?> = _telemetry.asStateFlow()

    fun setRuntime(value: VpnRuntime) {
        _runtime.value = value
    }

    fun updateRuntime(transform: (VpnRuntime) -> VpnRuntime) {
        _runtime.value = transform(_runtime.value)
    }

    fun setTelemetry(value: Telemetry?) {
        _telemetry.value = value
    }
}
