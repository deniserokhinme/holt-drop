package dev.erokhin.holt.drop.protocol

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import dev.erokhin.holt.drop.Prefs
import dev.erokhin.holt.drop.Status
import dev.erokhin.holt.drop.ble.BleReceiver
import dev.erokhin.holt.drop.quickshare.QsAdvertising
import dev.erokhin.holt.drop.quickshare.QuickShareListener
import dev.erokhin.holt.drop.quickshare.QuickShareSender
import dev.erokhin.holt.drop.quickshare.QuickShareServer
import dev.erokhin.holt.drop.quickshare.RemoteDeviceType
import dev.erokhin.holt.drop.send.Outgoing
import dev.erokhin.holt.drop.send.Progress
import dev.erokhin.holt.drop.send.SendResult
import dev.erokhin.holt.drop.service.MdnsAnnouncer
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Quick Share on Android: the protocol itself is pure JVM in `quickshare/` ([QuickShareServer],
 * [QuickShareSender]); this adds what needs Android: mDNS, Bluetooth, the settings.
 */
object QuickShareProtocol : Protocol {
    override val name = "Quick Share"

    override fun createServer(ctx: DeviceContext, listener: QuickShareListener): Server = QuickShareReceiver(ctx, listener)

    override fun createClient(ctx: DeviceContext): Client = QuickShareClient(ctx)
}

/** A phone in Quick Share's "Everyone" visibility, as found over mDNS. */
data class QuickSharePeer(
    val endpointId: String,
    override val name: String,
    override val type: RemoteDeviceType,
    /** Where its receiver listens (address and port, already resolved). */
    val socketAddress: InetSocketAddress,
) : Peer {
    override val id: String get() = endpointId
    override val address: String? get() = socketAddress.address.hostAddress
}

/**
 * The TCP receiver, made visible to phones over mDNS on the network and over Bluetooth LE
 * (phones find the TV within seconds, and can send with their Wi-Fi off).
 */
private class QuickShareReceiver(private val ctx: DeviceContext, private val listener: QuickShareListener) : Server {
    private val android = ctx.android
    private val main = Handler(Looper.getMainLooper())
    private var server: QuickShareServer? = null

    private val mdns by lazy {
        MdnsAnnouncer(
            android.getSystemService(NsdManager::class.java)!!,
            main,
            onRegistered = { name -> Status.update { it.copy(mdnsName = name) } },
            onFailed = { error -> Status.update { it.copy(error = error) } },
        )
    }
    private val ble by lazy {
        BleReceiver(
            android,
            onStatus = { s -> Status.update { it.copy(ble = s) } },
            // A phone connected over Bluetooth: same receiver, different transport.
            onConnection = { transport -> server?.accept(transport) ?: transport.close() },
            log = ctx.log,
        )
    }

    /** The TV's Bluetooth was switched on or off: follow it right away, not at the next health check. */
    private val bluetoothState = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!Prefs.bleBeacon(context)) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_ON -> server?.let(::startBle)
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    ble.stop()
                    Status.update { it.copy(ble = "Bluetooth off") }
                }
            }
        }
    }
    private var listening = false

    override fun start() {
        val qs = QuickShareServer(
            deviceName = ctx.name,
            listener = listener,
            downloadDir = ctx.downloadDir,
            log = ctx.log,
            deviceType = DeviceContext.DEVICE_TYPE,
            endpointId = ctx.endpointId,
            endpointRandom = ctx.endpointRandom,
        )
        try {
            val port = try {
                qs.start(Prefs.port(android))
            } catch (e: java.net.BindException) {
                qs.start(0) // the old port is taken: any will do
            }
            Prefs.setPort(android, port)
        } catch (e: Exception) {
            ctx.log.log("Quick Share receiver not started: $e")
            Status.update { it.copy(running = false, error = e.toString()) }
            return
        }
        server = qs
        Status.update { it.copy(running = true, port = qs.port, endpointId = qs.endpointId, error = null) }
        mdns.announce(qs.advertisement)
        if (Prefs.bleBeacon(android)) startBle(qs) else Status.update { it.copy(ble = "off") }
        if (!listening) {
            ContextCompat.registerReceiver(
                android, bluetoothState, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED,
            )
            listening = true
        }
    }

    private fun startBle(qs: QuickShareServer) = ble.start(qs.endpointId, qs.endpointInfoBytes)

    override fun stop() {
        if (listening) {
            runCatching { android.unregisterReceiver(bluetoothState) }
            listening = false
        }
        mdns.withdraw()
        ble.stop()
        server?.stop()
        server = null
    }

    override fun needsRestart(): Boolean {
        val qs = server
        if (qs == null || mdns.lost || Status.current.error != null) return true
        // Bluetooth was off, or the stack dropped us: try again.
        if (Prefs.bleBeacon(android) && Status.current.ble != BleReceiver.ADVERTISING && ble.missingPermissions().isEmpty()) startBle(qs)
        return false
    }
}

