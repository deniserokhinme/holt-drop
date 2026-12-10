package dev.erokhin.holt.drop.quickshare

import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.BandwidthUpgradeNegotiationFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.OfflineFrame
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Wi-Fi LAN upgrade, receiver side. We tell the phone our IP and a fresh port
 * (UPGRADE_PATH_AVAILABLE); it connects there and sends a plaintext CLIENT_INTRODUCTION, which we
 * answer with CLIENT_INTRODUCTION_ACK. The encrypted stream then continues on this socket after
 * LAST_WRITE_TO_PRIOR_CHANNEL / SAFE_TO_CLOSE_PRIOR_CHANNEL on the old channel.
 * (google/nearby wifi_lan_bwu_handler + base_bwu_handler.)
 */
class LanUpgrade private constructor(
    val ipv4: ByteArray,
    private val server: ServerSocket,
    private val log: QsLogger,
) {
    val port: Int get() = server.localPort
    private val introduced = CompletableFuture<Socket>()

    init {
        thread(name = "quickshare-upgrade", isDaemon = true) {
            try {
                server.soTimeout = ACCEPT_TIMEOUT_MS
                val socket = server.accept()
                socket.tcpNoDelay = true
                val input = DataInputStream(socket.getInputStream())
                val length = input.readInt()
                if (length !in 1..MAX_INTRO) throw QuickShareProtocolException("Bad introduction length $length")
                val frame = OfflineFrame.parseFrom(ByteArray(length).also { input.readFully(it) })
                val bwu = frame.v1.bandwidthUpgradeNegotiation
                if (bwu.eventType != BandwidthUpgradeNegotiationFrame.EventType.CLIENT_INTRODUCTION) {
                    throw QuickShareProtocolException("Expected CLIENT_INTRODUCTION, got ${bwu.eventType}")
                }
                log.log("upgrade: CLIENT_INTRODUCTION from ${bwu.clientIntroduction.endpointId} (${socket.remoteSocketAddress})")
                val ack = Frames.clientIntroductionAck().toByteArray()
                DataOutputStream(socket.getOutputStream()).apply { writeInt(ack.size); write(ack); flush() }
                introduced.complete(socket)
            } catch (e: Exception) {
                log.log("upgrade: no Wi-Fi connection ($e)")
                introduced.completeExceptionally(e)
            } finally {
                runCatching { server.close() }
            }
        }
    }

    /** The introduced socket, once the phone has switched to Wi-Fi; null if it never did. */
    fun await(timeoutMs: Long): Socket? = runCatching { introduced.get(timeoutMs, TimeUnit.MILLISECONDS) }.getOrNull()

    fun cancel() { runCatching { server.close() } }

    companion object {
        private const val ACCEPT_TIMEOUT_MS = 60_000
        private const val MAX_INTRO = 64 * 1024

        fun start(log: QsLogger): LanUpgrade? {
            val ip = localIpv4() ?: return null.also { log.log("upgrade: no Wi-Fi address") }
            val server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(0)) }
            return LanUpgrade(ip.address, server, log)
        }

        /** The TV's address on the home network (Wi-Fi or Ethernet), IPv4. */
        fun localIpv4(): Inet4Address? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { it.isSiteLocalAddress }
        }.getOrNull()
    }
}
