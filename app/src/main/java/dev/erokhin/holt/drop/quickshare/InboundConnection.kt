package dev.erokhin.holt.drop.quickshare

import com.google.android.gms.nearby.sharing.Protocol
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.BandwidthUpgradeNegotiationFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.ConnectionResponseFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.OfflineFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.PayloadTransferFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.V1Frame
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.Socket
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One incoming Quick Share connection, receiver side, over Wi-Fi LAN or Bluetooth ([QsTransport]).
 *
 * Steps, each waiting for the sender's next frame ([State]):
 * 1. connection request (plaintext) → 2. UKEY2 handshake ([Ukey2Server]) → 3. connection response,
 * after which everything is encrypted ([FrameIo]) → 4. paired-key frames (dummy) → 5. introduction:
 * what the sender offers → 6. consent ([QuickShareListener.onTransferRequest]) → 7. payloads.
 * A Bluetooth connection carrying files moves to Wi-Fi when the sender can ([offerUpgrade]).
 * Flow and field meanings follow NearDrop's PROTOCOL.md and InboundNearbyConnection.swift.
 *
 * Threading: [run] reads frames on its own thread and handles them under `this` lock.
 * The consent decision may come from any thread and takes the same lock.
 */
internal class InboundConnection(
    private val transport: QsTransport,
    val id: String,
    private val listener: QuickShareListener,
    downloadDir: File,
    private val scheduler: ScheduledExecutorService,
    private val logger: QsLogger,
) : Runnable {

    private enum class State {
        AWAIT_CONNECTION_REQUEST,
        AWAIT_CLIENT_INIT,
        AWAIT_CLIENT_FINISH,
        AWAIT_CONNECTION_RESPONSE,
        AWAIT_PAIRED_KEY_ENCRYPTION,
        AWAIT_PAIRED_KEY_RESULT,
        AWAIT_INTRODUCTION,
        WAITING_FOR_CONSENT,
        RECEIVING,
        DISCONNECTED,
    }

    @Volatile private var state = State.AWAIT_CONNECTION_REQUEST
    @Volatile private var closed = false

    private val io = FrameIo(transport)
    private val ukey2 = Ukey2Server(io::write)
    private var keys: Ukey2Server.Keys? = null
    private var remoteDevice = RemoteDevice(null, RemoteDeviceType.UNKNOWN)
    /** No WIFI_LAN among the sender's mediums means its Wi-Fi is off: don't offer an upgrade. */
    private var senderHasWifiLan = false

    private val bytesPayloads = HashMap<Long, ByteArrayOutputStream>()
    private var textPayloadId: Long? = null
    private var textKind = TextKind.TEXT
    private val files = IncomingFiles(downloadDir) { log(it) }

    private var upgrade: LanUpgrade? = null
    private var upgradedSocket: Socket? = null
    private var keepAliveTask: ScheduledFuture<*>? = null

    private fun log(message: String) = logger.log("[$id] $message")

    override fun run() {
        var error: Throwable? = null
        try {
            log("connection from ${transport.description}")
            while (!closed) {
                val frame = io.readFrame()
                synchronized(this) { processFrame(frame) }
            }
        } catch (_: EOFException) {
            log("peer closed the connection")
        } catch (e: IOException) {
            if (!closed) error = e
        } catch (e: Throwable) {
            error = e
        } finally {
            if (error != null) log("failed: ${error.message ?: error} (in $state, ${error.javaClass.simpleName})")
            synchronized(this) {
                close()
                files.discardUnfinished()
            }
            listener.onConnectionClosed(id, error)
        }
    }

    private fun processFrame(frame: ByteArray) {
        when (state) {
            State.AWAIT_CONNECTION_REQUEST -> handleConnectionRequest(OfflineFrame.parseFrom(frame))
            State.AWAIT_CLIENT_INIT -> {
                ukey2.onClientInit(frame)
                state = State.AWAIT_CLIENT_FINISH
            }
            State.AWAIT_CLIENT_FINISH -> {
                keys = ukey2.onClientFinish(frame)
                log("UKEY2 done, PIN ${keys!!.pin}")
                state = State.AWAIT_CONNECTION_RESPONSE
            }
            State.AWAIT_CONNECTION_RESPONSE -> handleConnectionResponse(OfflineFrame.parseFrom(frame))
            State.DISCONNECTED -> Unit
            else -> handleEncryptedFrame(OfflineFrame.parseFrom(io.decrypt(frame)))
        }
    }

    // region Plaintext: connection request and response

    private fun handleConnectionRequest(frame: OfflineFrame) {
        val request = frame.v1.connectionRequest
        if (frame.v1.type != V1Frame.FrameType.CONNECTION_REQUEST || !request.hasEndpointInfo()) {
            throw QuickShareProtocolException("Expected CONNECTION_REQUEST, got ${frame.v1.type}")
        }
        remoteDevice = QsAdvertising.parseEndpointInfo(request.endpointInfo.toByteArray())
        senderHasWifiLan = request.mediumsList.any { it.name == "WIFI_LAN" }
        log("connection request from ${remoteDevice.displayName} (${remoteDevice.type}), mediums ${request.mediumsList}")
        state = State.AWAIT_CLIENT_INIT
    }

    private fun handleConnectionResponse(frame: OfflineFrame) {
        when (frame.v1.type) {
            V1Frame.FrameType.CONNECTION_RESPONSE -> {
                if (frame.v1.connectionResponse.response == ConnectionResponseFrame.ResponseStatus.REJECT) {
                    throw QuickShareProtocolException("Sender rejected the connection")
                }
                io.send(Frames.connectionAccepted())
                io.startEncryption(keys!!.channel)
                startKeepAlive()
                sendSharingFrame(Frames.pairedKeyEncryption())
                state = State.AWAIT_PAIRED_KEY_ENCRYPTION
            }
            V1Frame.FrameType.DISCONNECTION -> close()
            else -> log("unexpected plaintext frame ${frame.v1.type}")
        }
    }

    // endregion

    // region Encrypted: offline frames, payloads, sharing frames

    private fun handleEncryptedFrame(frame: OfflineFrame) {
        when (frame.v1.type) {
            V1Frame.FrameType.PAYLOAD_TRANSFER -> handlePayloadTransfer(frame.v1.payloadTransfer)
            V1Frame.FrameType.KEEP_ALIVE -> if (!frame.v1.keepAlive.ack) io.send(Frames.keepAlive(ack = true))
            V1Frame.FrameType.BANDWIDTH_UPGRADE_NEGOTIATION -> handleUpgrade(frame.v1.bandwidthUpgradeNegotiation)
            V1Frame.FrameType.DISCONNECTION -> {
                log("sender disconnected")
                close()
            }
            else -> log("unhandled encrypted frame ${frame.v1.type}")
        }
    }

    private fun handlePayloadTransfer(transfer: PayloadTransferFrame) {
        if (transfer.packetType == PayloadTransferFrame.PacketType.CONTROL) {
            log("payload control: ${transfer.controlMessage.event}")
            if (transfer.controlMessage.event == PayloadTransferFrame.ControlMessage.EventType.PAYLOAD_CANCELED) close()
            return
        }
        val header = transfer.payloadHeader
        val chunk = transfer.payloadChunk
        when (header.type) {
            PayloadTransferFrame.PayloadHeader.PayloadType.BYTES -> {
                if (header.totalSize > FrameIo.MAX_FRAME_LENGTH) {
                    throw QuickShareProtocolException("Bytes payload too large: ${header.totalSize}")
                }
                val buffer = bytesPayloads.getOrPut(header.id) { ByteArrayOutputStream() }
                if (chunk.offset != buffer.size().toLong()) {
                    throw QuickShareProtocolException("Unexpected chunk offset ${chunk.offset}, expected ${buffer.size()}")
                }
                if (chunk.hasBody()) chunk.body.writeTo(buffer)
                if (chunk.flags and Frames.LAST_CHUNK != 0) {
                    bytesPayloads.remove(header.id)
                    handleBytesPayload(header.id, buffer.toByteArray())
                }
            }
            PayloadTransferFrame.PayloadHeader.PayloadType.FILE -> handleFileChunk(header.id, chunk)
            else -> log("unsupported payload type ${header.type}")
        }
    }

    /** A complete bytes payload: the text we were promised, a tiny file, or a sharing frame. */
    private fun handleBytesPayload(payloadId: Long, data: ByteArray) {
        when {
            payloadId == textPayloadId -> {
                val text = String(data, Charsets.UTF_8)
                log("received ${textKind.name.lowercase()}: $text")
                listener.onTextReceived(remoteDevice, text, textKind)
                sendDisconnectionAndClose()
            }
            payloadId in files -> handleFileChunk(
                payloadId,
                PayloadTransferFrame.PayloadChunk.newBuilder()
                    .setOffset(0)
                    .setFlags(Frames.LAST_CHUNK)
                    .setBody(com.google.protobuf.ByteString.copyFrom(data))
                    .build(),
            )
            else -> handleSharingFrame(Protocol.Frame.parseFrom(data))
        }
    }

    private fun handleSharingFrame(frame: Protocol.Frame) {
        if (frame.v1.type == Protocol.V1Frame.FrameType.CANCEL) {
            log("sender cancelled")
            sendDisconnectionAndClose()
            return
        }
        when (state) {
            State.AWAIT_PAIRED_KEY_ENCRYPTION -> {
                if (!frame.v1.hasPairedKeyEncryption()) {
                    throw QuickShareProtocolException("Expected PAIRED_KEY_ENCRYPTION, got ${frame.v1.type}")
                }
                sendSharingFrame(Frames.pairedKeyResult())
                state = State.AWAIT_PAIRED_KEY_RESULT
            }
            State.AWAIT_PAIRED_KEY_RESULT -> {
                if (!frame.v1.hasPairedKeyResult()) {
                    throw QuickShareProtocolException("Expected PAIRED_KEY_RESULT, got ${frame.v1.type}")
                }
                state = State.AWAIT_INTRODUCTION
            }
            State.AWAIT_INTRODUCTION -> {
                // Newer senders may send other frames (progress, paired-key bits) first: skip them.
                if (frame.v1.hasIntroduction()) handleIntroduction(frame.v1.introduction)
                else log("skipping ${frame.v1.type} while waiting for INTRODUCTION")
            }
            else -> log("unexpected sharing frame ${frame.v1.type} in state $state")
        }
    }

    private fun sendSharingFrame(frame: Protocol.Frame) =
        Frames.bytesPayload(frame.toByteArray(), QsCrypto.randomLong()).forEach(io::send)

    // endregion

    // region Introduction and consent

    private fun handleIntroduction(introduction: Protocol.IntroductionFrame) {
        state = State.WAITING_FOR_CONSENT
        val texts = mutableListOf<TextOffer>()
        when {
            introduction.textMetadataCount == 1 && introduction.fileMetadataCount == 0 -> {
                val meta = introduction.getTextMetadata(0)
                textKind = when (meta.type) {
                    Protocol.TextMetadata.Type.URL -> TextKind.URL
                    Protocol.TextMetadata.Type.ADDRESS -> TextKind.ADDRESS
                    Protocol.TextMetadata.Type.PHONE_NUMBER -> TextKind.PHONE_NUMBER
                    else -> TextKind.TEXT
                }
                textPayloadId = meta.payloadId
                texts += TextOffer(meta.textTitle, textKind)
            }
            introduction.fileMetadataCount > 0 -> {
                // Photos shared from a gallery may come with a caption: take the files.
                if (introduction.textMetadataCount > 0) log("ignoring ${introduction.textMetadataCount} texts next to files")
                for (meta in introduction.fileMetadataList) files.add(meta.payloadId, meta.name, meta.size, meta.mimeType)
            }
            else -> {
                log("unsupported introduction: ${introduction.textMetadataCount} texts, ${introduction.fileMetadataCount} files")
                rejectTransfer(Protocol.ConnectionResponseFrame.Status.UNSUPPORTED_ATTACHMENT_TYPE)
                return
            }
        }

        val request = TransferRequest(id, remoteDevice, keys!!.pin, texts, files.offers)
        log("transfer request: $request")
        val decided = AtomicBoolean(false)
        listener.onTransferRequest(request) { accepted ->
            if (decided.compareAndSet(false, true)) {
                // The decision usually comes from the UI thread; Android forbids socket I/O there.
                scheduler.execute {
                    if (accepted) acceptTransfer() else rejectTransfer(Protocol.ConnectionResponseFrame.Status.REJECT)
                }
            }
        }
    }

    private fun acceptTransfer() = synchronized(this) {
        if (closed || state != State.WAITING_FOR_CONSENT) return@synchronized
        try {
            files.open()
            sendSharingFrame(Frames.response(Protocol.ConnectionResponseFrame.Status.ACCEPT))
            state = State.RECEIVING
            log("accepted")
            // Files over Bluetooth crawl: move to Wi-Fi first. Links are tiny, they stay.
            if (!files.isEmpty) offerUpgrade()
        } catch (e: Exception) {
            log("failed to accept: $e")
            close()
        }
    }

    private fun rejectTransfer(status: Protocol.ConnectionResponseFrame.Status) = synchronized(this) {
        if (closed) return@synchronized
        runCatching { sendSharingFrame(Frames.response(status)) }
        log("rejected: $status")
        sendDisconnectionAndClose()
    }

    private fun handleFileChunk(payloadId: Long, chunk: PayloadTransferFrame.PayloadChunk) {
        if (state != State.RECEIVING) throw QuickShareProtocolException("File data before the transfer was accepted")
        val done = files.write(payloadId, chunk.offset, chunk.body, chunk.flags and Frames.LAST_CHUNK != 0) ?: return
        listener.onFileReceived(remoteDevice, done.first, done.second)
        if (files.isEmpty) sendDisconnectionAndClose()
    }

    // endregion

    // region Bandwidth upgrade (Bluetooth -> Wi-Fi)

    private fun offerUpgrade() {
        if (!senderHasWifiLan) {
            // It would answer UPGRADE_FAILURE and then send nothing.
            log("upgrade: sender has no Wi-Fi, staying on ${transport.description}")
            return
        }
        val offer = transport.offerUpgrade() ?: return
        upgrade = offer
        io.send(Frames.upgradePathAvailable(offer.ipv4, offer.port))
        log("upgrade: offered Wi-Fi ${offer.ipv4.joinToString(".") { (it.toInt() and 0xFF).toString() }}:${offer.port}")
    }

    private fun handleUpgrade(frame: BandwidthUpgradeNegotiationFrame) {
        log("upgrade: ${frame.eventType}")
        when (frame.eventType) {
            BandwidthUpgradeNegotiationFrame.EventType.LAST_WRITE_TO_PRIOR_CHANNEL -> switchToUpgraded()
            BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_PATH_REQUEST -> if (upgrade == null && state == State.RECEIVING) offerUpgrade()
            BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_FAILURE -> upgrade?.cancel()
            else -> Unit
        }
    }

    /**
     * The phone has written its last frame to Bluetooth. Answer there with SAFE_TO_CLOSE, then read
     * and write the same encrypted stream on the Wi-Fi socket it introduced (the phone may already
     * be sending file data on it).
     */
    private fun switchToUpgraded() {
        val pending = upgrade ?: return
        io.send(Frames.safeToClosePriorChannel())
        val socket = pending.await(UPGRADE_WAIT_MS)
        if (socket == null) {
            log("upgrade: Wi-Fi socket never came, staying on Bluetooth")
            return
        }
        upgradedSocket = socket
        upgrade = null
        io.switchTo(socket)
        startKeepAlive(onWifi = true)
        log("upgrade: now on Wi-Fi ${socket.remoteSocketAddress}")
        // The Bluetooth bridge lets queued packets out, then closes.
        scheduler.schedule({ transport.close() }, PRIOR_CLOSE_DELAY_S, TimeUnit.SECONDS)
    }

    // endregion

    // region Keep-alive and closing

    /** Android sends KEEP_ALIVE every 10 s and drops connections that stay silent. */
    private fun startKeepAlive(onWifi: Boolean = false) {
        if (!onWifi && !transport.sendsKeepAlive) return
        if (keepAliveTask != null) return
        keepAliveTask = scheduler.scheduleWithFixedDelay({
            if (!closed) runCatching { io.send(Frames.keepAlive(ack = false)) }
        }, KEEP_ALIVE_SECONDS, KEEP_ALIVE_SECONDS, TimeUnit.SECONDS)
    }

    private fun sendDisconnectionAndClose() {
        if (closed) return
        runCatching { io.send(Frames.disconnection()) }
        close()
    }

    fun close() {
        if (closed) return
        closed = true
        state = State.DISCONNECTED
        keepAliveTask?.cancel(false)
        upgrade?.cancel()
        runCatching { upgradedSocket?.close() }
        transport.close()
    }

    // endregion

    private companion object {
        const val KEEP_ALIVE_SECONDS = 10L
        const val UPGRADE_WAIT_MS = 15_000L
        const val PRIOR_CLOSE_DELAY_S = 3L
    }
}
