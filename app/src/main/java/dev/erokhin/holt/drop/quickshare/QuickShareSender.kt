package dev.erokhin.holt.drop.quickshare

import com.google.android.gms.nearby.sharing.Protocol
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.ConnectionRequestFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.ConnectionResponseFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.OfflineFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.OsInfo
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.PayloadTransferFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.PayloadTransferFrame.PayloadHeader.PayloadType
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.V1Frame
import com.google.protobuf.ByteString
import com.google.security.cryptauth.lib.securegcm.UkeyProto
import com.google.security.cryptauth.lib.securemessage.SecureMessageProto
import dev.erokhin.holt.drop.send.Outgoing
import dev.erokhin.holt.drop.send.Progress
import dev.erokhin.holt.drop.send.SendCancelled
import dev.erokhin.holt.drop.send.SendResult
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Sends to a Quick Share receiver over Wi-Fi LAN (a phone visible to everyone): the client side of
 * what [InboundConnection] does. Connection request → UKEY2 (client) → encrypted frames → paired
 * key exchange → introduction → the receiver's user accepts → payload chunks. Same sequence as
 * `tools/qs_send.py`.
 */
class QuickShareSender(
    private val endpointId: String,
    private val name: String,
    /** Our endpoint info ([QsAdvertising.endpointInfo]): the name and type the phone shows. */
    private val endpointInfo: ByteArray,
    private val log: QsLogger,
) {
    @Volatile private var socket: Socket? = null

    /**
     * The phone got the introduction, so its user saw the offer. A failure before that is
     * [SendResult.UNREACHABLE] (another way may work), after it [SendResult.FAILED].
     */
    @Volatile private var introduced = false

    /**
     * Blocks until the transfer ends. [to]: the phone's address and port (from mDNS). [onPin]: the
     * 4-digit code the phone shows too, once the handshake is done.
     */
    fun send(
        to: InetSocketAddress,
        outgoing: Outgoing,
        progress: Progress,
        cancelled: AtomicBoolean,
        onPin: (String) -> Unit,
    ): SendResult {
        val s = Socket()
        socket = s
        introduced = false
        val keepAlive = AtomicBoolean(true)
        try {
            s.connect(to, CONNECT_TIMEOUT_MS)
            s.soTimeout = READ_TIMEOUT_MS
            s.tcpNoDelay = true
            val io = FrameIo(SocketTransport(s))
            log.log("Quick Share → ${to.address.hostAddress}:${to.port}")
            handshake(io, onPin)
            thread(name = "qs-send-keepalive", isDaemon = true) {
                while (keepAlive.get()) {
                    Thread.sleep(KEEP_ALIVE_MS)
                    if (keepAlive.get()) runCatching { io.send(Frames.keepAlive(false)) }
                }
            }
            val reader = Reader(io)

            reader.sharing() // their paired key encryption
            sendSharing(io, Frames.pairedKeyEncryption())
            reader.sharing() // their paired key result
            sendSharing(io, Frames.pairedKeyResult())

            val ids = outgoing.files.map { QsCrypto.randomLong() and Long.MAX_VALUE }
            val textId = QsCrypto.randomLong() and Long.MAX_VALUE
            sendSharing(io, introduction(outgoing, ids, textId))
            introduced = true
            log.log("Quick Share: introduction sent, waiting for the receiver")

            val answer = reader.sharing()
            val status = answer.v1.connectionResponse.status
            if (status != Protocol.ConnectionResponseFrame.Status.ACCEPT) {
                log.log("Quick Share: receiver answered $status")
                return when (status) {
                    Protocol.ConnectionResponseFrame.Status.REJECT -> SendResult.DECLINED
                    Protocol.ConnectionResponseFrame.Status.NOT_ENOUGH_SPACE,
                    Protocol.ConnectionResponseFrame.Status.UNSUPPORTED_ATTACHMENT_TYPE,
                    Protocol.ConnectionResponseFrame.Status.TIMED_OUT -> SendResult.FAILED
                    else -> SendResult.DECLINED
                }
            }

            val total = outgoing.totalBytes
            var sent = 0L
            outgoing.text?.let { text ->
                val bytes = text.toByteArray()
                Frames.bytesPayload(bytes, textId).forEach(io::send)
                sent += bytes.size
                progress.update(sent, total)
            }
            outgoing.files.forEachIndexed { i, f ->
                f.open().use { input ->
                    val buf = ByteArray(CHUNK_SIZE)
                    var offset = 0L
                    while (true) {
                        if (cancelled.get()) throw SendCancelled()
                        val n = input.readNBytesCompat(buf)
                        if (n <= 0) break
                        io.send(fileChunk(ids[i], f.size, offset, buf.copyOf(n), 0))
                        offset += n
                        sent += n
                        progress.update(sent, total)
                    }
                    io.send(fileChunk(ids[i], f.size, offset, null, Frames.LAST_CHUNK))
                }
            }
            // The receiver disconnects once it has everything. Keep-alives meanwhile don't extend
            // the wait: it ends at the deadline either way.
            runCatching {
                s.soTimeout = FINISH_TIMEOUT_MS
                val deadline = System.currentTimeMillis() + FINISH_TIMEOUT_MS
                while (System.currentTimeMillis() < deadline) {
                    val frame = OfflineFrame.parseFrom(io.decrypt(io.readFrame()))
                    if (frame.v1.type == V1Frame.FrameType.DISCONNECTION) break
                }
            }
            log.log("Quick Share: sent")
            return SendResult.SENT
        } catch (e: SendCancelled) {
            return SendResult.CANCELLED
        } catch (e: Exception) {
            if (cancelled.get()) return SendResult.CANCELLED
            log.log("Quick Share → ${to.address.hostAddress}: $e")
            // Gone before the offer was shown: nobody declined, and nobody was asked.
            return when {
                !introduced -> SendResult.UNREACHABLE
                e is ReceiverGone -> SendResult.DECLINED
                else -> SendResult.FAILED
            }
        } finally {
            keepAlive.set(false)
            runCatching { s.close() }
            socket = null
        }
    }

    /** Ends a transfer in progress (the TV pressed Cancel). */
    fun abort() {
        runCatching { socket?.close() }
    }

    // region Handshake

    private fun handshake(io: FrameIo, onPin: (String) -> Unit) {
        io.send(
            Frames.offline(V1Frame.FrameType.CONNECTION_REQUEST) {
                it.setConnectionRequest(
                    ConnectionRequestFrame.newBuilder()
                        .setEndpointId(endpointId)
                        .setEndpointName(name)
                        .setEndpointInfo(ByteString.copyFrom(endpointInfo))
                        .addMediums(ConnectionRequestFrame.Medium.WIFI_LAN),
                )
            },
        )

        val ecdh = EcdhP256()
        val publicKey = SecureMessageProto.GenericPublicKey.newBuilder()
            .setType(SecureMessageProto.PublicKeyType.EC_P256)
            .setEcP256PublicKey(
                SecureMessageProto.EcP256PublicKey.newBuilder()
                    .setX(ByteString.copyFrom(ecdh.publicX))
                    .setY(ByteString.copyFrom(ecdh.publicY)),
            )
            .build()
        val finish = ukey(
            UkeyProto.Ukey2Message.Type.CLIENT_FINISH,
            UkeyProto.Ukey2ClientFinished.newBuilder().setPublicKey(publicKey.toByteString()).build().toByteString(),
        )
        val clientInit = ukey(
            UkeyProto.Ukey2Message.Type.CLIENT_INIT,
            UkeyProto.Ukey2ClientInit.newBuilder()
                .setVersion(1)
                .setRandom(ByteString.copyFrom(QsCrypto.randomBytes(32)))
                .setNextProtocol(NEXT_PROTOCOL)
                .addCipherCommitments(
                    UkeyProto.Ukey2ClientInit.CipherCommitment.newBuilder()
                        .setHandshakeCipher(UkeyProto.Ukey2HandshakeCipher.P256_SHA512)
                        .setCommitment(ByteString.copyFrom(QsCrypto.sha512(finish))),
                )
                .build()
                .toByteString(),
        )
        io.write(clientInit)

        val serverInitRaw = io.readFrame()
        val serverMessage = UkeyProto.Ukey2Message.parseFrom(serverInitRaw)
        if (serverMessage.messageType != UkeyProto.Ukey2Message.Type.SERVER_INIT) {
            throw QuickShareProtocolException("Expected SERVER_INIT, got ${serverMessage.messageType}")
        }
        val serverInit = UkeyProto.Ukey2ServerInit.parseFrom(serverMessage.messageData)
        val peer = SecureMessageProto.GenericPublicKey.parseFrom(serverInit.publicKey).ecP256PublicKey
        val derived = QsCrypto.sha256(ecdh.agree(peer.x.toByteArray(), peer.y.toByteArray()))
        val info = clientInit + serverInitRaw
        val auth = QsCrypto.hkdf(derived, "UKEY2 v1 auth".toByteArray(), info, 32)
        val next = QsCrypto.hkdf(derived, "UKEY2 v1 next".toByteArray(), info, 32)
        onPin(QsCrypto.pinFromAuthKey(auth))

        io.write(finish)
        @Suppress("DEPRECATION")
        io.send(
            Frames.offline(V1Frame.FrameType.CONNECTION_RESPONSE) {
                it.setConnectionResponse(
                    ConnectionResponseFrame.newBuilder()
                        .setResponse(ConnectionResponseFrame.ResponseStatus.ACCEPT)
                        .setStatus(0)
                        .setOsInfo(OsInfo.newBuilder().setType(OsInfo.OsType.APPLE)),
                )
            },
        )
        val theirs = OfflineFrame.parseFrom(io.readFrame())
        if (theirs.v1.type != V1Frame.FrameType.CONNECTION_RESPONSE ||
            theirs.v1.connectionResponse.response != ConnectionResponseFrame.ResponseStatus.ACCEPT
        ) {
            throw ReceiverGone("connection not accepted: ${theirs.v1.type}")
        }
        io.startEncryption(SecureChannel.forClient(next))
    }

    private fun ukey(type: UkeyProto.Ukey2Message.Type, data: ByteString): ByteArray =
        UkeyProto.Ukey2Message.newBuilder().setMessageType(type).setMessageData(data).build().toByteArray()

    // endregion

    // region Frames

    private fun sendSharing(io: FrameIo, frame: Protocol.Frame) =
        Frames.bytesPayload(frame.toByteArray(), QsCrypto.randomLong() and Long.MAX_VALUE).forEach(io::send)

    private fun introduction(outgoing: Outgoing, ids: List<Long>, textId: Long): Protocol.Frame {
        val intro = Protocol.IntroductionFrame.newBuilder()
        outgoing.files.forEachIndexed { i, f ->
            intro.addFileMetadata(
                Protocol.FileMetadata.newBuilder()
                    .setName(f.name.replace(Regex("""[/\\?%*:|"<>=]"""), "_"))
                    .setType(fileType(f.mimeType, f.name))
                    .setPayloadId(ids[i])
                    .setSize(f.size)
                    .setMimeType(f.mimeType)
                    .setId(QsCrypto.randomLong() and Long.MAX_VALUE),
            )
        }
        outgoing.text?.let { text ->
            intro.addTextMetadata(
                Protocol.TextMetadata.newBuilder()
                    .setTextTitle(text.take(40))
                    .setType(if (outgoing.isLink) Protocol.TextMetadata.Type.URL else Protocol.TextMetadata.Type.TEXT)
                    .setPayloadId(textId)
                    .setSize(text.toByteArray().size.toLong())
                    .setId(QsCrypto.randomLong() and Long.MAX_VALUE),
            )
        }
        return Protocol.Frame.newBuilder()
            .setVersion(Protocol.Frame.Version.V1)
            .setV1(Protocol.V1Frame.newBuilder().setType(Protocol.V1Frame.FrameType.INTRODUCTION).setIntroduction(intro))
            .build()
    }

    private fun fileType(mime: String, name: String): Protocol.FileMetadata.Type = when {
        mime.startsWith("image/") -> Protocol.FileMetadata.Type.IMAGE
        mime.startsWith("video/") -> Protocol.FileMetadata.Type.VIDEO
        mime.startsWith("audio/") -> Protocol.FileMetadata.Type.AUDIO
        mime == "application/vnd.android.package-archive" || name.endsWith(".apk", true) -> Protocol.FileMetadata.Type.ANDROID_APP
        else -> Protocol.FileMetadata.Type.UNKNOWN
    }

    private fun fileChunk(id: Long, total: Long, offset: Long, body: ByteArray?, flags: Int): OfflineFrame =
        Frames.offline(V1Frame.FrameType.PAYLOAD_TRANSFER) {
            val chunk = PayloadTransferFrame.PayloadChunk.newBuilder().setOffset(offset).setFlags(flags)
            if (body != null) chunk.setBody(ByteString.copyFrom(body))
            it.setPayloadTransfer(
                PayloadTransferFrame.newBuilder()
                    .setPacketType(PayloadTransferFrame.PacketType.DATA)
                    .setPayloadHeader(
                        PayloadTransferFrame.PayloadHeader.newBuilder().setId(id).setType(PayloadType.FILE).setTotalSize(total),
                    )
                    .setPayloadChunk(chunk),
            )
        }

    /** Reads sharing frames (complete BYTES payloads), answering keep-alives on the way. */
    private class Reader(private val io: FrameIo) {
        private val buffers = HashMap<Long, ByteArrayOutputStream>()

        fun sharing(): Protocol.Frame {
            while (true) {
                val frame = OfflineFrame.parseFrom(io.decrypt(io.readFrame()))
                when (frame.v1.type) {
                    V1Frame.FrameType.KEEP_ALIVE -> if (!frame.v1.keepAlive.ack) io.send(Frames.keepAlive(true))
                    V1Frame.FrameType.DISCONNECTION -> throw ReceiverGone("receiver disconnected")
                    V1Frame.FrameType.PAYLOAD_TRANSFER -> {
                        val pt = frame.v1.payloadTransfer
                        val buf = buffers.getOrPut(pt.payloadHeader.id) { ByteArrayOutputStream() }
                        buf.write(pt.payloadChunk.body.toByteArray())
                        if (buf.size() > FrameIo.MAX_FRAME_LENGTH) throw QuickShareProtocolException("sharing frame too large")
                        if (pt.payloadChunk.flags and Frames.LAST_CHUNK != 0) {
                            buffers.remove(pt.payloadHeader.id)
                            return Protocol.Frame.parseFrom(buf.toByteArray())
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    // endregion

    /** The receiver closed the connection or refused it: the user declined, or went away. */
    private class ReceiverGone(message: String) : IOException(message)

    private companion object {
        const val NEXT_PROTOCOL = "AES_256_CBC-HMAC_SHA256"
        const val CHUNK_SIZE = 512 * 1024
        const val CONNECT_TIMEOUT_MS = 5_000
        /** Long enough for the person at the phone to decide. */
        const val READ_TIMEOUT_MS = 120_000
        const val FINISH_TIMEOUT_MS = 30_000
        const val KEEP_ALIVE_MS = 10_000L

        /** Fills [buf] as far as the stream goes (InputStream.readNBytes needs API 33). */
        fun java.io.InputStream.readNBytesCompat(buf: ByteArray): Int {
            var n = 0
            while (n < buf.size) {
                val r = read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
            }
            return n
        }
    }
}
