package dev.erokhin.holt.drop.send

import java.io.InputStream

/**
 * What the TV sends: files (shared by another app, or made by Holt Drop) and/or one text or link.
 * [OutFile.open] is called once per transfer attempt, on a background thread.
 */
class Outgoing(val files: List<OutFile>, val text: String? = null) {
    init {
        require(files.isNotEmpty() || !text.isNullOrEmpty()) { "nothing to send" }
    }

    val totalBytes: Long get() = files.sumOf { it.size } + (text?.toByteArray()?.size ?: 0)

    /** A link (one URL and nothing else) opens in an app on the other side, not as text. */
    val isLink: Boolean get() = files.isEmpty() && text != null && URL.matches(text.trim())

    companion object {
        private val URL = Regex("""^https?://\S+$""", RegexOption.IGNORE_CASE)
    }
}

class OutFile(val name: String, val mimeType: String, val size: Long, val open: () -> InputStream)

/**
 * How one send went. [UNREACHABLE]: it failed before the other side asked its user (no
 * connection, a handshake that broke off), so another protocol may still try; [FAILED]: it broke
 * off after that, and trying again another way would ask twice.
 */
enum class SendResult { SENT, DECLINED, BUSY, UNREACHABLE, FAILED, CANCELLED }

/** Thrown by a sender when the transfer is cancelled from the TV. */
class SendCancelled : Exception("cancelled")

/** Progress of one send: bytes so far of [total]. Called from the sending thread. */
fun interface Progress {
    fun update(sent: Long, total: Long)
}
