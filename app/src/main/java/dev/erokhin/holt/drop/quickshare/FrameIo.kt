package dev.erokhin.holt.drop.quickshare

import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.OfflineFrame
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket

/**
 * Length-prefixed frames (4-byte big-endian length + bytes) over a [QsTransport].
 *
 * Once [startEncryption] is called, [send] wraps offline frames in SecureMessage. All writes share
 * one lock so the encryption sequence matches the order on the wire. [switchTo] moves both streams
 * to another socket (bandwidth upgrade); reads happen on one thread, the connection's.
 */
internal class FrameIo(transport: QsTransport) {
    @Volatile private var input = DataInputStream(BufferedInputStream(transport.input))
    @Volatile private var output = DataOutputStream(BufferedOutputStream(transport.output))
    @Volatile private var secure: SecureChannel? = null
    private val writeLock = Any()

    fun readFrame(): ByteArray {
        val length = input.readInt()
        if (length < 0 || length > MAX_FRAME_LENGTH) throw QuickShareProtocolException("Bad frame length $length")
        return ByteArray(length).also { input.readFully(it) }
    }

    fun startEncryption(channel: SecureChannel) {
        secure = channel
    }

    fun decrypt(frame: ByteArray): ByteArray =
        (secure ?: throw QuickShareProtocolException("Encrypted frame before the handshake finished")).decrypt(frame)

    /** An offline frame, encrypted once [startEncryption] was called. */
    fun send(frame: OfflineFrame) = synchronized(writeLock) {
        val bytes = frame.toByteArray()
        write(secure?.encrypt(bytes) ?: bytes)
    }

    /** Raw frame bytes, as they are (handshake messages). */
    fun write(frame: ByteArray) = synchronized(writeLock) {
        output.writeInt(frame.size)
        output.write(frame)
        output.flush()
    }

    fun switchTo(socket: Socket) {
        synchronized(writeLock) {
            output.flush()
            output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
        }
        input = DataInputStream(BufferedInputStream(socket.getInputStream()))
    }

    companion object {
        const val MAX_FRAME_LENGTH = 5 * 1024 * 1024
    }
}
