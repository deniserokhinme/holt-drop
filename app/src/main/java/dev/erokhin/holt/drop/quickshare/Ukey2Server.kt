package dev.erokhin.holt.drop.quickshare

import com.google.protobuf.ByteString
import com.google.security.cryptauth.lib.securegcm.UkeyProto
import com.google.security.cryptauth.lib.securegcm.UkeyProto.Ukey2Alert.AlertType
import com.google.security.cryptauth.lib.securemessage.SecureMessageProto

/**
 * Server side of the UKEY2 handshake (P-256 + SHA-512, then AES-256-CBC/HMAC-SHA256):
 * CLIENT_INIT in, SERVER_INIT out, CLIENT_FINISH in, keys out.
 */
internal class Ukey2Server(private val send: (ByteArray) -> Unit) {

    class Keys(
        /** 4-digit code both screens show. */
        val pin: String,
        val channel: SecureChannel,
    )

    private var commitment: ByteArray? = null
    private var clientInitRaw: ByteArray? = null
    private var serverInitRaw: ByteArray? = null
    private var ecdh: EcdhP256? = null

    fun onClientInit(raw: ByteArray) {
        val message = UkeyProto.Ukey2Message.parseFrom(raw)
        if (message.messageType != UkeyProto.Ukey2Message.Type.CLIENT_INIT) fail(AlertType.BAD_MESSAGE_TYPE, "Expected CLIENT_INIT")
        val clientInit = try {
            UkeyProto.Ukey2ClientInit.parseFrom(message.messageData)
        } catch (e: Exception) {
            fail(AlertType.BAD_MESSAGE_DATA, "Bad CLIENT_INIT: $e")
        }
        if (clientInit.version != 1) fail(AlertType.BAD_VERSION, "UKEY2 version ${clientInit.version}")
        if (clientInit.random.size() != 32) fail(AlertType.BAD_RANDOM, "Bad random length")
        commitment = clientInit.cipherCommitmentsList
            .firstOrNull { it.handshakeCipher == UkeyProto.Ukey2HandshakeCipher.P256_SHA512 }
            ?.commitment?.toByteArray()
            ?: fail(AlertType.BAD_HANDSHAKE_CIPHER, "No P256_SHA512 commitment")
        if (clientInit.nextProtocol != NEXT_PROTOCOL) fail(AlertType.BAD_NEXT_PROTOCOL, "Next protocol '${clientInit.nextProtocol}'")
        clientInitRaw = raw

        val keys = EcdhP256().also { ecdh = it }
        val publicKey = SecureMessageProto.GenericPublicKey.newBuilder()
            .setType(SecureMessageProto.PublicKeyType.EC_P256)
            .setEcP256PublicKey(
                SecureMessageProto.EcP256PublicKey.newBuilder()
                    .setX(ByteString.copyFrom(keys.publicX))
                    .setY(ByteString.copyFrom(keys.publicY)),
            )
            .build()
        val serverInit = UkeyProto.Ukey2ServerInit.newBuilder()
            .setVersion(1)
            .setRandom(ByteString.copyFrom(QsCrypto.randomBytes(32)))
            .setHandshakeCipher(UkeyProto.Ukey2HandshakeCipher.P256_SHA512)
            .setPublicKey(publicKey.toByteString())
            .build()
        val reply = UkeyProto.Ukey2Message.newBuilder()
            .setMessageType(UkeyProto.Ukey2Message.Type.SERVER_INIT)
            .setMessageData(serverInit.toByteString())
            .build()
            .toByteArray()
        serverInitRaw = reply
        send(reply)
    }

    fun onClientFinish(raw: ByteArray): Keys {
        val message = UkeyProto.Ukey2Message.parseFrom(raw)
        if (message.messageType != UkeyProto.Ukey2Message.Type.CLIENT_FINISH) {
            throw QuickShareProtocolException("Expected CLIENT_FINISH, got ${message.messageType}")
        }
        if (!QsCrypto.sha512(raw).contentEquals(commitment)) {
            throw QuickShareProtocolException("CLIENT_FINISH does not match the commitment")
        }
        val finish = UkeyProto.Ukey2ClientFinished.parseFrom(message.messageData)
        val peerKey = SecureMessageProto.GenericPublicKey.parseFrom(finish.publicKey)
        if (!peerKey.hasEcP256PublicKey()) throw QuickShareProtocolException("Peer key is not P-256")

        val shared = ecdh!!.agree(peerKey.ecP256PublicKey.x.toByteArray(), peerKey.ecP256PublicKey.y.toByteArray())
        val derivedSecret = QsCrypto.sha256(shared)
        val info = clientInitRaw!! + serverInitRaw!!
        val authKey = QsCrypto.hkdf(derivedSecret, "UKEY2 v1 auth".toByteArray(), info, 32)
        val nextSecret = QsCrypto.hkdf(derivedSecret, "UKEY2 v1 next".toByteArray(), info, 32)
        return Keys(QsCrypto.pinFromAuthKey(authKey), SecureChannel.forServer(nextSecret))
    }

    /** Tells the client why (best effort) and aborts the connection. */
    private fun fail(alert: AlertType, reason: String): Nothing {
        runCatching {
            val message = UkeyProto.Ukey2Message.newBuilder()
                .setMessageType(UkeyProto.Ukey2Message.Type.ALERT)
                .setMessageData(UkeyProto.Ukey2Alert.newBuilder().setType(alert).build().toByteString())
                .build()
            send(message.toByteArray())
        }
        throw QuickShareProtocolException("UKEY2: $reason")
    }

    private companion object {
        const val NEXT_PROTOCOL = "AES_256_CBC-HMAC_SHA256"
    }
}
