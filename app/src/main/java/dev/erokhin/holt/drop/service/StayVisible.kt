package dev.erokhin.holt.drop.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Handler
import android.util.Log
import androidx.core.content.ContextCompat
import dev.erokhin.holt.drop.TAG

/**
 * Phones only find the TV while its mDNS record is up. It goes stale when the TV changes network
 * (new IP, Wi-Fi reconnect after standby) or when the system drops the registration. This watches
 * for those moments and calls [reannounce] (with a reason for the log); every few minutes it also
 * calls [checkHealth] so the service can look for anything else that went missing.
 */
class StayVisible(
    private val context: Context,
    private val main: Handler,
    private val reannounce: (reason: String) -> Unit,
    private val checkHealth: () -> Unit,
) {
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var lastAddresses: String? = null

    fun start() {
        watchNetwork()
        ContextCompat.registerReceiver(context, screenOn, IntentFilter(Intent.ACTION_SCREEN_ON), ContextCompat.RECEIVER_NOT_EXPORTED)
        main.postDelayed(watchdog, WATCHDOG_MS)
    }

    fun stop() {
        main.removeCallbacks(watchdog)
        main.removeCallbacks(afterWake)
        runCatching { context.unregisterReceiver(screenOn) }
        networkCallback?.let { cb -> runCatching { context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } }
        networkCallback = null
    }

    /** The TV's addresses changed: new network, or Wi-Fi came back. */
    private fun watchNetwork() {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                val addresses = lp.linkAddresses.joinToString { it.address.hostAddress ?: "" }
                main.post {
                    val previous = lastAddresses
                    lastAddresses = addresses
                    if (previous != null && previous != addresses) reannounce("network changed")
                }
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(callback) }
            .onSuccess { networkCallback = callback }
            .onFailure { Log.w(TAG, "can't watch the network", it) }
    }

    /** The TV woke from standby: Wi-Fi was likely off meanwhile. Give it a few seconds first. */
    private val screenOn = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            main.removeCallbacks(afterWake)
            main.postDelayed(afterWake, WAKE_DELAY_MS)
        }
    }

    private val afterWake = Runnable { reannounce("screen on") }

    private val watchdog = object : Runnable {
        override fun run() {
            checkHealth()
            main.postDelayed(this, WATCHDOG_MS)
        }
    }

    private companion object {
        const val WAKE_DELAY_MS = 5_000L
        const val WATCHDOG_MS = 5 * 60_000L
    }
}
