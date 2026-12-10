package dev.erokhin.holt.drop.quickshare

import java.nio.ByteBuffer
import java.util.UUID

/**
 * Bytes of the Quick Share Bluetooth LE advertisement, as Nearby Connections builds them
 * (google/nearby, connections/implementation/mediums/ble.cc, "regular" advertising with a GATT
 * server). Pure JVM so it can be tested off-device.
 *
 * On air (legacy, connectable): service data for UUID 0xFEF3 = [header] (17 bytes).
 * Over GATT: service 0xFEF3, characteristic 00000000-0000-3000-8000-00000000000<slot>, read-only,
 * value = [gattAdvertisement]. A phone whose header bloom filter matches "NearbySharing" connects
 * and reads the characteristic to learn the endpoint ID and name, then connects by the best medium
 * it knows for that endpoint — Wi-Fi LAN comes first when it has also seen our mDNS record.
 */
object QsBle {
    const val SERVICE_ID = "NearbySharing"

    /** 16-bit 0xFEF3 ("Copresence") as a full UUID. */
    val SERVICE_UUID: UUID = UUID.fromString("0000fef3-0000-1000-8000-00805f9b34fb")

    fun slotCharacteristicUuid(slot: Int): UUID = UUID(0x0000000000003000L, Long.MIN_VALUE or slot.toLong())

    private const val PCP_P2P_POINT_TO_POINT = 3
    private const val MAX_ENDPOINT_INFO = 131
    private const val BLOOM_BYTES = 10
    private const val HASH_BYTES = 4
    private const val DUMMY_SERVICE_ID_BYTES = 128

    private fun sha(data: ByteArray, n: Int) = QsCrypto.sha256(data).copyOf(n)

    private val serviceIdHash: ByteArray = sha(SERVICE_ID.toByteArray(Charsets.UTF_8), 3)

    /**
     * Connections-level advertisement (BleAdvertisement V1, not "fast"):
     * 0x23 | service-id hash (3) | endpoint ID (4) | info length (1) | info | BT MAC (6, zero =
     * none, so the phone doesn't try Bluetooth Classic) | UWB length (1) = 0 | extra field (1) = 0.
     */
    fun connectionsAdvertisement(endpointId: String, endpointInfo: ByteArray): ByteArray {
        require(endpointId.length == 4)
        val info = if (endpointInfo.size > MAX_ENDPOINT_INFO) endpointInfo.copyOf(MAX_ENDPOINT_INFO) else endpointInfo
        return byteArrayOf(((1 shl 5) or PCP_P2P_POINT_TO_POINT).toByte()) +
            serviceIdHash +
            endpointId.toByteArray(Charsets.US_ASCII) +
            byteArrayOf(info.size.toByte()) + info +
            ByteArray(6) +
            byteArrayOf(0, 0)
    }

    /**
     * Medium-level advertisement (mediums::BleAdvertisement V2) served from GATT slot 0:
     * version byte (V2, socket V2, not fast) | service-id hash (3) | data length (u32 BE) | data |
     * device token (2). No extra fields: PSM 0 means "no L2CAP".
     */
    fun gattAdvertisement(endpointId: String, endpointInfo: ByteArray, deviceToken: ByteArray = QsCrypto.randomBytes(2)): ByteArray {
        val data = connectionsAdvertisement(endpointId, endpointInfo)
        val version = ((2 shl 5) or (2 shl 2)).toByte()
        return byteArrayOf(version) + serviceIdHash +
            ByteBuffer.allocate(4).putInt(data.size).array() + data + deviceToken
    }

