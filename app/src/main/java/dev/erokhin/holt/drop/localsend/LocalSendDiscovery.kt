package dev.erokhin.holt.drop.localsend

import dev.erokhin.holt.drop.quickshare.QsLogger
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * LocalSend discovery: UDP multicast on 224.0.0.167:53317. We announce ourselves when we start,
 * and answer every sender's announcement so it lists the TV right away.
 * Needs a Wi-Fi multicast lock (held by the service).
 */
internal class LocalSendDiscovery(
    private val info: (announce: Boolean?) -> JSONObject,
    private val fingerprint: String,
    private val log: QsLogger,
) {
    private val running = AtomicBoolean(false)
    private var socket: MulticastSocket? = null
    private var interfaces: List<NetworkInterface> = emptyList()
    private val group = InetAddress.getByName(GROUP)

    fun start() {
        val s = MulticastSocket(null).apply {
            reuseAddress = true
            bind(InetSocketAddress(LocalSendServer.PORT))
            timeToLive = 1
        }
        interfaces = NetworkInterface.getNetworkInterfaces().toList().filter { iface ->
            runCatching {
                iface.isUp && !iface.isLoopback && iface.supportsMulticast() &&
                    iface.inetAddresses.toList().any { it is Inet4Address }
            }.getOrDefault(false)
        }
        for (iface in interfaces) {
            runCatching { s.joinGroup(InetSocketAddress(group, LocalSendServer.PORT), iface) }
                .onFailure { log.log("LocalSend: can't join multicast on ${iface.name}: $it") }
        }
        socket = s
        running.set(true)
        thread(name = "localsend-discovery", isDaemon = true) { receiveLoop(s) }
        thread(name = "localsend-announce", isDaemon = true) {
            // Like the LocalSend app: a few times, in case the first packet gets lost.
            for (delay in longArrayOf(0, 500, 2000)) {
                Thread.sleep(delay)
                if (!running.get()) break
                send(info(true))
            }
        }
    }

    fun stop() {
        running.set(false)
        runCatching { socket?.close() }
        socket = null
    }

    private fun receiveLoop(s: MulticastSocket) {
        val buf = ByteArray(64 * 1024)
        while (running.get()) {
            val packet = DatagramPacket(buf, buf.size)
            try {
                s.receive(packet)
            } catch (e: IOException) {
                if (running.get()) log.log("LocalSend: discovery stopped: $e")
                break
            }
            val json = runCatching { JSONObject(String(packet.data, packet.offset, packet.length, Charsets.UTF_8)) }.getOrNull() ?: continue
            if (json.optString("fingerprint") == fingerprint) continue // our own announcement
            if (json.optBoolean("announce", json.optBoolean("announcement", false))) {
                log.log("LocalSend: ${json.optString("alias")} (${packet.address.hostAddress}) is looking")
                send(info(false))
            }
        }
    }

    private fun send(message: JSONObject) {
        val s = socket ?: return
        val bytes = message.toString().toByteArray(Charsets.UTF_8)
        val packet = DatagramPacket(bytes, bytes.size, group, LocalSendServer.PORT)
        synchronized(this) {
            if (interfaces.isEmpty()) {
                runCatching { s.send(packet) }
            } else {
                for (iface in interfaces) {
                    runCatching {
                        s.networkInterface = iface
                        s.send(packet)
                    }.onFailure { log.log("LocalSend: announce on ${iface.name} failed: $it") }
                }
            }
        }
    }

    companion object {
        const val GROUP = "224.0.0.167"
    }
}
