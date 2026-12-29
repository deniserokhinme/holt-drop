package dev.erokhin.holt.drop.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.IntentCompat
import dev.erokhin.holt.drop.R
import dev.erokhin.holt.drop.debugLog
import dev.erokhin.holt.drop.i18n.Languages
import dev.erokhin.holt.drop.protocol.Client
import dev.erokhin.holt.drop.protocol.DeviceContext
import dev.erokhin.holt.drop.protocol.Protocols
import dev.erokhin.holt.drop.service.HoltDropService
import dev.erokhin.holt.drop.send.Finder
import dev.erokhin.holt.drop.send.OutFile
import dev.erokhin.holt.drop.send.Outgoing
import dev.erokhin.holt.drop.send.Progress
import dev.erokhin.holt.drop.send.SendResult
import dev.erokhin.holt.drop.send.Target
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * "Send": what another app shared to Holt Drop (or Settings → Send to phone), and the devices
 * nearby to send it to. Each device goes over what it has: Quick Share (an Android phone visible
 * to everyone) or LocalSend (the app open).
 * OK on a device sends; OK again while it's sending cancels. Back closes.
 */
class SendActivity : Activity() {

    private lateinit var options: LinearLayout
    private lateinit var hint: TextView
    private lateinit var details: TextView
    private var outgoing: Outgoing? = null
    private var finder: Finder? = null

    private val rows = LinkedHashMap<String, Sheet.Row>()
    private val targets = HashMap<String, Target>()
    /** What a row says instead of how it's reached: waiting, progress, the outcome. */
    private val states = HashMap<String, String>()
    private var job: Job? = null

    private class Job(val key: String) {
        val cancelled = AtomicBoolean(false)
        /** The protocol sending right now. */
        @Volatile var client: Client? = null

        fun cancel() {
            cancelled.set(true)
            client?.abort()
        }
    }

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(Languages.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.dialog_sheet)
        findViewById<TextView>(R.id.sheet_title).text = getString(R.string.send_title)
        hint = findViewById(R.id.sheet_hint)
        options = findViewById(R.id.options)
        details = findViewById(R.id.sheet_details)
        hint.text = getString(R.string.send_preparing)