    /**
     * Header in the on-air service data: (V2 << 5) | extended=0 | slots | bloom filter (10) of the
     * service IDs plus a random dummy one | chained advertisement hash (4) | PSM (2, 0).
     */
    fun header(gattAdvertisement: ByteArray, dummyServiceId: ByteArray = QsCrypto.randomBytes(DUMMY_SERVICE_ID_BYTES)): ByteArray {
        val bloom = BloomFilter(BLOOM_BYTES * 8)
        bloom.add(dummyServiceId)
        bloom.add(SERVICE_ID.toByteArray(Charsets.UTF_8))
        var hash = sha(dummyServiceId, HASH_BYTES)
        hash = sha(hash + gattAdvertisement, HASH_BYTES)
        val slots = 1
        return byteArrayOf(((2 shl 5) or slots).toByte()) + bloom.toBytes() + hash + byteArrayOf(0, 0)
    }

    /** Nearby's bloom filter: MurmurHash3 x64-128 (seed 0), 5 double-hashed positions. */
    class BloomFilter(private val bits: Int) {
        private val set = BooleanArray(bits)

        fun add(item: ByteArray) {
            val h64 = Murmur3.x64_128low(item)
            val h1 = h64.toInt()
            val h2 = (h64 ushr 32).toInt()
            for (i in 1..5) {
                var combined = h1 + i * h2
                if (combined < 0) combined = combined.inv()
                set[combined % bits] = true
            }
        }

        fun toBytes(): ByteArray = ByteArray(bits / 8) { byteIndex ->
            var b = 0
            for (bit in 0 until 8) if (set[byteIndex * 8 + bit]) b = b or (1 shl bit)
            b.toByte()
        }
    }

    /** MurmurHash3_x64_128, returning the lower 64 bits (h1) as Nearby uses them. */
    object Murmur3 {
        private const val C1 = -0x783c846eeebdac2bL // 0x87c37b91114253d5
        private const val C2 = 0x4cf5ad432745937fL

        private fun fmix(k0: Long): Long {
            var k = k0
            k = k xor (k ushr 33)
            k *= -0xae502812aa7333L // 0xff51afd7ed558ccd
            k = k xor (k ushr 33)
            k *= -0x3b314601e57a13adL // 0xc4ceb9fe1a85ec53
            k = k xor (k ushr 33)
            return k
        }

        private fun getLongLE(d: ByteArray, i: Int): Long {
            var r = 0L
            for (j in 7 downTo 0) r = (r shl 8) or (d[i + j].toLong() and 0xFF)
            return r
        }

        fun x64_128low(data: ByteArray, seed: Long = 0): Long {
            var h1 = seed
            var h2 = seed
            val nblocks = data.size / 16
            for (b in 0 until nblocks) {
                var k1 = getLongLE(data, b * 16)
                var k2 = getLongLE(data, b * 16 + 8)
                k1 *= C1; k1 = java.lang.Long.rotateLeft(k1, 31); k1 *= C2; h1 = h1 xor k1
                h1 = java.lang.Long.rotateLeft(h1, 27); h1 += h2; h1 = h1 * 5 + 0x52dce729
                k2 *= C2; k2 = java.lang.Long.rotateLeft(k2, 33); k2 *= C1; h2 = h2 xor k2
                h2 = java.lang.Long.rotateLeft(h2, 31); h2 += h1; h2 = h2 * 5 + 0x38495ab5
            }
            val tail = nblocks * 16
            var k1 = 0L
            var k2 = 0L
            val rem = data.size and 15
            for (i in rem - 1 downTo 8) k2 = k2 xor ((data[tail + i].toLong() and 0xFF) shl ((i - 8) * 8))
            if (rem > 8) {
                k2 *= C2; k2 = java.lang.Long.rotateLeft(k2, 33); k2 *= C1; h2 = h2 xor k2
            }
            for (i in minOf(rem, 8) - 1 downTo 0) k1 = k1 xor ((data[tail + i].toLong() and 0xFF) shl (i * 8))
            if (rem > 0) {
                k1 *= C1; k1 = java.lang.Long.rotateLeft(k1, 31); k1 *= C2; h1 = h1 xor k1
            }
            h1 = h1 xor data.size.toLong(); h2 = h2 xor data.size.toLong()
            h1 += h2; h2 += h1
            h1 = fmix(h1); h2 = fmix(h2)
            h1 += h2
            return h1
        }
    }
}
