package dev.erokhin.holt.drop.localsend

import android.annotation.SuppressLint
import dev.erokhin.holt.drop.quickshare.QsLogger
import dev.erokhin.holt.drop.send.OutFile
import dev.erokhin.holt.drop.send.Outgoing
import dev.erokhin.holt.drop.send.Progress
import dev.erokhin.holt.drop.send.SendCancelled
import dev.erokhin.holt.drop.send.SendResult
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager

/** The certificate the TV shows a LocalSend app over HTTPS, and its fingerprint ([ClientIdentity]). */
class ClientCertificate(val keyManager: X509KeyManager, val fingerprint: String)

/**
 * Sends to a LocalSend app (protocol v2): prepare-upload (the phone asks its user), then one
 * upload per file. A text goes the way LocalSend sends messages: a .txt "file" whose content is
 * in `preview`, which the receiver shows without an upload.
 *
 * LocalSend apps speak HTTPS with a self-signed certificate; its SHA-256 is the device's
 * fingerprint, so that's what is checked instead of a certificate chain. They want one from the
 * sender too ([client]), and then the sender's fingerprint must be that certificate's.
 */
class LocalSendSender(
    /** Our device info (alias, fingerprint, …) as in announcements. */
    private val ourInfo: JSONObject,
    private val log: QsLogger,
    private val client: ClientCertificate? = null,
) {
    @Volatile private var current: HttpURLConnection? = null

    fun send(peer: LocalSendPeers.Peer, outgoing: Outgoing, progress: Progress, cancelled: AtomicBoolean): SendResult {
        val base = "${if (peer.https) "https" else "http"}://${hostPart(peer.ip)}:${peer.port}/api/localsend/v2"
        val ids = outgoing.files.indices.map { "f$it" }
        val textBytes = outgoing.text?.toByteArray()
        val files = JSONObject()
        outgoing.files.forEachIndexed { i, f ->
            files.put(ids[i], JSONObject().apply {
                put("id", ids[i])
                put("fileName", f.name)
                put("size", f.size)
                put("fileType", f.mimeType)
            })
        }
        val textName = "${UUID.randomUUID()}.txt"
        outgoing.text?.let { text ->
            files.put("text", JSONObject().apply {
                put("id", "text")
                put("fileName", textName)
                put("size", textBytes!!.size)
                put("fileType", "text/plain")
                put("preview", text)
            })
        }
        // Over HTTPS the receiver checks the fingerprint against our certificate (403 otherwise).
        val info = if (peer.https && client != null) JSONObject(ourInfo.toString()).put("fingerprint", client.fingerprint) else ourInfo
        val body = JSONObject().put("info", info).put("files", files).toString().toByteArray()

        log.log("LocalSend → ${peer.alias} (${peer.ip}): ${outgoing.files.size} file(s)${if (outgoing.text != null) " + text" else ""}")
        // Waits while the phone asks its user.
        val prepare = open("$base/prepare-upload", peer, readTimeoutMs = DECISION_TIMEOUT_MS)
        // Connecting first: if that fails, the phone never heard of it and another protocol may try.
        try {
            prepare.requestMethod = "POST"
            prepare.doOutput = true
            prepare.setRequestProperty("Content-Type", "application/json")
            prepare.setFixedLengthStreamingMode(body.size)
            prepare.connect()
        } catch (e: IOException) {
            prepare.disconnect()
            if (cancelled.get()) return SendResult.CANCELLED
            log.log("LocalSend → ${peer.alias}: can't connect: $e")
            return SendResult.UNREACHABLE
        }
        val (status, answer) = try {
            prepare.outputStream.use { it.write(body) }
            val code = prepare.responseCode
            code to (if (code == 200) prepare.inputStream.use { String(it.readBytes()) } else null)
        } catch (e: IOException) {
            if (cancelled.get()) {
                // The phone may still be asking: no session yet, so a cancel without one
                // (what a receiver takes as "the sender gave up").
                cancel(base, null, peer)
                return SendResult.CANCELLED
            }
            log.log("LocalSend → ${peer.alias}: $e")
            return SendResult.FAILED
        } finally {
            prepare.disconnect()
        }
        log.log("LocalSend → ${peer.alias}: prepare-upload $status")
        when (status) {
            200 -> Unit
            204 -> return SendResult.SENT.also { progress.update(outgoing.totalBytes, outgoing.totalBytes) } // text only: shown
            403 -> return SendResult.DECLINED
            409, 429 -> return SendResult.BUSY
            else -> {
                log.log("LocalSend → ${peer.alias}: prepare-upload answered $status")
                return SendResult.FAILED
            }
        }
        val json = JSONObject(answer ?: "{}")
        val session = json.optString("sessionId")
        val tokens = json.optJSONObject("files") ?: JSONObject()

        val total = outgoing.totalBytes
        var sent = 0L
        // The files, and the text if the receiver wants it uploaded too (next to files it may).
        val uploads = outgoing.files.mapIndexed { i, f -> ids[i] to f } +
            listOfNotNull(textBytes?.let { b -> "text" to OutFile(textName, "text/plain", b.size.toLong()) { b.inputStream() } })
        try {
            for ((id, f) in uploads) {
                if (cancelled.get()) throw SendCancelled()
                val token = tokens.optString(id)
                if (token.isEmpty()) { // skipped by the receiver, or a text shown from its preview
                    sent += f.size
                    continue
                }
                val q = "sessionId=${enc(session)}&fileId=${enc(id)}&token=${enc(token)}"
                val upload = open("$base/upload?$q", peer, readTimeoutMs = 60_000)
                try {
                    upload.requestMethod = "POST"
                    upload.doOutput = true
                    upload.setRequestProperty("Content-Type", f.mimeType)
                    upload.setFixedLengthStreamingMode(f.size)
                    f.open().use { input ->
                        upload.outputStream.use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (cancelled.get()) throw SendCancelled()
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                sent += n
                                progress.update(sent, total)
                            }
                        }
                    }
                    val code = upload.responseCode
                    if (code !in 200..299) {
                        log.log("LocalSend → ${peer.alias}: upload of ${f.name} answered $code")
                        return if (code == 403) SendResult.DECLINED else SendResult.FAILED
                    }
                } finally {
                    upload.disconnect()
                }
            }
        } catch (e: SendCancelled) {
            cancel(base, session, peer)
            return SendResult.CANCELLED
        } catch (e: IOException) {
            if (cancelled.get()) {
                cancel(base, session, peer)
                return SendResult.CANCELLED
            }
            log.log("LocalSend → ${peer.alias}: $e")
            return SendResult.FAILED
        }
        progress.update(total, total)
        return SendResult.SENT
    }

    /** Stops a request that is waiting (the phone's prompt, an upload). */
    fun abort() {
        runCatching { current?.disconnect() }
    }

    private fun cancel(base: String, session: String?, peer: LocalSendPeers.Peer) {
        runCatching {
            val c = open(if (session != null) "$base/cancel?sessionId=${enc(session)}" else "$base/cancel", peer, readTimeoutMs = 5_000)
            c.requestMethod = "POST"
            c.responseCode
            c.disconnect()
        }
    }

    private fun open(url: String, peer: LocalSendPeers.Peer, readTimeoutMs: Int): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 5_000
        c.readTimeout = readTimeoutMs
        c.useCaches = false
        if (c is HttpsURLConnection) {
            c.sslSocketFactory = pinned(peer.fingerprint, client).socketFactory
            c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true } // a LAN IP; the fingerprint is the check
        }
        current = c
        return c
    }

    private companion object {
        /** LocalSend's own prompt waits a few minutes. */
        const val DECISION_TIMEOUT_MS = 3 * 60 * 1000

        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

        fun hostPart(ip: String) = if (':' in ip) "[$ip]" else ip

        /** Trusts exactly the certificate whose SHA-256 is [fingerprint] (none, if it isn't a hash). */
        fun pinned(fingerprint: String, client: ClientCertificate?): SSLContext {
            val expected = fingerprint.lowercase().takeIf { it.matches(Regex("[0-9a-f]{64}")) }
            // LocalSend certificates are self-signed: pinned to the fingerprint the device announced.
            @SuppressLint("CustomX509TrustManager")
            val trust = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) {
                    // Anyone on the network can announce a device: without a real fingerprint
                    // there is nothing to tell it from an impostor.
                    if (expected == null) throw java.security.cert.CertificateException("no fingerprint to check against")
                    val actual = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded).joinToString("") { "%02x".format(it) }
                    if (actual != expected) throw java.security.cert.CertificateException("not the device's certificate")
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            return SSLContext.getInstance("TLS").apply { init(client?.let { arrayOf(it.keyManager) }, arrayOf(trust), null) }
        }
    }
}
