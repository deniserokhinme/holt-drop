package dev.erokhin.holt.drop.consent

import android.os.Handler
import android.os.Looper
import dev.erokhin.holt.drop.quickshare.TransferRequest

/** Pending "accept this transfer?" decisions, keyed by connection ID. Main thread only. */
object ConsentRegistry {
    private const val TIMEOUT_MS = 60_000L

    private class Pending(val request: TransferRequest, val decision: (Boolean) -> Unit, val timeout: Runnable)

    private val handler = Handler(Looper.getMainLooper())
    private val pending = HashMap<String, Pending>()

    fun add(request: TransferRequest, decision: (Boolean) -> Unit) {
        val timeout = Runnable { decide(request.connectionId, false) }
        pending[request.connectionId] = Pending(request, decision, timeout)
        handler.postDelayed(timeout, TIMEOUT_MS)
    }

    fun hasPending(): Boolean = pending.isNotEmpty()

    fun get(connectionId: String): TransferRequest? = pending[connectionId]?.request

    fun decide(connectionId: String, accepted: Boolean) {
        val entry = pending.remove(connectionId) ?: return
        handler.removeCallbacks(entry.timeout)
        entry.decision(accepted)
    }

    /** The connection went away (sender cancelled); forget the prompt. */
    fun drop(connectionId: String) {
        pending.remove(connectionId)?.let { handler.removeCallbacks(it.timeout) }
    }
}
