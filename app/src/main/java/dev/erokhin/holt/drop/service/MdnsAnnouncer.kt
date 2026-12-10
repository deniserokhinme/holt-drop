package dev.erokhin.holt.drop.service

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.util.Log
import dev.erokhin.holt.drop.TAG
import dev.erokhin.holt.drop.quickshare.Advertisement

/**
 * Publishes the Quick Share record over mDNS (NsdManager). Main thread only.
 *
 * Unregistering is asynchronous. Registering the same name again before it finishes makes NSD
 * rename the new record or leaves the old one behind, and phones show the TV twice. So a new
 * [announce] during [withdraw] waits for onServiceUnregistered (or [UNREGISTER_TIMEOUT_MS]).
 */
class MdnsAnnouncer(
    private val nsd: NsdManager,
    private val main: Handler,
    /** The name the record went up under, or null when it is gone. */
    private val onRegistered: (String?) -> Unit,
    private val onFailed: (String) -> Unit,
) {
    private var registration: NsdManager.RegistrationListener? = null
    private var registeredName: String? = null
    private var unregistering = false
    private var pending: Advertisement? = null
    private val unregisterTimeout = Runnable { unregistered() }

    /** Asked to be up, settled, but no record: the system dropped it. */
    val lost: Boolean get() = registration != null && !unregistering && registeredName == null

    fun announce(ad: Advertisement) {
        if (unregistering) {
            pending = ad
            return
        }
        val info = NsdServiceInfo().apply {
            serviceName = ad.serviceName
            serviceType = ad.serviceType
            port = ad.port
            ad.txt.forEach { (key, value) -> setAttribute(key, value) }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(registered: NsdServiceInfo) {
                Log.i(TAG, "mDNS registered as ${registered.serviceName} ${ad.serviceType}:${ad.port}")
                if (registered.serviceName != ad.serviceName) {
                    // NSD renamed us because of a conflict; phones can't parse the new name.
                    Log.w(TAG, "Service name changed from ${ad.serviceName}; restart the service")
                }
                main.post {
                    // A late callback for a record we already withdrew doesn't count.
                    if (registration === this) {
                        registeredName = registered.serviceName
                        onRegistered(registered.serviceName)
                    }
                }
            }

            override fun onRegistrationFailed(failed: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "mDNS registration failed: $errorCode")
                main.post { onFailed("mDNS registration failed ($errorCode)") }
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                main.post { unregistered() }
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS unregistration failed: $errorCode")
                main.post { unregistered() }
            }
        }
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        registration = listener
    }

    fun withdraw() {
        registration?.let { listener ->
            unregistering = runCatching { nsd.unregisterService(listener) }.isSuccess
            if (unregistering) main.postDelayed(unregisterTimeout, UNREGISTER_TIMEOUT_MS)
        }
        registration = null
        registeredName = null
        pending = null
        onRegistered(null)
    }

    private fun unregistered() {
        if (!unregistering) return
        unregistering = false
        main.removeCallbacks(unregisterTimeout)
        pending?.let {
            pending = null
            announce(it)
        }
    }

    private companion object {
        const val UNREGISTER_TIMEOUT_MS = 3000L
    }
}
