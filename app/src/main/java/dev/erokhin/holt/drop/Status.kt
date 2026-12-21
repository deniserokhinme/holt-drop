package dev.erokhin.holt.drop

import android.os.Handler
import android.os.Looper

/** Tiny observable for the service state, shown on the main screen. */
object Status {
    data class Snapshot(
        val running: Boolean = false,
        val port: Int = 0,
        val endpointId: String = "",
        val mdnsName: String? = null,
        /** Bluetooth LE: [dev.erokhin.holt.drop.ble.BleReceiver.ADVERTISING] or why not. */
        val ble: String? = null,
        /** LocalSend: "port 53317" or why it isn't running. */
        val localSend: String? = null,
        val error: String? = null,
    )

    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<(Snapshot) -> Unit>()

    @Volatile var current = Snapshot()
        private set

    fun update(change: (Snapshot) -> Snapshot) {
        synchronized(this) { current = change(current) }
        val snapshot = current
        main.post { listeners.toList().forEach { it(snapshot) } }
    }

    fun observe(listener: (Snapshot) -> Unit) {
        listeners += listener
        listener(current)
    }

    fun remove(listener: (Snapshot) -> Unit) {
        listeners -= listener
    }
}
