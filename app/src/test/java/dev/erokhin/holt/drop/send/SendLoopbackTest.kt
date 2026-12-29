package dev.erokhin.holt.drop.send

import dev.erokhin.holt.drop.localsend.LocalSendPeers
import dev.erokhin.holt.drop.localsend.LocalSendSender
import dev.erokhin.holt.drop.localsend.LocalSendServer
import dev.erokhin.holt.drop.quickshare.FileOffer
import dev.erokhin.holt.drop.quickshare.QsAdvertising
import dev.erokhin.holt.drop.quickshare.QsLogger
import dev.erokhin.holt.drop.quickshare.QuickShareListener
import dev.erokhin.holt.drop.quickshare.QuickShareSender
import dev.erokhin.holt.drop.quickshare.QuickShareServer
import dev.erokhin.holt.drop.quickshare.RemoteDevice
import dev.erokhin.holt.drop.quickshare.TextKind
import dev.erokhin.holt.drop.quickshare.TransferRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * The TV's senders against its own receivers, on localhost: what goes out of [QuickShareSender]
 * and [LocalSendSender] must come out of [QuickShareServer] and [LocalSendServer] the same.
 */
class SendLoopbackTest {
    private val log = QsLogger { println(it) }
    private lateinit var dir: File

    /** Accepts (or not), and keeps what arrives. */
    private inner class Receiver(private val accept: Boolean = true) : QuickShareListener {
        val files = CopyOnWriteArrayList<Pair<File, FileOffer>>()
        val texts = CopyOnWriteArrayList<Pair<String, TextKind>>()
        val done = CountDownLatch(1)
        var pin: String? = null

        override fun onTransferRequest(request: TransferRequest, decision: (Boolean) -> Unit) {
            pin = request.pin
            decision(accept)
        }

        override fun onTextReceived(device: RemoteDevice, text: String, kind: TextKind) {
            texts += text to kind
            done.countDown()
        }

        override fun onFileReceived(device: RemoteDevice, file: File, offer: FileOffer) {
            files += file to offer
            done.countDown()
        }
    }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("holt-send").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun bytesFile(name: String, data: ByteArray, mime: String = "application/octet-stream") =
        OutFile(name, mime, data.size.toLong()) { data.inputStream() }

    // region Quick Share

    private fun quickShare(receiver: Receiver, outgoing: Outgoing): Pair<SendResult, String?> {
        val server = QuickShareServer("TV", receiver, File(dir, "qs"), log)
        val port = server.start(0)
        try {
            var senderPin: String? = null
            val sender = QuickShareSender("SEND", "Phone test", QsAdvertising.endpointInfo("Phone test", QsAdvertising.DEVICE_TYPE_LAPTOP), log)
            val result = sender.send(InetSocketAddress(InetAddress.getLoopbackAddress(), port), outgoing, { _, _ -> }, AtomicBoolean(false)) { senderPin = it }
            return result to senderPin
        } finally {
            server.stop()
        }
    }

    @Test
    fun quickShareFile() {
        val data = Random(1).nextBytes(1_300_000) // three chunks
        val receiver = Receiver()
        val (result, pin) = quickShare(receiver, Outgoing(listOf(bytesFile("video.mp4", data, "video/mp4"))))
        assertEquals(SendResult.SENT, result)
        assertEquals("both sides show the same PIN", receiver.pin, pin)
        receiver.done.await(5, TimeUnit.SECONDS)
        val (file, offer) = receiver.files.single()
        assertEquals("video.mp4", offer.name)
        assertArrayEquals(data, file.readBytes())
    }

    @Test
    fun quickShareTwoFiles() {
        val a = Random(2).nextBytes(10_000)
        val b = Random(3).nextBytes(600_000)
        val receiver = Receiver()
        val (result, _) = quickShare(receiver, Outgoing(listOf(bytesFile("a.bin", a), bytesFile("b.bin", b))))
        assertEquals(SendResult.SENT, result)
        Thread.sleep(500)
        val got = receiver.files.associate { (f, o) -> o.name to f.readBytes() }
        assertArrayEquals(a, got.getValue("a.bin"))
        assertArrayEquals(b, got.getValue("b.bin"))
    }

    @Test
    fun quickShareLink() {
        val receiver = Receiver()
        val (result, _) = quickShare(receiver, Outgoing(emptyList(), "https://example.com/x"))
        assertEquals(SendResult.SENT, result)
        receiver.done.await(5, TimeUnit.SECONDS)
        assertEquals("https://example.com/x" to TextKind.URL, receiver.texts.single())
    }

    @Test
    fun quickShareDeclined() {
        val (result, _) = quickShare(Receiver(accept = false), Outgoing(listOf(bytesFile("a.bin", ByteArray(10)))))
        assertEquals(SendResult.DECLINED, result)
    }

    /** Nobody was asked: the send window may try the device's next protocol. */
    @Test
    fun quickShareUnreachable() {
        val port = java.net.ServerSocket(0).use { it.localPort } // free, nothing listens
        val sender = QuickShareSender("SEND", "Phone test", QsAdvertising.endpointInfo("Phone test", QsAdvertising.DEVICE_TYPE_LAPTOP), log)
        val result = sender.send(InetSocketAddress(InetAddress.getLoopbackAddress(), port), Outgoing(emptyList(), "hi"), { _, _ -> }, AtomicBoolean(false)) { }
        assertEquals(SendResult.UNREACHABLE, result)
    }

    // endregion

    // region LocalSend

    private fun localSend(receiver: Receiver, outgoing: Outgoing): SendResult {
        val server = LocalSendServer("TV", "test", "receiver-fingerprint", receiver, File(dir, "ls"), log)
        server.start()
        try {
            val peer = LocalSendPeers.Peer("TV", "127.0.0.1", LocalSendServer.PORT, https = false, fingerprint = "receiver-fingerprint", deviceType = "desktop", deviceModel = null, seen = 0)
            val info = JSONObject().put("alias", "Sender test").put("version", "2.1").put("deviceType", "desktop")
                .put("fingerprint", "sender-fingerprint").put("port", LocalSendServer.PORT).put("protocol", "http")
            return LocalSendSender(info, log).send(peer, outgoing, { _, _ -> }, AtomicBoolean(false))
        } finally {
            server.stop()
        }
    }

    @Test
    fun localSendFiles() {
        val a = Random(4).nextBytes(200_000)
        val b = Random(5).nextBytes(1234)
        val receiver = Receiver()
        assertEquals(SendResult.SENT, localSend(receiver, Outgoing(listOf(bytesFile("a.jpg", a, "image/jpeg"), bytesFile("b.txt", b)))))
        val got = receiver.files.associate { (f, o) -> o.name to f.readBytes() }
        assertArrayEquals(a, got.getValue("a.jpg"))
        assertArrayEquals(b, got.getValue("b.txt"))
    }

    @Test
    fun localSendText() {
        val receiver = Receiver()
        assertEquals(SendResult.SENT, localSend(receiver, Outgoing(emptyList(), "https://example.com/y")))
        assertEquals("https://example.com/y" to TextKind.URL, receiver.texts.single())
    }

    @Test
    fun localSendDeclined() {
        assertEquals(SendResult.DECLINED, localSend(Receiver(accept = false), Outgoing(listOf(bytesFile("a.bin", ByteArray(10))))))
    }

    // endregion
}
