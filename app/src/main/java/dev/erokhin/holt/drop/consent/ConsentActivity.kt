package dev.erokhin.holt.drop.consent

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import dev.erokhin.holt.drop.Prefs
import dev.erokhin.holt.drop.R
import dev.erokhin.holt.drop.i18n.Languages
import dev.erokhin.holt.drop.quickshare.TextKind
import dev.erokhin.holt.drop.quickshare.TransferRequest
import java.lang.ref.WeakReference

/** "Accept from <device>? PIN 1234" prompt. Back/close counts as reject. */
class ConsentActivity : Activity() {

    private var connectionId: String? = null
    private var decided = false

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(Languages.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_consent)
        setFinishOnTouchOutside(false)
        bind(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // A newer request replaces the one on screen; the old one is rejected.
        decide(false)
        decided = false
        bind(intent)
    }

    private fun bind(intent: Intent) {
        val id = intent.getStringExtra(EXTRA_CONNECTION_ID)
        val request = id?.let { ConsentRegistry.get(it) }
        if (request == null) {
            finish()
            return
        }
        connectionId = id
        current = WeakReference(this)
        findViewById<TextView>(R.id.consent_title).text =
            getString(R.string.consent_title, request.device.displayName)
        findViewById<TextView>(R.id.consent_details).text = describe(request)
        findViewById<TextView>(R.id.consent_pin).apply {
            // LocalSend has no PIN.
            visibility = if (request.pin.isEmpty()) View.GONE else View.VISIBLE
            text = getString(R.string.consent_pin, request.pin)
        }
        val accept = findViewById<Button>(R.id.accept)
        accept.setOnClickListener { decide(true); finish() }
        findViewById<Button>(R.id.reject).setOnClickListener { decide(false); finish() }
        // "Always from …" remembers the sender, unless the user wants a prompt every time.
        val name = request.device.name
        findViewById<Button>(R.id.always).apply {
            visibility = if (name != null && Prefs.ask(this@ConsentActivity) != Prefs.Ask.EVERY_TIME) View.VISIBLE else View.GONE
            text = getString(R.string.always_from, name ?: "")
            setOnClickListener {
                if (name != null) Prefs.trustDevice(this@ConsentActivity, name)
                decide(true)
                finish()
            }
        }
        accept.requestFocus()
    }

    private fun describe(request: TransferRequest): String = buildString {
        request.texts.forEach { appendLine("${getString(it.kind.label)}: ${it.title}") }
        request.files.forEach { appendLine("${it.name} — ${formatSize(it.size)} (${it.mimeType})") }
    }.trim()

    private val TextKind.label: Int
        get() = when (this) {
            TextKind.TEXT -> R.string.kind_text
            TextKind.URL -> R.string.kind_url
            TextKind.ADDRESS -> R.string.kind_address
            TextKind.PHONE_NUMBER -> R.string.kind_phone
        }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1 shl 30 -> String.format("%.1f GB", bytes / (1 shl 30).toDouble())
        bytes >= 1 shl 20 -> String.format("%.1f MB", bytes / (1 shl 20).toDouble())
        bytes >= 1 shl 10 -> String.format("%.1f KB", bytes / (1 shl 10).toDouble())
        else -> "$bytes B"
    }

    private fun decide(accepted: Boolean) {
        if (decided) return
        decided = true
        connectionId?.let { ConsentRegistry.decide(it, accepted) }
    }

    override fun onDestroy() {
        if (isFinishing) decide(false)
        if (current?.get() === this) current = null
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_CONNECTION_ID = "connection_id"
        private var current: WeakReference<ConsentActivity>? = null

        fun launch(context: Context, connectionId: String) {
            context.startActivity(
                Intent(context, ConsentActivity::class.java)
                    .putExtra(EXTRA_CONNECTION_ID, connectionId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }

        /** The sender gave up; close the prompt if it is still showing this request. */
        fun dismiss(connectionId: String) {
            val activity = current?.get() ?: return
            if (activity.connectionId == connectionId) {
                activity.decided = true
                activity.finish()
            }
        }
    }
}
