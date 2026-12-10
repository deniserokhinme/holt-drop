package dev.erokhin.holt.drop.ble

import dev.erokhin.holt.drop.quickshare.LanUpgrade
import dev.erokhin.holt.drop.quickshare.QsLogger
import dev.erokhin.holt.drop.quickshare.QsTransport
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One phone's GATT connection, as the Weave socket needs it. */
internal interface GattLink {
    val address: String

    /** Largest packet the link carries right now (ATT MTU − 3). */
    val packetSize: Int

    /** Hands one packet to the Bluetooth stack as a notification. */
    fun notify(packet: ByteArray): Outcome

    enum class Outcome { QUEUED, BUSY, GONE }
}

/**
 * One phone's Weave socket, seen by the Quick Share connection as a pair of byte streams.
 *
 * Incoming packets ([onDataPacket]) are put back together into messages and fed to [input].
 * Outgoing frames are cut into packets and sent one at a time by a sender thread, which waits for
 * the stack's "sent" callback ([onSent]) before the next one.
 *
 * Packets go out as notifications, even to a phone that subscribed for indications: while a phone
 * is writing file data it stops confirming indications, and an unconfirmed indication kills the
 * link after 30 s (ATT timeout). Notifications need no confirmation, and the link layer still
 * delivers them reliably.
 */
internal class WeaveSession(
    private val link: GattLink,
    private val agreedSize: Int,
    private val log: QsLogger,
    private val onLinkLost: (WeaveSession) -> Unit,
) : QsTransport {

    /** Quick Share still uses the socket (not closed, link not lost). */
    @Volatile var open = true
        private set

    /** The Bluetooth connection is there; packets can still go out. */
    @Volatile private var linkUp = true

    private val inbound = QueueInputStream()
    private val assembling = ByteArrayOutputStream()
    private val outbound = LinkedBlockingQueue<ByteArray>()
    private val sent = Semaphore(0)
    private var counter = 0

    val address: String get() = link.address

    override val input: InputStream = inbound
    override val output: OutputStream = FrameOutputStream { frame -> sendMessage(Weave.SERVICE_HASH + frame) }
    override val description get() = "Bluetooth ${link.address}"
    override val sendsKeepAlive = false
    override fun offerUpgrade(): LanUpgrade? = LanUpgrade.start(log)

    init {
        thread(name = "weave-send", isDaemon = true) { pump() }
    }

    // region Sending

    @Synchronized
    fun sendConfirm() {
        outbound += Weave.connectionConfirm(counter++, agreedSize)
    }

    @Synchronized
    private fun sendMessage(message: ByteArray) {
        val packetSize = minOf(agreedSize, link.packetSize).coerceAtLeast(Weave.MIN_PACKET)
        val packets = Weave.split(message, counter, packetSize)
        counter += packets.size
        outbound.addAll(packets)
    }

    /** The stack has sent the last packet. */
    fun onSent() {
        sent.release()
    }

    /** Sender thread: runs until the link is gone, or the socket is closed and everything went out. */
    private fun pump() {
        while (linkUp) {
            val packet = outbound.poll(1, TimeUnit.SECONDS)
            if (packet == null) {
                if (open) continue else break
            }
            if (!deliver(packet)) {
                linkLost()
                break
            }
        }
    }

    /**
     * While the phone pours file data in, the TV's stack often answers "busy" for a moment: retry.
     * A packet that was queued is never sent twice; a missing "sent" callback only slows us down.
     */
    private fun deliver(packet: ByteArray): Boolean {
        val deadline = System.currentTimeMillis() + BUSY_DEADLINE_MS
        var attempts = 0
        while (linkUp) {
            sent.drainPermits()
            attempts++
            when (link.notify(packet)) {
                GattLink.Outcome.QUEUED -> {
                    val confirmed = sent.tryAcquire(SENT_WAIT_S, TimeUnit.SECONDS)
                    when {
                        !linkUp -> Unit
                        !confirmed -> log.log("ble: no 'sent' from the stack for ${link.address} after ${SENT_WAIT_S}s, carrying on")
                        attempts > 3 -> log.log("ble: packet went out after $attempts tries")
                    }
                    return true
                }
                GattLink.Outcome.GONE -> return false
                GattLink.Outcome.BUSY -> {
                    if (System.currentTimeMillis() > deadline) {
                        log.log("ble: stack busy, couldn't send to ${link.address} ($attempts tries)")
                        return false
                    }
                    Thread.sleep(BUSY_RETRY_MS)
                }
            }
        }
        return false
    }

    // endregion

    // region Receiving

    @Synchronized
    fun onDataPacket(packet: ByteArray) {
        if (!open) return
        if (Weave.isFirst(packet)) assembling.reset()
        assembling.write(packet, 1, packet.size - 1)
        if (assembling.size() > Weave.MAX_MESSAGE) {
            log.log("ble: oversized Weave message, dropped")
            assembling.reset()
            return
        }
        if (Weave.isLast(packet)) {
            val message = assembling.toByteArray()
            assembling.reset()
            Weave.payloadOf(message)?.let(inbound::push) // else: socket control, nothing to do
        }
    }

    // endregion

    /** The Bluetooth link is gone: end the stream and stop sending. */
    fun linkLost() {
        if (!linkUp) return
        linkUp = false
        open = false
        inbound.end()
        outbound.clear()
        sent.release()
        onLinkLost(this)
    }

    /** Quick Share is done with Bluetooth (finished, or moved to Wi-Fi): say goodbye, let packets drain. */
    override fun close() {
        if (!open) return
        sendMessage(Weave.SOCKET_DISCONNECT)
        open = false
        inbound.end()
    }

    private companion object {
        /** How long to keep retrying while the stack answers "busy". */
        const val BUSY_DEADLINE_MS = 60_000L
        const val BUSY_RETRY_MS = 40L
        const val SENT_WAIT_S = 5L
    }
}
