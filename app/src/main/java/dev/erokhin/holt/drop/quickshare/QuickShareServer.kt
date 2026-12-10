package dev.erokhin.holt.drop.quickshare

import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Quick Share receiver. Pure JVM: no Android APIs, so it can be tested on a desktop.
 * Listens on TCP for Wi-Fi LAN senders; Bluetooth connections come in through [accept].
 * The platform layer publishes [advertisement] over mDNS and [endpointInfoBytes] over Bluetooth.
 */
class QuickShareServer(
    private val deviceName: String,
    private val listener: QuickShareListener,
    private val downloadDir: File,
    private val log: QsLogger = QsLogger { },
    private val deviceType: Int = QsAdvertising.DEVICE_TYPE_LAPTOP,
    /** Keep the same ID across restarts, or phones list a new device each time (stale mDNS entries). */
    val endpointId: String = QsAdvertising.newEndpointId(),
    /** The 16 random bytes inside the endpoint info; also keep them stable. */
    endpointRandom: ByteArray = QsCrypto.randomBytes(16),
) {
    private val endpointInfo = QsAdvertising.endpointInfo(deviceName, deviceType, endpointRandom)

    /** The same endpoint info as in the mDNS record, for the Bluetooth advertisement. */
    val endpointInfoBytes: ByteArray get() = endpointInfo.copyOf()

    @Volatile var port: Int = 0
        private set

    private var serverSocket: ServerSocket? = null
    private val connections = ConcurrentHashMap<String, InboundConnection>()
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "quickshare-connection").apply { isDaemon = true }
    }
    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "quickshare-keepalive").apply { isDaemon = true }
    }

    val advertisement: Advertisement
        get() = Advertisement(
            serviceType = QsAdvertising.SERVICE_TYPE,
            serviceName = QsAdvertising.serviceName(endpointId),
            port = port,
            txt = mapOf("n" to QsAdvertising.txtRecordValue(endpointInfo)),
        )

    /** Starts listening; returns the TCP port. Pass 0 to let the OS pick one. */
    @Synchronized
    fun start(bindPort: Int = 0): Int {
        check(serverSocket == null) { "Already started" }
        val socket = ServerSocket()
        socket.reuseAddress = true
        try {
            socket.bind(InetSocketAddress(bindPort))
        } catch (e: Exception) {
            socket.close()
            throw e
        }
        serverSocket = socket
        port = socket.localPort
        log.log("Quick Share receiver '$deviceName' listening on port $port, endpoint $endpointId")
        thread(name = "quickshare-accept", isDaemon = true) { acceptLoop(socket) }
        return port
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (e: Exception) {
                if (!server.isClosed) log.log("accept() failed: $e")
                break
            }
            client.tcpNoDelay = true
            accept(SocketTransport(client))
        }
    }

    /** Runs a connection over any transport: TCP from [acceptLoop], or the Bluetooth bridge. */
    fun accept(transport: QsTransport) {
        val id = UUID.randomUUID().toString().take(8)
        val tracked = object : QuickShareListener by listener {
            override fun onConnectionClosed(connectionId: String, error: Throwable?) {
                connections.remove(connectionId)
                listener.onConnectionClosed(connectionId, error)
            }
        }
        val connection = InboundConnection(transport, id, tracked, downloadDir, scheduler, log)
        connections[id] = connection
        executor.execute(connection)
    }

    @Synchronized
    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        connections.values.forEach { it.close() }
        connections.clear()
        executor.shutdownNow()
        scheduler.shutdownNow()
        log.log("Quick Share receiver stopped")
    }
}