        // Kept until the window is closed for good: a recreated window finds it again.
        val internal = pending.takeIf { intent.action == ACTION_INTERNAL }
        if (internal != null) {
            ready(internal)
        } else {
            // Reading what was shared can mean copying it: off the main thread.
            val shared = intent
            thread(name = "holt-send-read") {
                val read = runCatching { read(shared) }.onFailure { debugLog.log("Send: can't read the share: $it") }.getOrNull()
                runOnUiThread { if (!isFinishing && !isDestroyed) ready(read) else deleteCopies() }
            }
        }
    }

    /** Shared again while the window is open (Android hands it to this one): show the new thing. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        recreate()
    }

    override fun onDestroy() {
        finder?.stop()
        finder = null
        job?.cancel()
        if (isFinishing && intent.action == ACTION_INTERNAL) pending = null
        // A recreated window reads the share again, so its copies go too. Only this window's:
        // another (a share in another app's task) may be sending its own.
        deleteCopies()
        super.onDestroy()
    }

    /** Folders with copies of shared files of unknown size ([file]); filled by the reading thread. */
    private val copies = java.util.Collections.synchronizedList(ArrayList<File>())

    private fun deleteCopies() {
        synchronized(copies) {
            copies.forEach { it.deleteRecursively() }
            copies.clear()
        }
    }

    private fun ready(what: Outgoing?) {
        if (what == null) {
            Toast.makeText(this, R.string.send_nothing, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        outgoing = what
        hint.text = describe(what)
        details.text = getString(R.string.send_help)
        details.typeface = android.graphics.Typeface.DEFAULT // help text, not a log
        details.visibility = View.VISIBLE
        searching = addRow { }.also { it.set(getString(R.string.send_searching)) }
        searching?.view?.isFocusable = false
        // LocalSend apps answer the receiver's announcements: it has to run (after an update or a
        // kill it may not yet). Its client asks again every few seconds, so it catches up.
        HoltDropService.start(this)
        val ctx = DeviceContext(this, debugLog)
        finder = Finder(Protocols.all.map { it.createClient(ctx) }, ::show).also { it.start() }
    }

    private var searching: Sheet.Row? = null

    // region Devices

    private fun show(list: List<Target>) {
        val hadFocus = currentFocus
        present = list.map { it.key }.toSet()
        for (t in list) {
            targets[t.key] = t
            val row = rows.getOrPut(t.key) { addRow { onDevice(t.key) }.also { if (rows.isEmpty()) it.view.post { focusFirstIfNeeded(it.view) } } }
            row.set(t.name, states[t.key] ?: via(t))
        }
        // Gone from the network: drop the row, unless it's sending or shows how it went.
        for (key in rows.keys.toList()) {
            if (key !in present && key !in states && job?.key != key) drop(key)
        }
        searching?.view?.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        if (hadFocus != null && hadFocus.parent == null) rows.values.firstOrNull()?.view?.requestFocus()
    }

    /** Devices in the latest list: a row kept for its outcome may be for a device that has gone. */
    private var present = emptySet<String>()

    private fun drop(key: String) {
        rows.remove(key)?.let { options.removeView(it.view) }
        targets.remove(key)
        states.remove(key)
    }

    private fun focusFirstIfNeeded(view: View) {
        if (currentFocus == null) view.requestFocus()
    }

    private fun via(t: Target): String = t.routes.joinToString(" · ") { it.client.protocol.name }

    /** A row in the list: devices above the searching line. */
    private fun addRow(onClick: () -> Unit): Sheet.Row {
        val view = LayoutInflater.from(this).inflate(R.layout.item_setting, options, false)
        val gap = (8 * resources.displayMetrics.density).toInt()
        val anchor = searching?.view?.takeIf { it.parent === options }
        val index = if (anchor != null) options.indexOfChild(anchor) else options.childCount
        (view.layoutParams as LinearLayout.LayoutParams).topMargin = if (options.childCount > 0) gap else 0
        options.addView(view, index)
        if (index == 0 && options.childCount > 1) (options.getChildAt(1).layoutParams as LinearLayout.LayoutParams).topMargin = gap
        view.setOnClickListener { onClick() }
        return Sheet.Row(view)
    }

    private fun setState(key: String, text: String?) {
        if (text == null) states.remove(key) else states[key] = text
        val t = targets[key] ?: return
        rows[key]?.set(t.name, text ?: via(t))
    }

    // endregion

    // region Sending

    private fun onDevice(key: String) {
        val running = job
        if (running != null) {
            if (running.key == key) running.cancel()
            else Toast.makeText(this, R.string.send_one_at_a_time, Toast.LENGTH_SHORT).show()
            return
        }
        // A row kept for its outcome whose device has gone: its address is stale.
        if (key !in present) {
            drop(key)
            searching?.view?.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            rows.values.firstOrNull()?.view?.requestFocus()
            return
        }
        val target = targets[key] ?: return
        val what = outgoing ?: return
        val j = Job(key).also { job = it }
        setState(key, getString(R.string.send_waiting))
        thread(name = "holt-send") {
            var lastPercent = -1
            val progress = Progress { sent, total ->
                val percent = if (total > 0) (sent * 100 / total).toInt() else 100
                if (percent != lastPercent) {
                    lastPercent = percent
                    runOnUiThread { if (job === j) setState(key, getString(R.string.send_progress, percent)) }
                }
            }
            val onPin: (String) -> Unit = { pin ->
                runOnUiThread { if (job === j) setState(key, getString(R.string.send_waiting_pin, pin)) }
            }
            var result = SendResult.UNREACHABLE
            // Each way the device has, in order; the next only if the person was never asked
            // (another offer after they saw one would ask twice).
            for (route in target.routes) {
                if (j.cancelled.get()) break
                j.client = route.client
                result = try {
                    route.client.send(route.peer, what, progress, j.cancelled, onPin)
                } catch (e: Exception) {
                    // Anything unexpected (a file that won't open, an odd answer) is a failed
                    // send, not a crash of the whole app with its receiver.
                    debugLog.log("Send → ${target.name} over ${route.client.protocol.name}: $e")
                    if (j.cancelled.get()) SendResult.CANCELLED else SendResult.FAILED
                }
                if (result != SendResult.UNREACHABLE) break
            }
            if (j.cancelled.get() && result == SendResult.UNREACHABLE) result = SendResult.CANCELLED
            runOnUiThread { finished(j, result) }
        }
    }

    private fun finished(j: Job, result: SendResult) {
        if (job === j) job = null
        setState(
            j.key,
            getString(
                when (result) {
                    SendResult.SENT -> R.string.send_sent
                    SendResult.DECLINED -> R.string.send_declined
                    SendResult.BUSY -> R.string.send_busy
                    SendResult.UNREACHABLE, SendResult.FAILED -> R.string.send_failed
                    SendResult.CANCELLED -> R.string.send_cancelled
                },
            ),
        )
    }

    // endregion

    // region What was shared

    private fun describe(o: Outgoing): String = when {
        o.files.size == 1 -> "${o.files[0].name} · ${size(o.files[0].size)}"
        o.files.size > 1 -> resources.getQuantityString(R.plurals.send_files, o.files.size, o.files.size) + " · " + size(o.totalBytes)
        else -> o.text!!.trim().let { if (it.length > 80) it.take(80) + "…" else it }
    }

    private fun size(bytes: Long): String = android.text.format.Formatter.formatShortFileSize(this, bytes)

    /** ACTION_SEND (one file or a text) or ACTION_SEND_MULTIPLE. Files of unknown size are copied first. */
    private fun read(intent: Intent): Outgoing? {
        val uris = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> emptyList()
        }
        if (uris.isNotEmpty()) {
            // One unreadable file doesn't spoil the others.
            val files = uris.mapNotNull { uri ->
                runCatching { file(uri, intent.type) }.onFailure { debugLog.log("Send: can't read $uri: $it") }.getOrNull()
            }
            return if (files.isEmpty()) null else Outgoing(files)
        }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() } ?: return null
        return Outgoing(emptyList(), text)
    }

    private fun file(uri: Uri, sharedType: String?): OutFile? {
        // Only content:// (what Android's sharing gives). A file:// path would be read with Holt
        // Drop's own rights: any app could make it send Holt Drop's private files.
        // Nor Holt Drop's own provider (received files): that too is read with its own rights.
        if (uri.scheme != "content" || uri.authority.orEmpty().startsWith(packageName)) {
            debugLog.log("Send: ignored ${uri.scheme}://${uri.authority}")
            return null
        }
        var name: String? = null
        var size = -1L
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    name = c.getString(0)
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        }
        val fileName = name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        val type = contentResolver.getType(uri)
            ?: sharedType?.takeIf { '*' !in it }
            ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(fileName.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        if (size >= 0) return OutFile(fileName, type, size) { contentResolver.openInputStream(uri) ?: error("can't open $uri") }
        // Size unknown: copy it, so both protocols can announce the size up front.
        // A folder each: several shared files can have the same name.
        val dir = File(cacheDir, "$OUTGOING_DIR/${java.util.UUID.randomUUID()}").apply { mkdirs() }
        copies += dir
        val copy = File(dir, fileName.replace('/', '_'))
        contentResolver.openInputStream(uri)?.use { input -> copy.outputStream().use { input.copyTo(it) } } ?: return null
        return OutFile(fileName, type, copy.length()) { copy.inputStream() }
    }

    // endregion

    companion object {
        private const val ACTION_INTERNAL = "dev.erokhin.holt.drop.SEND_INTERNAL"
        private const val OUTGOING_DIR = "outgoing"

        /** Something Holt Drop made (settings, details). */
        @Volatile private var pending: Outgoing? = null

        fun start(context: Context, outgoing: Outgoing) {
            pending = outgoing
            // Its own task (the activity's affinity): a settings import that brings the main
            // screen back to the top of Holt Drop's task doesn't close it mid-send.
            context.startActivity(
                Intent(context, SendActivity::class.java).setAction(ACTION_INTERNAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}
