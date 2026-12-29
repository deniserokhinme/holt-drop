package dev.erokhin.holt.drop.localsend

import android.os.Handler
import android.os.Looper
import org.json.JSONObject

/**
 * LocalSend devices the TV has heard from: their announcements over multicast and their answers
 * to ours (POST /register). Used when the TV sends. Filled by [LocalSendDiscovery] and
 * [LocalSendServer], which run in the service; [scan] asks them to announce the TV again.
 */
object LocalSendPeers {
    data class Peer(
        val alias: String,
        val ip: String,
        val port: Int,
        val https: Boolean,
        val fingerprint: String,
        /** "mobile", "desktop", "web", "headless", "server" or null. */
        val deviceType: String?,
        val deviceModel: String?,
        val seen: Long,
    )

    private val peers = LinkedHashMap<String, Peer>()
    private val main = Handler(Looper.getMainLooper())

    /** Told on the main thread whenever a device appears or changes (each open send window). */
    private val listeners = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: () -> Unit) {
        listeners -= listener
    }

    /** Set by the running discovery: sends our announcement. */
    @Volatile internal var announce: (() -> Unit)? = null

    /** Announces the TV, so LocalSend apps that are open answer. False when LocalSend isn't running. */
    fun scan(): Boolean {
        val send = announce ?: return false
        Thread { send() }.start()
        return true
    }

    /** Devices heard within [maxAgeMs]. */
    @Synchronized
    fun recent(maxAgeMs: Long): List<Peer> {
        val since = System.currentTimeMillis() - maxAgeMs
        return peers.values.filter { it.seen >= since }
    }

    internal fun seen(json: JSONObject, ip: String) {
        val fingerprint = json.optString("fingerprint").ifEmpty { return }
        val peer = Peer(
            alias = json.optString("alias").ifBlank { ip },
            ip = ip,
            port = json.optInt("port", LocalSendServer.PORT),
            https = json.optString("protocol", "https") != "http",
            fingerprint = fingerprint,
            deviceType = json.optString("deviceType").takeIf { !json.isNull("deviceType") && it.isNotEmpty() },
            deviceModel = json.optString("deviceModel").takeIf { !json.isNull("deviceModel") && it.isNotEmpty() },
            seen = System.currentTimeMillis(),
        )
        val changed = synchronized(this) {
            // Long-gone devices (or ones that announce under ever new fingerprints) don't pile up.
            peers.values.removeAll { it.seen < peer.seen - FORGET_MS }
            val old = peers.put(fingerprint, peer)
            old == null || old.copy(seen = 0) != peer.copy(seen = 0)
        }
        if (changed) main.post { listeners.forEach { it() } }
    }

    private const val FORGET_MS = 10 * 60 * 1000L
}
