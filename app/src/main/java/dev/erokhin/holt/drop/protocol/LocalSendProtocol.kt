package dev.erokhin.holt.drop.protocol

import android.os.Handler
import android.os.Looper
import dev.erokhin.holt.drop.Status
import dev.erokhin.holt.drop.localsend.ClientIdentity
import dev.erokhin.holt.drop.localsend.LocalSendPeers
import dev.erokhin.holt.drop.localsend.LocalSendSender
import dev.erokhin.holt.drop.localsend.LocalSendServer
import dev.erokhin.holt.drop.quickshare.QuickShareListener
import dev.erokhin.holt.drop.quickshare.RemoteDeviceType
import dev.erokhin.holt.drop.send.Outgoing
import dev.erokhin.holt.drop.send.Progress
import dev.erokhin.holt.drop.send.SendResult
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** LocalSend: the receiver and sender are in `localsend/`; this ties them to the TV and the screen. */
object LocalSendProtocol : Protocol {
    override val name = "LocalSend"

    override fun createServer(ctx: DeviceContext, listener: QuickShareListener): Server = LocalSendReceiver(ctx, listener)

    override fun createClient(ctx: DeviceContext): Client = LocalSendClient(ctx)
}

/** A LocalSend app that answered lately. */
class LocalSendPeer(val peer: LocalSendPeers.Peer) : Peer {
    override val id: String get() = peer.fingerprint
    override val name: String get() = peer.alias
    override val address: String get() = peer.ip
    override val type: RemoteDeviceType
        get() = when (peer.deviceType) {
            "mobile" -> RemoteDeviceType.PHONE
            "desktop", "web" -> RemoteDeviceType.LAPTOP
            else -> RemoteDeviceType.UNKNOWN
        }
}

/** Next to Quick Share: same name, same prompt, same opener. Its failure doesn't stop Quick Share. */
private class LocalSendReceiver(private val ctx: DeviceContext, private val listener: QuickShareListener) : Server {
    private var server: LocalSendServer? = null

    override fun start() {
        val ls = LocalSendServer(
            alias = ctx.name,
            deviceModel = ctx.model,
            fingerprint = ctx.localSendFingerprint,
            listener = listener,
            downloadDir = ctx.downloadDir,
            log = ctx.log,
        )
        try {
            ls.start()
            server = ls
            Status.update { it.copy(localSend = "port ${LocalSendServer.PORT}") }
        } catch (e: Exception) {
            ctx.log.log("LocalSend receiver not started: $e")
            ls.stop()
            Status.update { it.copy(localSend = "off: ${e.message ?: e}") }
        }
    }

    override fun stop() {
        server?.stop()
        server = null
    }

    /** Port 53317 was taken (e.g. by a LocalSend app on the TV): try again, on its own. */
    override fun needsRestart(): Boolean {
        if (server == null) start()
        return false
    }
}

/**
 * Finds open LocalSend apps (they answer the TV's announcement, which the receiver sends) and
 * sends to them. Needs the receiver running.
 */
private class LocalSendClient(private val ctx: DeviceContext) : Client {
    override val protocol: Protocol get() = LocalSendProtocol

    private val main = Handler(Looper.getMainLooper())
    private var onChange: ((List<Peer>) -> Unit)? = null
    @Volatile private var current: LocalSendSender? = null

    /** Apps answer an announcement; ask again every few seconds (new ones, gone ones). */
    private val rescan = object : Runnable {
        override fun run() {
            LocalSendPeers.scan()
            publish()
            main.postDelayed(this, RESCAN_MS)
        }
    }

    override fun discover(onChange: (List<Peer>) -> Unit) {
        this.onChange = onChange
        if (!LocalSendPeers.scan()) ctx.log.log("Send: LocalSend isn't running yet")
        LocalSendPeers.addListener(listener)
        rescan.run()
    }

    override fun stop() {
        main.removeCallbacks(rescan)
        LocalSendPeers.removeListener(listener)
        onChange = null
    }

    /** One instance, so this window removes exactly what it added. */
    private val listener: () -> Unit = ::publish

    private fun publish() {
        onChange?.invoke(LocalSendPeers.recent(FRESH_MS).map(::LocalSendPeer))
    }

    override fun send(peer: Peer, outgoing: Outgoing, progress: Progress, cancelled: AtomicBoolean, onPin: (String) -> Unit): SendResult {
        val p = (peer as LocalSendPeer).peer
        // LocalSend apps over HTTPS want a certificate from the sender (mutual TLS).
        val client = if (p.https) ClientIdentity.get(ctx.log) else null
        val sender = LocalSendSender(ourInfo(), ctx.log, client)
        current = sender
        return try {
            sender.send(p, outgoing, progress, cancelled)
        } finally {
            current = null
        }
    }

    override fun abort() {
        current?.abort()
    }

    /** How the TV introduces itself to a LocalSend app (as in its announcements). */
    private fun ourInfo() = JSONObject().apply {
        put("alias", ctx.name)
        put("version", LocalSendServer.PROTOCOL_VERSION)
        put("deviceModel", ctx.model)
        put("deviceType", "desktop")
        put("fingerprint", ctx.localSendFingerprint)
        put("port", LocalSendServer.PORT)
        put("protocol", "http")
        put("download", false)
    }

    private companion object {
        const val RESCAN_MS = 4_000L
        /** Apps that answered lately; a closed one drops out after this. */
        const val FRESH_MS = 15_000L
    }
}
