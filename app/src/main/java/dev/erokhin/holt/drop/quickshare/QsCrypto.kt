package dev.erokhin.holt.drop.quickshare

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Locale
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

internal object QsCrypto {
    private val random = SecureRandom()

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also(random::nextBytes)

    fun randomLong(): Long = random.nextLong()

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun sha512(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(data)

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /** RFC 5869 HKDF with SHA-256. */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = hmacSha256(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
        val out = ByteArrayOutputStream()
        var block = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            block = hmacSha256(prk, block + info + byteArrayOf(counter.toByte()))
            out.write(block)
            counter++
        }
        return out.toByteArray().copyOf(length)
    }

    /**
     * Quick Share's 4-digit connection PIN, derived from the UKEY2 auth string.
     * Same algorithm as Chromium's nearby_sharing_service_impl.cc (bytes are signed).
     */
    fun pinFromAuthKey(authKey: ByteArray): String {
        var hash = 0
        var multiplier = 1
        for (b in authKey) {
            hash = (hash + b.toInt() * multiplier) % 9973
            multiplier = (multiplier * 31) % 9973
        }
        return String.format(Locale.ROOT, "%04d", abs(hash))
    }
}

/** Ephemeral P-256 key pair for the UKEY2 handshake. */
internal class EcdhP256 {
    private val keyPair: KeyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        generateKeyPair()
    }

    private val publicKey: ECPublicKey get() = keyPair.public as ECPublicKey

    /** UKEY2 encodes coordinates as two's-complement big-endian (BigInteger.toByteArray). */
    val publicX: ByteArray get() = publicKey.w.affineX.toByteArray()
    val publicY: ByteArray get() = publicKey.w.affineY.toByteArray()

    /** Returns the raw 32-byte ECDH shared secret (X coordinate). */
    fun agree(peerX: ByteArray, peerY: ByteArray): ByteArray {
        val point = ECPoint(BigInteger(1, peerX), BigInteger(1, peerY))
        val peerKey = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, publicKey.params))
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(keyPair.private)
        agreement.doPhase(peerKey, true)
        return agreement.generateSecret()
    }
}
