package dev.erokhin.holt.drop.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.erokhin.holt.drop.R
import dev.erokhin.holt.drop.Status
import dev.erokhin.holt.drop.TAG
import dev.erokhin.holt.drop.consent.ConsentRegistry
import dev.erokhin.holt.drop.debugLog
import dev.erokhin.holt.drop.i18n.Languages
import dev.erokhin.holt.drop.protocol.DeviceContext
import dev.erokhin.holt.drop.protocol.Protocols
import dev.erokhin.holt.drop.protocol.Server
import dev.erokhin.holt.drop.update.Updater

/**
 * The always-on receiver: a [Server] per protocol ([Protocols]), each making itself visible to
 * phones its own way. [StayVisible] brings them back after network changes and standby.
 */
class HoltDropService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private var multicastLock: WifiManager.MulticastLock? = null

    private val incoming by lazy { IncomingHandler(this, main) }
    /** Made once; each reads the name and identities afresh when it starts. */
    private val servers: List<Server> by lazy {
        val ctx = DeviceContext(this, debugLog)
        Protocols.all.map { it.createServer(ctx, incoming) }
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
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RESTART -> restartReceiver("requested")
            ACTION_LANGUAGE -> startInForeground() // the notification in the new language
        }
        return START_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacks(restartLater)
        stayVisible.stop()
        main.removeCallbacks(updateCheck)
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
        // mDNS (Quick Share) and LocalSend's discovery both need multicast packets.
        val wifi = applicationContext.getSystemService(WifiManager::class.java)!!
        multicastLock = wifi.createMulticastLock("holt-drop-mdns").apply {
            setReferenceCounted(false)
            acquire()
        }
        // Each on its own: one that fails doesn't keep the others from receiving.
        servers.forEach { it.start() }
    }

    private fun stopReceiver() {
        servers.forEach { it.stop() }
        multicastLock?.let { if (it.isHeld) it.release() }
        multicastLock = null
    }

    private fun restartReceiver(reason: String) {
        main.removeCallbacks(restartLater)
        if (ConsentRegistry.hasPending()) {
            // Don't cut a transfer that is waiting for OK; once it's answered (a new name, say).
            main.postDelayed(restartLater, RESTART_RETRY_MS)
            return
        }
        Log.i(TAG, "re-announcing ($reason)")
        stopReceiver()
        startReceiver()
    }

    private val restartLater = Runnable { restartReceiver("after the prompt") }

    /** Every few minutes: bring back whatever went missing (each mends what it can by itself). */
    private fun checkHealth() {
        if (servers.any { it.needsRestart() }) restartReceiver("watchdog")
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
        private const val RESTART_RETRY_MS = 5_000L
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