/**
 * Finds phones visible to everyone and sends to them. They advertise over mDNS, but only after
 * they see a sender's Bluetooth "fast initiation" advertisement, which the TV sends while looking.
 */
private class QuickShareClient(private val ctx: DeviceContext) : Client {
    override val protocol: Protocol get() = QuickShareProtocol

    private val android = ctx.android
    private val main = Handler(Looper.getMainLooper())
    private val nsd = android.getSystemService(NsdManager::class.java)
    private val peers = LinkedHashMap<String, QuickSharePeer>() // by mDNS service name
    private val resolving = Executors.newSingleThreadExecutor()
    private var discovery: NsdManager.DiscoveryListener? = null
    private var onChange: ((List<Peer>) -> Unit)? = null
    @Volatile private var current: QuickShareSender? = null

    /** Read on NsdManager's thread too. */
    @Volatile private var running = false

    override fun discover(onChange: (List<Peer>) -> Unit) {
        this.onChange = onChange
        running = true
        ownEndpoint = ctx.endpointId
        startNsd()
        wakePhones()
    }

    override fun stop() {
        running = false
        onChange = null
        discovery?.let { runCatching { nsd?.stopServiceDiscovery(it) } }
        discovery = null
        stopWaking()
        resolving.shutdownNow()
    }

    override fun send(peer: Peer, outgoing: Outgoing, progress: Progress, cancelled: AtomicBoolean, onPin: (String) -> Unit): SendResult {
        val p = peer as QuickSharePeer
        val sender = QuickShareSender(ctx.endpointId, ctx.name, ctx.endpointInfo, ctx.log)
        current = sender
        return try {
            sender.send(p.socketAddress, outgoing, progress, cancelled, onPin)
        } finally {
            current = null
        }
    }

    override fun abort() {
        current?.abort()
    }

    private fun publish() {
        val list: List<Peer> = synchronized(peers) { peers.values.toList() }
        main.post { if (running) onChange?.invoke(list) }
    }

    // region mDNS

    private var ownEndpoint = ""

