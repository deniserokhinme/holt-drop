package dev.erokhin.holt.drop.quickshare

import java.util.Base64

/** Everything the receiver needs to publish over mDNS so phones list it in Quick Share. */
data class Advertisement(
    val serviceType: String,
    val serviceName: String,
    val port: Int,
    val txt: Map<String, String>,
)

object QsAdvertising {
    /** "_FC9F5ED42C8A" = first 6 bytes of SHA256("NearbySharing"). */
    const val SERVICE_TYPE = "_FC9F5ED42C8A._tcp"

    const val DEVICE_TYPE_UNKNOWN = 0
    const val DEVICE_TYPE_PHONE = 1
    const val DEVICE_TYPE_TABLET = 2
    const val DEVICE_TYPE_LAPTOP = 3

    private val base64Url = Base64.getUrlEncoder().withoutPadding()
    private const val ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"

    fun newEndpointId(): String {
        val bytes = QsCrypto.randomBytes(4)
        return String(CharArray(4) { ALPHABET[(bytes[it].toInt() and 0xFF) % ALPHABET.length] })
    }

    /** 0x23 (PCP), 4-byte endpoint ID, 3-byte service ID FC 9F 5E, two zero bytes; base64url. */
    fun serviceName(endpointId: String): String {
        require(endpointId.length == 4) { "Endpoint ID must be 4 ASCII chars" }
        val bytes = byteArrayOf(0x23) +
            endpointId.toByteArray(Charsets.US_ASCII) +
            byteArrayOf(0xFC.toByte(), 0x9F.toByte(), 0x5E, 0, 0)
        return base64Url.encodeToString(bytes)
    }

    /**
     * Endpoint info: 1 bit-field byte (device type in bits 1..3, visible), 16 random bytes,
     * then the UTF-8 name prefixed with its length.
     */
    fun endpointInfo(name: String, deviceType: Int, randomPart: ByteArray = QsCrypto.randomBytes(16)): ByteArray {
        require(randomPart.size == 16)
        val nameBytes = truncateUtf8(name, 255)
        return byteArrayOf(((deviceType and 7) shl 1).toByte()) +
            randomPart +
            byteArrayOf(nameBytes.size.toByte()) +
            nameBytes
    }

    fun txtRecordValue(endpointInfo: ByteArray): String = base64Url.encodeToString(endpointInfo)

    fun parseEndpointInfo(data: ByteArray): RemoteDevice {
        if (data.isEmpty()) return RemoteDevice(null, RemoteDeviceType.UNKNOWN)
        val type = RemoteDeviceType.fromRaw((data[0].toInt() and 0x0E) shr 1)
        val hasName = (data[0].toInt() and 0x10) == 0
        var name: String? = null
        if (hasName && data.size > 17) {
            val length = data[17].toInt() and 0xFF
            if (data.size >= 18 + length) {
                name = String(data, 18, length, Charsets.UTF_8)
            }
        }
        return RemoteDevice(name, type)
    }

    private fun truncateUtf8(text: String, maxBytes: Int): ByteArray {
        var end = text.length
        while (true) {
            val bytes = text.substring(0, end).toByteArray(Charsets.UTF_8)
            if (bytes.size <= maxBytes) return bytes
            end--
            if (end > 0 && Character.isLowSurrogate(text[end])) end--
        }
    }
}
