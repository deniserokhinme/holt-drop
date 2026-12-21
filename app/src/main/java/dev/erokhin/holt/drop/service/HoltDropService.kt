package dev.erokhin.holt.drop.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.erokhin.holt.drop.Prefs
import dev.erokhin.holt.drop.R
import dev.erokhin.holt.drop.Status
import dev.erokhin.holt.drop.TAG
import dev.erokhin.holt.drop.ble.BleReceiver
import dev.erokhin.holt.drop.consent.ConsentRegistry
import dev.erokhin.holt.drop.debugLog
import dev.erokhin.holt.drop.i18n.Languages
import dev.erokhin.holt.drop.localsend.LocalSendServer
import dev.erokhin.holt.drop.quickshare.QuickShareServer
import dev.erokhin.holt.drop.update.Updater
import java.io.File

/**
 * The always-on receiver. Runs a [QuickShareServer] and makes it visible to phones:
 * over mDNS on the network ([MdnsAnnouncer]) and over Bluetooth LE ([BleReceiver]).
 * [StayVisible] brings both back after network changes and standby.
 */
class HoltDropService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private var server: QuickShareServer? = null
    private var localSend: LocalSendServer? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private val incoming by lazy { IncomingHandler(this, main) }
    private val mdns by lazy {
        MdnsAnnouncer(
            getSystemService(NsdManager::class.java)!!,
            main,
            onRegistered = { name -> Status.update { it.copy(mdnsName = name) } },
            onFailed = { error -> Status.update { it.copy(error = error) } },
        )
    }
    private val ble by lazy {
        BleReceiver(
            this,
            onStatus = { s -> Status.update { it.copy(ble = s) } },
            // A phone connected over Bluetooth: same receiver, different transport.
            onConnection = { transport -> server?.accept(transport) ?: transport.close() },
            log = debugLog,
        )
    }
    private val stayVisible by lazy { StayVisible(this, main, ::restartReceiver, ::checkHealth) }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Texts in the chosen language (it can change while the service runs: [languageChanged]). */
    private val texts: Context get() = Languages.wrap(this)

    override fun onCreate() {
        super.onCreate()
        startInForeground()
        startReceiver()
        stayVisible.start()
        Updater.init(this)
        main.postDelayed(updateCheck, FIRST_UPDATE_CHECK_MS)
        ContextCompat.registerReceiver(
            this, bluetoothState, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RESTART -> restartReceiver("requested")
            ACTION_LANGUAGE -> startInForeground() // the notification in the new language
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stayVisible.stop()
        main.removeCallbacks(updateCheck)
        runCatching { unregisterReceiver(bluetoothState) }
        stopReceiver()
        Status.update { it.copy(running = false) }
        super.onDestroy()
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)!!
        val texts = texts
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, texts.getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW),
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_holt)
            .setContentTitle(texts.getString(R.string.app_name))
            .setContentText(texts.getString(R.string.notification_ready))
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    // region Receiver

    private fun startReceiver() {
        val name = Prefs.deviceName(this)
        val wifi = applicationContext.getSystemService(WifiManager::class.java)!!
        multicastLock = wifi.createMulticastLock("holt-drop-mdns").apply {
            setReferenceCounted(false)
            acquire()
        }
        val qs = QuickShareServer(
            deviceName = name,
            listener = incoming,
            downloadDir = File(cacheDir, "received"),
            log = debugLog,
            endpointId = Prefs.endpointId(this),
            endpointRandom = Prefs.endpointRandom(this),
        )
        try {
            val port = try {
                qs.start(Prefs.port(this))
            } catch (e: java.net.BindException) {
                qs.start(0) // the old port is taken: any will do
            }
            Prefs.setPort(this, port)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start Quick Share receiver", e)
            Status.update { it.copy(running = false, error = e.toString()) }
            return
        }
        server = qs
        Status.update { it.copy(running = true, port = qs.port, endpointId = qs.endpointId, error = null) }
        mdns.announce(qs.advertisement)
        startLocalSend(name)
        // Bluetooth: phones find the TV within seconds, and can send with their Wi-Fi off.
        if (Prefs.bleBeacon(this)) startBle(qs) else Status.update { it.copy(ble = "off") }
    }

    private fun startBle(qs: QuickShareServer) = ble.start(qs.endpointId, qs.endpointInfoBytes)

    /** LocalSend next to Quick Share: same name, same prompt, same opener. Its failure doesn't stop Quick Share. */
    private fun startLocalSend(name: String) {
        val ls = LocalSendServer(
            alias = name,
            deviceModel = Build.MODEL,
            fingerprint = Prefs.localSendFingerprint(this),
            listener = incoming,
            downloadDir = File(cacheDir, "received"),
            log = debugLog,
        )
        try {
            ls.start()
            localSend = ls
            Status.update { it.copy(localSend = "port ${LocalSendServer.PORT}") }
        } catch (e: Exception) {
            Log.w(TAG, "LocalSend receiver not started", e)
            ls.stop()
            Status.update { it.copy(localSend = "off: ${e.message ?: e}") }
        }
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

    private fun stopReceiver() {
        mdns.withdraw()
        ble.stop()
        localSend?.stop()
        localSend = null
        server?.stop()
        server = null
        multicastLock?.let { if (it.isHeld) it.release() }
        multicastLock = null
    }

    private fun restartReceiver(reason: String) {
        if (ConsentRegistry.hasPending()) return // don't cut a transfer that is waiting for OK
        Log.i(TAG, "re-announcing ($reason)")
        stopReceiver()
        startReceiver()
    }

    /** Every few minutes: bring back whatever went missing. */
    private fun checkHealth() {
        val qs = server
        when {
            qs == null || mdns.lost || Status.current.error != null -> restartReceiver("watchdog")
            // Bluetooth was off, or the stack dropped us: try again.
            Prefs.bleBeacon(this) && Status.current.ble != BleReceiver.ADVERTISING && ble.missingPermissions().isEmpty() -> startBle(qs)
            // Port 53317 was taken (e.g. by a LocalSend app on the TV): try again.
            localSend == null -> startLocalSend(Prefs.deviceName(this))
        }
    }

    // endregion

    /** A new version on GitHub? Asked at most once a day ([Updater.checkIfDue]); looked at every few hours. */
    private val updateCheck = object : Runnable {
        override fun run() {
            Updater.checkIfDue()
            main.postDelayed(this, UPDATE_CHECK_EVERY_MS)
        }
    }

    companion object {
        /** Not right at boot: the network may not be up yet. */
        private const val FIRST_UPDATE_CHECK_MS = 2 * 60 * 1000L
        private const val UPDATE_CHECK_EVERY_MS = 3 * 60 * 60 * 1000L
        private const val CHANNEL_ID = "receiver"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_RESTART = "dev.erokhin.holt.drop.RESTART"
        private const val ACTION_LANGUAGE = "dev.erokhin.holt.drop.LANGUAGE"

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, HoltDropService::class.java))
        }

        /** The app's language changed: the notification follows. */
        fun languageChanged(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, HoltDropService::class.java).setAction(ACTION_LANGUAGE),
            )
        }

        /** Re-reads the settings (name, Bluetooth) and announces the TV again. */
        fun restart(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, HoltDropService::class.java).setAction(ACTION_RESTART),
            )
        }
    }
}
