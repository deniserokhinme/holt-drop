package dev.erokhin.holt.drop.ble

import java.util.UUID

/**
 * Nearby's "Weave" socket over GATT: packet format only, no Android.
 *
 * Every packet starts with a header byte: bit 7 = control, bits 6–4 = counter (mod 8). Data
 * packets add bit 3 = first and bit 2 = last packet of a message; control packets carry a command
 * in bits 3–0. A data message is [SERVICE_HASH][4-byte length][Quick Share frame]; messages that
 * start with 00 00 00 are socket control (introduction, disconnection).
 * (google/nearby internal/weave.)
 */
internal object Weave {
    /** The phone writes its packets here. */
    val CLIENT_TX: UUID = UUID.fromString("00000100-0004-1000-8000-001a11000101")
    /** We send ours as notifications here. */
    val SERVER_TX: UUID = UUID.fromString("00000100-0004-1000-8000-001a11000102")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val MIN_PACKET = 20
    const val MAX_PACKET = 509
    const val MAX_MESSAGE = 5 * 1024 * 1024 + 7

    const val CMD_CONNECTION_REQUEST = 0
    const val CMD_CONNECTION_CONFIRM = 1
    const val CMD_ERROR = 2

    private const val CONTROL = 0x80
    private const val FIRST = 0x08
    private const val LAST = 0x04

    /** SHA-256("NearbySharing")[0..3]: prefix of every data message on the socket. */
    val SERVICE_HASH = byteArrayOf(0xFC.toByte(), 0x9F.toByte(), 0x5E)

    /** Socket control frame DISCONNECTION for "NearbySharing", as a message. */
    val SOCKET_DISCONNECT = byteArrayOf(0, 0, 0, 0x08, 0x02, 0x1A, 0x05, 0x0A, 0x03, 0xFC.toByte(), 0x9F.toByte(), 0x5E)

    private fun header(packet: ByteArray) = packet[0].toInt() and 0xFF

    fun isControl(packet: ByteArray) = header(packet) and CONTROL != 0
    fun command(packet: ByteArray) = header(packet) and 0x0F
    fun isFirst(packet: ByteArray) = header(packet) and FIRST != 0
    fun isLast(packet: ByteArray) = header(packet) and LAST != 0

    /** ConnectionRequest: [hdr][min version 2][max version 2][max packet size 2][…]. */
    fun agreedPacketSize(request: ByteArray): Int {
        val theirs = if (request.size >= 7) ((request[5].toInt() and 0xFF) shl 8) or (request[6].toInt() and 0xFF) else 0
        return if (theirs in MIN_PACKET..MAX_PACKET) theirs else MAX_PACKET
    }

    /** ConnectionConfirm: [hdr][version 2 = 1][packet size 2]. */
    fun connectionConfirm(counter: Int, packetSize: Int): ByteArray = byteArrayOf(
        (CONTROL or ((counter and 7) shl 4) or CMD_CONNECTION_CONFIRM).toByte(),
        0, 1,
        (packetSize shr 8).toByte(), packetSize.toByte(),
    )

    /** Cuts [message] into data packets of at most [packetSize] bytes, counters from [firstCounter]. */
    fun split(message: ByteArray, firstCounter: Int, packetSize: Int): List<ByteArray> {
        val chunk = packetSize - 1
        val packets = ArrayList<ByteArray>()
        var offset = 0
        var counter = firstCounter
        do {
            val end = minOf(message.size, offset + chunk)
            var hdr = (counter and 7) shl 4
            if (offset == 0) hdr = hdr or FIRST
            if (end == message.size) hdr = hdr or LAST
            packets += byteArrayOf(hdr.toByte()) + message.copyOfRange(offset, end)
            counter++
            offset = end
        } while (offset < message.size)
        return packets
    }

    /** The Quick Share bytes of a complete data message, or null for socket control. */
    fun payloadOf(message: ByteArray): ByteArray? =
        if (message.size > 3 && message.copyOfRange(0, 3).contentEquals(SERVICE_HASH)) message.copyOfRange(3, message.size) else null
}
