package dev.erokhin.holt.drop.send

import dev.erokhin.holt.drop.protocol.Client
import dev.erokhin.holt.drop.protocol.Peer
import dev.erokhin.holt.drop.quickshare.RemoteDeviceType

/** One way to reach a device: a protocol's client and the device as that client found it. */
class Route(val client: Client, val peer: Peer)

/**
 * A device the TV can send to, by one or more [routes] in the order to try (the order of the
 * clients). [key] identifies its row: the same while protocols come and go.
 */
class Target(val routes: List<Route>, val key: String) {
    val name: String get() = routes.first().peer.name
    val type: RemoteDeviceType get() = routes.first().peer.type
}

/** What merges devices (name and address), so a device keeps its row when a protocol finds or loses it. */
private fun identity(peer: Peer, client: Client): String =
    peer.address?.let { "${peer.name.trim().lowercase()}@$it" } ?: "${client.protocol.name}:${peer.id}"

/**
 * Looks for devices with every [clients] while the send window is open, and merges what they find:
 * the same name at the same address is one device. [onChange] gets the list on the main thread.
 */
class Finder(private val clients: List<Client>, private val onChange: (List<Target>) -> Unit) {
    private val found = HashMap<Client, List<Peer>>()
    private var running = false

    fun start() {
        running = true
        clients.forEach { client ->
            client.discover { peers ->
                if (!running) return@discover
                found[client] = peers
                publish()
            }
        }
    }

    fun stop() {
        running = false
        clients.forEach { it.stop() }
    }

    private fun publish() {
        val merged = ArrayList<MutableList<Route>>()
        for (client in clients) {
            for (peer in found[client].orEmpty()) {
                // Another client's device with the same name and address, not yet reached this way.
                val same = merged.firstOrNull { routes ->
                    routes.none { it.client === client } && routes.first().peer.let {
                        it.address != null && it.address == peer.address && it.name.trim().equals(peer.name.trim(), ignoreCase = true)
                    }
                }
                if (same != null) same += Route(client, peer) else merged += mutableListOf(Route(client, peer))
            }
        }
        // Two devices of one protocol with the same name and address (rare): told apart by ID.
        val keys = HashSet<String>()
        val targets = merged.map { routes ->
            val first = routes.first()
            val key = identity(first.peer, first.client).let { if (keys.add(it)) it else "$it/${first.client.protocol.name}:${first.peer.id}" }
            Target(routes, key)
        }
        onChange(targets.sortedWith(compareBy({ it.name.lowercase() }, { it.key })))
    }
}
