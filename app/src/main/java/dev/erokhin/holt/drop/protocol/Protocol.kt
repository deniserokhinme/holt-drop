package dev.erokhin.holt.drop.protocol

import dev.erokhin.holt.drop.quickshare.QuickShareListener
import dev.erokhin.holt.drop.quickshare.RemoteDeviceType
import dev.erokhin.holt.drop.send.Outgoing
import dev.erokhin.holt.drop.send.Progress
import dev.erokhin.holt.drop.send.SendResult
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A way phones and the TV talk: Quick Share, LocalSend. Each has a [Server] (receiving, always on
 * in the service) and a [Client] (finding devices and sending, while the send window is open).
 * Both know the TV from the same [DeviceContext].
 */
interface Protocol {
    /** As shown under a device in the send window: "Quick Share", "LocalSend". */
    val name: String

    /** [listener] gets what arrives: the prompt, then the opener. */
    fun createServer(ctx: DeviceContext, listener: QuickShareListener): Server

    fun createClient(ctx: DeviceContext): Client
}

/** All protocols, in the order a device that has several is tried. */
object Protocols {
    val all: List<Protocol> = listOf(QuickShareProtocol, LocalSendProtocol)
}

/** Receiving. Started and stopped again (re-announcing after network changes, a new name, …). */
interface Server {
    /** Reads the [DeviceContext] afresh each time. Reports its state to [dev.erokhin.holt.drop.Status]. */
    fun start()

    fun stop()

    /**
     * The watchdog, every few minutes. Mends what it can by itself (Bluetooth, a port that was
     * taken); true asks for a full restart of all receivers.
     */
    fun needsRestart(): Boolean
}

/** Sending. */
interface Client {
    val protocol: Protocol

    /** Starts looking; [onChange] gets the current devices, on the main thread, again on every change. */
    fun discover(onChange: (List<Peer>) -> Unit)

    /** Stops looking. */
    fun stop()

    /**
     * Sends to one of the devices it found; blocks until done. [onPin]: a code the other side shows
     * too, if the protocol has one. [SendResult.UNREACHABLE] means the person was never asked, so
     * another protocol may still try.
     */
    fun send(peer: Peer, outgoing: Outgoing, progress: Progress, cancelled: AtomicBoolean, onPin: (String) -> Unit): SendResult

    /** Ends the send in progress (Cancel on the TV). */
    fun abort()
}

/** A device a [Client] found. */
interface Peer {
    /** Stable for this device within the protocol (endpoint ID, fingerprint). */
    val id: String
    val name: String
    val type: RemoteDeviceType
    /** Its network address: the same device over two protocols has the same one. */
    val address: String?
}
