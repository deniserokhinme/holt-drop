package dev.erokhin.holt.drop.quickshare

import com.google.protobuf.ByteString
import com.google.security.cryptauth.lib.securegcm.DeviceToDeviceMessagesProto.DeviceToDeviceMessage
import com.google.security.cryptauth.lib.securegcm.SecureGcmProto
import com.google.security.cryptauth.lib.securemessage.SecureMessageProto
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The encrypted layer after the UKEY2 handshake: AES-256-CBC + HMAC-SHA256 SecureMessages
 * wrapping DeviceToDeviceMessages with per-direction sequence numbers.
 * Not thread-safe: callers serialize encrypt() and decrypt() separately.
 */
internal class SecureChannel private constructor(
    private val decryptKey: ByteArray,
    private val receiveHmacKey: ByteArray,
    private val encryptKey: ByteArray,
    private val sendHmacKey: ByteArray,
) {
    private var sendSequence = 0
    private var receiveSequence = 0

    fun encrypt(plaintext: ByteArray): ByteArray {
        sendSequence++
        val d2d = DeviceToDeviceMessage.newBuilder()
            .setSequenceNumber(sendSequence)
            .setMessage(ByteString.copyFrom(plaintext))
            .build()
            .toByteArray()

        val iv = QsCrypto.randomBytes(16)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(encryptKey, "AES"), IvParameterSpec(iv))
        val body = cipher.doFinal(d2d)

        val metadata = SecureGcmProto.GcmMetadata.newBuilder()
            .setType(SecureGcmProto.Type.DEVICE_TO_DEVICE_MESSAGE)
            .setVersion(1)
            .build()
        val header = SecureMessageProto.Header.newBuilder()
            .setSignatureScheme(SecureMessageProto.SigScheme.HMAC_SHA256)
            .setEncryptionScheme(SecureMessageProto.EncScheme.AES_256_CBC)
            .setIv(ByteString.copyFrom(iv))
            .setPublicMetadata(metadata.toByteString())
            .build()
        val headerAndBody = SecureMessageProto.HeaderAndBody.newBuilder()
            .setHeader(header)
            .setBody(ByteString.copyFrom(body))
            .build()
            .toByteArray()

        return SecureMessageProto.SecureMessage.newBuilder()
            .setHeaderAndBody(ByteString.copyFrom(headerAndBody))
            .setSignature(ByteString.copyFrom(QsCrypto.hmacSha256(sendHmacKey, headerAndBody)))
            .build()
            .toByteArray()
    }

    fun decrypt(secureMessage: ByteArray): ByteArray {
        val message = SecureMessageProto.SecureMessage.parseFrom(secureMessage)
        val headerAndBody = message.headerAndBody.toByteArray()
        val expected = QsCrypto.hmacSha256(receiveHmacKey, headerAndBody)
        if (!MessageDigest.isEqual(expected, message.signature.toByteArray())) {
            throw QuickShareProtocolException("SecureMessage HMAC mismatch")
        }
        val parsed = SecureMessageProto.HeaderAndBody.parseFrom(headerAndBody)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(decryptKey, "AES"),
            IvParameterSpec(parsed.header.iv.toByteArray()),
        )
        val d2d = DeviceToDeviceMessage.parseFrom(cipher.doFinal(parsed.body.toByteArray()))
        receiveSequence++
        if (d2d.sequenceNumber != receiveSequence) {
            throw QuickShareProtocolException(
                "Wrong sequence number: expected $receiveSequence, got ${d2d.sequenceNumber}",
            )
        }
        return d2d.message.toByteArray()
    }

    companion object {
        private val D2D_SALT = QsCrypto.sha256("D2D".toByteArray())
        private val SECURE_MESSAGE_SALT = QsCrypto.sha256("SecureMessage".toByteArray())

        /** Keys from the receiver's (server's) point of view. */
        fun forServer(nextProtocolSecret: ByteArray): SecureChannel = create(nextProtocolSecret, server = true)

        /** Keys from the sender's (client's) point of view: the same keys, the other way round. */
        fun forClient(nextProtocolSecret: ByteArray): SecureChannel = create(nextProtocolSecret, server = false)

        private fun create(nextProtocolSecret: ByteArray, server: Boolean): SecureChannel {
            val d2dClient = QsCrypto.hkdf(nextProtocolSecret, D2D_SALT, "client".toByteArray(), 32)
            val d2dServer = QsCrypto.hkdf(nextProtocolSecret, D2D_SALT, "server".toByteArray(), 32)
            fun key(ikm: ByteArray, info: String) =
                QsCrypto.hkdf(ikm, SECURE_MESSAGE_SALT, info.toByteArray(), 32)
            val (theirs, ours) = if (server) d2dClient to d2dServer else d2dServer to d2dClient
            return SecureChannel(
                decryptKey = key(theirs, "ENC:2"),
                receiveHmacKey = key(theirs, "SIG:1"),
                encryptKey = key(ours, "ENC:2"),
                sendHmacKey = key(ours, "SIG:1"),
            )
        }
    }
}
