package dev.erokhin.holt.drop.ble

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue

/** Blocking stream fed with byte chunks; [end] makes reads return -1 once the chunks are used up. */
internal class QueueInputStream : InputStream() {
    private val chunks = LinkedBlockingQueue<ByteArray>()
    private var current = ByteArray(0)
    private var pos = 0

    fun push(bytes: ByteArray) {
        if (bytes.isNotEmpty()) chunks += bytes
    }

    fun end() {
        chunks += END
    }

    private fun fill(): Boolean {
        while (pos >= current.size) {
            val next = chunks.take()
            if (next === END) {
                chunks += END // stays ended for the next read
                return false
            }
            current = next
            pos = 0
        }
        return true
    }

    override fun read(): Int = if (fill()) current[pos++].toInt() and 0xFF else -1

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!fill()) return -1
        val n = minOf(len, current.size - pos)
        System.arraycopy(current, pos, b, off, n)
        pos += n
        return n
    }

    override fun available(): Int = current.size - pos

    private companion object {
        val END = ByteArray(0)
    }
}

/**
 * Collects the [4-byte length][frame] units the connection writes and, on flush, hands each
 * complete one to [onFrame].
 */
internal class FrameOutputStream(private val onFrame: (ByteArray) -> Unit) : OutputStream() {
    private val buffer = ByteArrayOutputStream()

    override fun write(b: Int) {
        buffer.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        buffer.write(b, off, len)
    }

    override fun flush() {
        val data = buffer.toByteArray()
        var start = 0
        while (data.size - start >= 4) {
            val length = ((data[start].toInt() and 0xFF) shl 24) or ((data[start + 1].toInt() and 0xFF) shl 16) or
                ((data[start + 2].toInt() and 0xFF) shl 8) or (data[start + 3].toInt() and 0xFF)
            if (data.size - start < 4 + length) break
            onFrame(data.copyOfRange(start, start + 4 + length))
            start += 4 + length
        }
        buffer.reset()
        if (start < data.size) buffer.write(data, start, data.size - start)
    }
}
