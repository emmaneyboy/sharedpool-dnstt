package com.sharedpool.dnstt.vpn

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.sharedpool.dnstt.data.ProfileStore

/** Starts/stops/restarts DnsttVpnService from UI code. */
object VpnController {
    const val ACTION_START = "com.sharedpool.dnstt.action.START"
    const val ACTION_STOP = "com.sharedpool.dnstt.action.STOP"
    const val ACTION_RESTART = "com.sharedpool.dnstt.action.RESTART"

    fun start(context: Context) {
        val intent = Intent(context, DnsttVpnService::class.java).setAction(ACTION_START)
        ContextCompat.startForegroundService(context, intent)
    }

    fun stop(context: Context) {
        val intent = Intent(context, DnsttVpnService::class.java).setAction(ACTION_STOP)
        // The service is already foreground while connected; if it is not
        // running, startService is still safe because onCreate immediately
        // enters the foreground before processing the stop.
        context.startService(intent)
    }

    fun restart(context: Context) {
        val intent = Intent(context, DnsttVpnService::class.java).setAction(ACTION_RESTART)
        ContextCompat.startForegroundService(context, intent)
    }

    /**
     * Makes [profileId] active. If a tunnel is active or starting it is
     * restarted onto the new profile; otherwise only the stored selection
     * changes.
     */
    fun switchProfile(context: Context, store: ProfileStore, profileId: String) {
        if (!store.setActive(id = profileId)) return
        if (RuntimeState.runtime.value.active) {
            restart(context)
        }
    }
}
