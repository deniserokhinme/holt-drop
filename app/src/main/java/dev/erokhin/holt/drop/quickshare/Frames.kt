package dev.erokhin.holt.drop.quickshare

import com.google.android.gms.nearby.sharing.Protocol
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.BandwidthUpgradeNegotiationFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.BandwidthUpgradeNegotiationFrame.EventType
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.BandwidthUpgradeNegotiationFrame.UpgradePathInfo
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.ConnectionResponseFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.DisconnectionFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.KeepAliveFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.OfflineFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.OsInfo
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.PayloadTransferFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.V1Frame
import com.google.protobuf.ByteString

/**
 * Builders for the frames the receiver sends. Two layers:
 * - offline frames (Nearby Connections): connection response, keep-alive, payload chunks, upgrade;
 * - sharing frames (Nearby Sharing), which travel inside a BYTES payload.
 */
internal object Frames {
    /** PayloadChunk.flags bit: this is the last chunk of the payload. */
    const val LAST_CHUNK = 1

    // region Offline frames

    fun offline(type: V1Frame.FrameType, fill: (V1Frame.Builder) -> Unit = {}): OfflineFrame {
        val v1 = V1Frame.newBuilder().setType(type)
        fill(v1)
        return OfflineFrame.newBuilder().setVersion(OfflineFrame.Version.V1).setV1(v1).build()
    }

    @Suppress("DEPRECATION") // ConnectionResponseFrame.status is deprecated but Android still reads it
    fun connectionAccepted(): OfflineFrame = offline(V1Frame.FrameType.CONNECTION_RESPONSE) {
        it.setConnectionResponse(
            ConnectionResponseFrame.newBuilder()
                .setResponse(ConnectionResponseFrame.ResponseStatus.ACCEPT)
                .setStatus(0)
                // NearDrop reports APPLE and that is known to work with Android senders.
                .setOsInfo(OsInfo.newBuilder().setType(OsInfo.OsType.APPLE)),
        )
    }

    fun keepAlive(ack: Boolean): OfflineFrame =
        offline(V1Frame.FrameType.KEEP_ALIVE) { it.setKeepAlive(KeepAliveFrame.newBuilder().setAck(ack)) }

    fun disconnection(): OfflineFrame =
        offline(V1Frame.FrameType.DISCONNECTION) { it.setDisconnection(DisconnectionFrame.getDefaultInstance()) }

    /** Like Android: one chunk with the data, then an empty chunk flagged [LAST_CHUNK]. */
    fun bytesPayload(data: ByteArray, payloadId: Long): List<OfflineFrame> {
        val header = PayloadTransferFrame.PayloadHeader.newBuilder()
            .setId(payloadId)
            .setType(PayloadTransferFrame.PayloadHeader.PayloadType.BYTES)
            .setTotalSize(data.size.toLong())
            .setIsSensitive(false)
        fun chunk(offset: Long, flags: Int, body: ByteArray?) = offline(V1Frame.FrameType.PAYLOAD_TRANSFER) {
            val piece = PayloadTransferFrame.PayloadChunk.newBuilder().setOffset(offset).setFlags(flags)
            if (body != null) piece.setBody(ByteString.copyFrom(body))
            it.setPayloadTransfer(
                PayloadTransferFrame.newBuilder()
                    .setPacketType(PayloadTransferFrame.PacketType.DATA)
                    .setPayloadHeader(header)
                    .setPayloadChunk(piece),
            )
        }
        return listOf(chunk(0, 0, data), chunk(data.size.toLong(), LAST_CHUNK, null))
    }

    // endregion

    // region Bandwidth upgrade (Bluetooth -> Wi-Fi LAN)

    private fun upgrade(event: EventType, fill: (BandwidthUpgradeNegotiationFrame.Builder) -> Unit = {}): OfflineFrame =
        offline(V1Frame.FrameType.BANDWIDTH_UPGRADE_NEGOTIATION) {
            val bwu = BandwidthUpgradeNegotiationFrame.newBuilder().setEventType(event)
            fill(bwu)
            it.setBandwidthUpgradeNegotiation(bwu)
        }

    fun upgradePathAvailable(ipv4: ByteArray, port: Int): OfflineFrame = upgrade(EventType.UPGRADE_PATH_AVAILABLE) {
        it.setUpgradePathInfo(
            UpgradePathInfo.newBuilder()
                .setMedium(UpgradePathInfo.Medium.WIFI_LAN)
                .setWifiLanSocket(
                    UpgradePathInfo.WifiLanSocket.newBuilder()
                        .setIpAddress(ByteString.copyFrom(ipv4))
                        .setWifiPort(port),
                )
                .setSupportsClientIntroductionAck(true),
        )
    }

    fun safeToClosePriorChannel(): OfflineFrame = upgrade(EventType.SAFE_TO_CLOSE_PRIOR_CHANNEL)

    fun clientIntroductionAck(): OfflineFrame = upgrade(EventType.CLIENT_INTRODUCTION_ACK) {
        it.setClientIntroductionAck(BandwidthUpgradeNegotiationFrame.ClientIntroductionAck.getDefaultInstance())
    }

    // endregion

    // region Sharing frames

    private fun sharing(v1: Protocol.V1Frame.Builder): Protocol.Frame =
        Protocol.Frame.newBuilder().setVersion(Protocol.Frame.Version.V1).setV1(v1).build()

    /** Only meaningful with Google account certificates; random bytes work. */
    fun pairedKeyEncryption(): Protocol.Frame = sharing(
        Protocol.V1Frame.newBuilder()
            .setType(Protocol.V1Frame.FrameType.PAIRED_KEY_ENCRYPTION)
            .setPairedKeyEncryption(
                Protocol.PairedKeyEncryptionFrame.newBuilder()
                    .setSecretIdHash(ByteString.copyFrom(QsCrypto.randomBytes(6)))
                    .setSignedData(ByteString.copyFrom(QsCrypto.randomBytes(72))),
            ),
    )

    fun pairedKeyResult(): Protocol.Frame = sharing(
        Protocol.V1Frame.newBuilder()
            .setType(Protocol.V1Frame.FrameType.PAIRED_KEY_RESULT)
            .setPairedKeyResult(
                Protocol.PairedKeyResultFrame.newBuilder().setStatus(Protocol.PairedKeyResultFrame.Status.UNABLE),
            ),
    )

    fun response(status: Protocol.ConnectionResponseFrame.Status): Protocol.Frame = sharing(
        Protocol.V1Frame.newBuilder()
            .setType(Protocol.V1Frame.FrameType.RESPONSE)
            .setConnectionResponse(Protocol.ConnectionResponseFrame.newBuilder().setStatus(status)),
    )

    // endregion
}
