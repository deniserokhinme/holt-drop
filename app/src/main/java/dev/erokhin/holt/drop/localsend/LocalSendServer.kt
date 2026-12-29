package dev.erokhin.holt.drop.localsend

import dev.erokhin.holt.drop.quickshare.FileOffer
import dev.erokhin.holt.drop.quickshare.IncomingFiles
import dev.erokhin.holt.drop.quickshare.QsLogger
import dev.erokhin.holt.drop.quickshare.QuickShareListener
import dev.erokhin.holt.drop.quickshare.RemoteDevice
import dev.erokhin.holt.drop.quickshare.RemoteDeviceType
import dev.erokhin.holt.drop.quickshare.TextKind
import dev.erokhin.holt.drop.quickshare.TextOffer
import dev.erokhin.holt.drop.quickshare.TransferRequest
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * A LocalSend receiver (protocol v2, plain HTTP): the LocalSend app on iPhone, Mac, Windows and
 * Linux finds the TV over multicast ([LocalSendDiscovery]) and uploads to it here. Incoming
 * transfers go through the same [QuickShareListener] as Quick Share: same prompt, same opener.
 */
class LocalSendServer(
    private val alias: String,
    private val deviceModel: String,
    private val fingerprint: String,
    private val listener: QuickShareListener,
    private val downloadDir: File,
    private val log: QsLogger,
) {
    private class Upload(val id: String, val offer: FileOffer, val token: String, val sha256: String?)

    private class Session(val id: String, val device: RemoteDevice, val files: MutableMap<String, Upload>) {
        @Volatile var lastActivity = System.currentTimeMillis()
    }

    private var serverSocket: ServerSocket? = null
    private var discovery: LocalSendDiscovery? = null
    private val running = AtomicBoolean(false)

    /** Open client connections: closed on [stop], or a kept-alive one would still reach this instance. */
    private val clients = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
    private val random = SecureRandom()
    private val lock = Any()

    /** The one transfer in progress (LocalSend receivers take one sender at a time). */
    private var session: Session? = null

    /** A prompt is showing for a prepare-upload: later senders get 409 meanwhile. */
    private var asking = false

    /** The prompt on screen: its connection ID and how to take it back (the sender cancelled). */
    private var pendingAsk: Pair<String, () -> Unit>? = null

    val port: Int get() = serverSocket?.localPort ?: 0

    fun start() {
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(java.net.InetSocketAddress(PORT))
        }
        serverSocket = socket
        running.set(true)
        thread(name = "localsend-accept", isDaemon = true) { acceptLoop(socket) }
        discovery = LocalSendDiscovery(::info, fingerprint, log).also { it.start() }
        log.log("LocalSend: listening on $PORT")
    }

    fun stop() {
        running.set(false)
        discovery?.stop()
        discovery = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        clients.toList().forEach { runCatching { it.close() } }
        synchronized(lock) { session?.let { endSession(it, IOException("receiver stopped")) } }
    }

    /** Our device info, as announced and as answered to /register and /info. */
    internal fun info(announce: Boolean? = null): JSONObject = JSONObject().apply {
        put("alias", alias)
        put("version", PROTOCOL_VERSION)
        put("deviceModel", deviceModel)
        put("deviceType", "desktop") // no "tv" in the protocol; desktop gets a screen icon
        put("fingerprint", fingerprint)
        put("port", PORT)
        put("protocol", "http")
        put("download", false)
        if (announce != null) put("announce", announce)
    }

    // region HTTP

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            val client = try {
                socket.accept()
            } catch (e: IOException) {
                if (running.get()) log.log("LocalSend: accept failed: $e")
                break
            }
            thread(name = "localsend-conn", isDaemon = true) { serve(client) }
        }
    }

    private fun serve(client: Socket) {
        clients += client
        if (!running.get()) runCatching { client.close() }
        client.use {
            runCatching { it.soTimeout = READ_TIMEOUT_MS }
            val input = it.getInputStream().buffered()
            val output = it.getOutputStream().buffered()
            try {
                while (running.get()) {
                    val request = HttpRequest.read(input, output) ?: break
                    val ip = it.inetAddress.hostAddress ?: "?"
                    val (status, json) = try {
                        route(request, ip)
                    } catch (e: Exception) {
                        log.log("LocalSend: ${request.method} ${request.path} failed: $e")
                        500 to null
                    }
                    request.drain()
                    HttpResponse.write(output, status, json)
                    if (request.headers["connection"].equals("close", ignoreCase = true)) break
                }
            } catch (e: SocketException) {
                // The sender went away.
            } catch (e: IOException) {
                if (running.get()) log.log("LocalSend: connection from ${it.inetAddress.hostAddress}: $e")
            } finally {
                clients -= client
            }
        }
    }

    private fun route(request: HttpRequest, ip: String): Pair<Int, String?> {
        val path = request.path.removePrefix("/api/localsend/v2").removePrefix("/api/localsend/v1")
        return when (request.method to path) {
            "POST" to "/register" -> {
                // A LocalSend app answering our announcement: a device the TV can send to.
                runCatching { LocalSendPeers.seen(JSONObject(String(request.readBody(), Charsets.UTF_8)), ip) }
                200 to info().toString()
            }
            "GET" to "/info" -> 200 to info().toString()
            "POST" to "/info" -> 200 to info().toString()
            "POST" to "/prepare-upload" -> prepareUpload(JSONObject(String(request.readBody(), Charsets.UTF_8)), ip)
            "POST" to "/upload" -> upload(request)
            "POST" to "/cancel" -> cancel(request.query["sessionId"])
            else -> 404 to null
        }
    }

    // endregion

    // region Transfer

    private fun prepareUpload(body: JSONObject, ip: String): Pair<Int, String?> {
        val info = body.optJSONObject("info") ?: return 400 to null
        val filesJson = body.optJSONObject("files") ?: return 400 to null
        val device = RemoteDevice(
            name = info.optString("alias").takeIf { it.isNotBlank() },
            type = when (info.optString("deviceType")) {
                "mobile" -> RemoteDeviceType.PHONE
                "desktop" -> RemoteDeviceType.LAPTOP
                else -> RemoteDeviceType.UNKNOWN
            },
        )
        val uploads = filesJson.keys().asSequence().mapNotNull { key ->
            val f = filesJson.optJSONObject(key) ?: return@mapNotNull null
            val id = f.optString("id").ifEmpty { key }
            Upload(
                id = id,
                offer = FileOffer(
                    name = IncomingFiles.sanitizeName(f.optString("fileName")),
                    size = f.optLong("size", -1),
                    mimeType = f.optString("fileType").ifEmpty { "application/octet-stream" },
                ),
                token = "",
                sha256 = f.optString("sha256").takeIf { it.length == 64 }?.lowercase(),
            ) to f.optString("preview").takeIf { !f.isNull("preview") && it.isNotEmpty() }
        }.toList()
        if (uploads.isEmpty()) return 400 to null

        synchronized(lock) {
            session?.let { if (System.currentTimeMillis() - it.lastActivity > SESSION_IDLE_MS) endSession(it, IOException("idle")) }
            if (session != null || asking) return 409 to null
            asking = true
        }
        try {
            // A text message: LocalSend sends it as a .txt "file" whose content is the preview.
            val text = uploads.singleOrNull()?.takeIf { (u, preview) -> preview != null && u.offer.mimeType.startsWith("text/") }?.second
            val connectionId = "ls-" + UUID.randomUUID()
            val request = TransferRequest(
                connectionId = connectionId,
                device = device,
                pin = "",
                texts = if (text != null) listOf(TextOffer(text.take(500), textKind(text))) else emptyList(),
                files = if (text != null) emptyList() else uploads.map { it.first.offer },
            )
            log.log("LocalSend: ${device.displayName} ($ip) offers ${request.texts.size} text(s), ${request.files.size} file(s)")
            if (!ask(request)) {
                listener.onConnectionClosed(connectionId, null)
                return 403 to null
            }
            if (text != null) {
                listener.onTextReceived(device, text, textKind(text))
                listener.onConnectionClosed(connectionId, null)
                return 204 to null
            }
            val files = LinkedHashMap<String, Upload>()
            for ((u, _) in uploads) files[u.id] = Upload(u.id, u.offer, newToken(), u.sha256)
            val s = Session(connectionId, device, files)
            synchronized(lock) { session = s }
            val response = JSONObject().apply {
                put("sessionId", s.id)
                put("files", JSONObject().apply { files.values.forEach { put(it.id, it.token) } })
            }
            return 200 to response.toString()
        } finally {
            synchronized(lock) { asking = false }
        }
    }

    /** Blocks this connection thread until the user decides (or the prompt times out). */
    private fun ask(request: TransferRequest): Boolean {
        val latch = CountDownLatch(1)
        val accepted = AtomicBoolean(false)
        synchronized(lock) { pendingAsk = request.connectionId to { latch.countDown() } }
        try {
            listener.onTransferRequest(request) { ok ->
                accepted.set(ok)
                latch.countDown()
            }
            if (!latch.await(DECISION_TIMEOUT_S, TimeUnit.SECONDS)) {
                listener.onConnectionClosed(request.connectionId, null)
                return false
            }
            return accepted.get()
        } finally {
            synchronized(lock) { pendingAsk = null }
        }
    }

    private fun upload(request: HttpRequest): Pair<Int, String?> {
        val sessionId = request.query["sessionId"]
        val fileId = request.query["fileId"]
        val token = request.query["token"]
        if (sessionId == null || fileId == null || token == null) return 400 to null
        val (s, upload) = synchronized(lock) {
            val s = session ?: return 409 to null
            if (s.id != sessionId) return 409 to null
            val u = s.files[fileId]?.takeIf { it.token == token } ?: return 403 to null
            s.files.remove(fileId) // not twice
            s.lastActivity = System.currentTimeMillis()
            s to u
        }
        downloadDir.mkdirs()
        val file = IncomingFiles.uniqueFile(downloadDir, upload.offer.name)
        val digest = MessageDigest.getInstance("SHA-256")
        var received = 0L
        try {
            FileOutputStream(file).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = request.body.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    digest.update(buf, 0, n)
                    received += n
                    s.lastActivity = System.currentTimeMillis()
                }
            }
        } catch (e: IOException) {
            file.delete()
            synchronized(lock) { if (session === s) endSession(s, e) }
            throw e
        }
        if (upload.sha256 != null && digest.digest().joinToString("") { "%02x".format(it) } != upload.sha256) {
            file.delete()
            log.log("LocalSend: ${upload.offer.name}: checksum mismatch")
            synchronized(lock) { if (session === s && s.files.isEmpty()) endSession(s, IOException("checksum mismatch")) }
            return 422 to null
        }
        log.log("LocalSend: received ${file.name} ($received bytes)")
        listener.onFileReceived(s.device, file, upload.offer.copy(size = received))
        synchronized(lock) { if (session === s && s.files.isEmpty()) endSession(s, null) }
        return 200 to null
    }

    private fun cancel(sessionId: String?): Pair<Int, String?> {
        synchronized(lock) {
            val s = session
            if (s != null && (sessionId == null || s.id == sessionId)) endSession(s, IOException("cancelled by sender"))
            // Cancelled while the prompt is still up: close it and free the receiver.
            pendingAsk?.let { (id, reject) ->
                listener.onConnectionClosed(id, IOException("cancelled by sender"))
                reject()
            }
        }
        return 200 to null
    }

    /** Under [lock]. */
    private fun endSession(s: Session, error: Throwable?) {
        if (session === s) session = null
        listener.onConnectionClosed(s.id, error)
    }

    private fun newToken(): String = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    // endregion

    companion object {
        const val PORT = 53317
        const val PROTOCOL_VERSION = "2.1"
        private const val READ_TIMEOUT_MS = 60_000
        private const val DECISION_TIMEOUT_S = 70L
        private const val SESSION_IDLE_MS = 2 * 60 * 1000L

        private val URL = Regex("""^(https?://|www\.)\S+$""", RegexOption.IGNORE_CASE)

        fun textKind(text: String): TextKind = if (URL.matches(text.trim())) TextKind.URL else TextKind.TEXT

        /** A random fingerprint: in HTTP mode LocalSend only uses it to tell devices (and itself) apart. */
        fun newFingerprint(): String = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
    }
}
