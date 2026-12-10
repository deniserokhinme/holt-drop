package dev.erokhin.holt.drop.quickshare

import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

/**
 * What a Quick Share connection runs over. Frames are the usual 4-byte length + bytes on both
 * streams. Wi-Fi LAN is a TCP socket; Bluetooth LE is a Weave/GATT bridge that can move the
 * connection to Wi-Fi halfway through ([LanUpgrade]).
 */
interface QsTransport {
    val input: InputStream
    val output: OutputStream
    val description: String
    fun close()

    /**
     * Whether to send our own KEEP_ALIVE every 10 s. Over Bluetooth we only answer the phone's,
     * to keep the TV's outgoing traffic out of the way while the phone sends file data.
     */
    val sendsKeepAlive: Boolean get() = true

    /** Bluetooth only: start listening on Wi-Fi and return what to tell the phone, or null. */
    fun offerUpgrade(): LanUpgrade? = null
}

class SocketTransport(private val socket: Socket) : QsTransport {
    override val input: InputStream = socket.getInputStream()
    override val output: OutputStream = socket.getOutputStream()
    override val description: String get() = socket.remoteSocketAddress.toString()
    override fun close() {
        runCatching { socket.close() }
    }
}