    private fun startNsd() {
        val manager = nsd ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = ctx.log.log("Send: mDNS discovery failed ($errorCode)")
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

            override fun onServiceFound(info: NsdServiceInfo) {
                val endpoint = endpointId(info.serviceName) ?: return
                if (endpoint == ownEndpoint || !running) return
                // a callback that was already queued can still arrive after stop()
                runCatching { resolving.execute { resolve(manager, info, endpoint) } }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                val removed = synchronized(peers) { peers.remove(info.serviceName) }
                if (removed != null) publish()
            }
        }
        discovery = listener
        runCatching { manager.discoverServices(QsAdvertising.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { ctx.log.log("Send: mDNS discovery: $it") }
    }

    /** One at a time (older Androids allow a single resolve in flight). */
    @Suppress("DEPRECATION")
    private fun resolve(manager: NsdManager, info: NsdServiceInfo, endpoint: String) {
        val done = CountDownLatch(1)
        manager.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                ctx.log.log("Send: resolve ${info.serviceName} failed ($errorCode)")
                done.countDown()
            }

            override fun onServiceResolved(resolved: NsdServiceInfo) {
                found(resolved, endpoint)
                done.countDown()
            }
        })
        try {
            done.await(RESOLVE_TIMEOUT_S, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            // stop(): the window closed. Uncaught, this would end the whole process.
        }
    }

    @Suppress("DEPRECATION")
    private fun found(info: NsdServiceInfo, endpoint: String) {
        val raw = info.attributes["n"] ?: return
        val endpointInfo = runCatching { Base64.getUrlDecoder().decode(String(raw, Charsets.US_ASCII).trimEnd('=')) }.getOrNull() ?: return
        // Hidden (contacts only) devices have no name: they need Google's certificates.
        val device = QsAdvertising.parseEndpointInfo(endpointInfo)
        val name = device.name ?: return
        // IPv4 first: a link-local IPv6 address without its scope can't be connected to.
        val host = (
            if (Build.VERSION.SDK_INT >= 34) info.hostAddresses.let { all -> all.firstOrNull { it is Inet4Address } ?: all.firstOrNull() }
            else info.host
        ) ?: return
        synchronized(peers) { peers[info.serviceName] = QuickSharePeer(endpoint, name, device.type, InetSocketAddress(host, info.port)) }
        ctx.log.log("Send: Quick Share $name at ${host.hostAddress}:${info.port}")
        publish()
    }

    /** "I8vJ…" → the 4-char endpoint ID, if it's a Quick Share name (0x23, ID, FC 9F 5E). */
    private fun endpointId(serviceName: String): String? {
        val bytes = runCatching { Base64.getUrlDecoder().decode(serviceName.trimEnd('=')) }.getOrNull() ?: return null
        if (bytes.size < 10 || bytes[0] != 0x23.toByte()) return null
        if (bytes[5] != 0xFC.toByte() || bytes[6] != 0x9F.toByte() || bytes[7] != 0x5E.toByte()) return null
        return String(bytes, 1, 4, Charsets.US_ASCII)
    }

    // endregion

    // region Bluetooth wake-up

    private var advertiseCallback: AdvertiseCallback? = null

    /**
     * Android phones only advertise Quick Share over mDNS once they see this (what Android itself
     * sends from its share sheet; bytes as in NearDrop's PROTOCOL.md and rquickshare).
     */
    @SuppressLint("MissingPermission") // asked for by Setup; without it this simply fails
    private fun wakePhones() {
        val advertiser = android.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }?.bluetoothLeAdvertiser ?: return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceData(FAST_INIT_UUID, FAST_INIT_DATA)
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .build()
        val callback = object : AdvertiseCallback() {
            override fun onStartFailure(errorCode: Int) = ctx.log.log("Send: Bluetooth wake-up failed ($errorCode)")
        }
        runCatching { advertiser.startAdvertising(settings, data, callback) }
            .onSuccess { advertiseCallback = callback }
            .onFailure { ctx.log.log("Send: Bluetooth wake-up: $it") }
    }

    @SuppressLint("MissingPermission")
    private fun stopWaking() {
        val callback = advertiseCallback ?: return
        advertiseCallback = null
        runCatching { android.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeAdvertiser?.stopAdvertising(callback) }
    }

    // endregion

    private companion object {
        const val RESOLVE_TIMEOUT_S = 5L
        val FAST_INIT_UUID: ParcelUuid = ParcelUuid.fromString("0000fe2c-0000-1000-8000-00805f9b34fb")
        val FAST_INIT_DATA = byteArrayOf(
            0xFC.toByte(), 0x12, 0x8E.toByte(), 0x01, 0x42, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0xBF.toByte(), 0x2D, 0x5B, 0xA0.toByte(), 0xE1.toByte(), 0xD8.toByte(), 0x75, 0x24, 0xCA.toByte(), 0x00,
        )
    }
}
