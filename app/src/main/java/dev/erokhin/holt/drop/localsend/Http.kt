package dev.erokhin.holt.drop.localsend

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Just enough HTTP/1.1 for LocalSend: request line, headers, a body with Content-Length or
 * chunked encoding, keep-alive. No TLS: Holt Drop announces itself as `"protocol": "http"`.
 */
internal class HttpRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    /** The body, read on demand (exactly once). */
    val body: InputStream,
) {
    fun readBody(limit: Int = MAX_JSON): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = body.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > limit) throw IOException("body too large")
        }
        return out.toByteArray()
    }

    /** What's left of the body, so the next request on the connection starts at the right byte. */
    fun drain() {
        val buf = ByteArray(8192)
        while (body.read(buf) >= 0) Unit
    }

    companion object {
        const val MAX_JSON = 4 * 1024 * 1024
        private const val MAX_LINE = 16 * 1024

        /** The next request on [input], or null when the client closed the connection. */
        fun read(input: InputStream, output: OutputStream): HttpRequest? {
            var line = readLine(input) ?: return null
            while (line.isEmpty()) line = readLine(input) ?: return null // stray CRLF between requests
            val parts = line.split(' ')
            if (parts.size < 3) throw IOException("bad request line: $line")
            val headers = HashMap<String, String>()
            while (true) {
                val h = readLine(input) ?: throw IOException("connection closed in headers")
                if (h.isEmpty()) break
                val colon = h.indexOf(':')
                if (colon > 0) headers[h.substring(0, colon).trim().lowercase()] = h.substring(colon + 1).trim()
            }
            val target = parts[1]
            val path = target.substringBefore('?')
            val query = target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate {
                decode(it.substringBefore('=')) to decode(it.substringAfter('=', ""))
            }
            if (headers["expect"].equals("100-continue", ignoreCase = true)) {
                output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
                output.flush()
            }
            val body: InputStream = when {
                headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true -> ChunkedInput(input)
                else -> LimitedInput(input, headers["content-length"]?.toLongOrNull() ?: 0L)
            }
            return HttpRequest(parts[0].uppercase(), path, query, headers, body)
        }

        private fun decode(s: String) = runCatching { java.net.URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

        /** One line without CRLF, or null at the end of the stream. */
        fun readLine(input: InputStream): String? {
            val out = java.io.ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (out.size() == 0) null else out.toString(Charsets.UTF_8.name())
                if (b == '\n'.code) break
                if (b != '\r'.code) out.write(b)
                if (out.size() > MAX_LINE) throw IOException("line too long")
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }
}

internal object HttpResponse {
    private val REASONS = mapOf(
        200 to "OK", 204 to "No Content", 400 to "Bad Request", 401 to "Unauthorized",
        403 to "Forbidden", 404 to "Not Found", 409 to "Conflict", 422 to "Unprocessable Entity",
        429 to "Too Many Requests", 500 to "Internal Server Error",
    )

    fun write(output: OutputStream, status: Int, json: String? = null) {
        val body = json?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val head = buildString {
            append("HTTP/1.1 $status ${REASONS[status] ?: "Status"}\r\n")
            if (json != null) append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Connection: keep-alive\r\n\r\n")
        }
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }
}

/** At most [remaining] bytes of the underlying stream. */
internal class LimitedInput(private val input: InputStream, private var remaining: Long) : InputStream() {
    override fun read(): Int {
        if (remaining <= 0) return -1
        val b = input.read()
        if (b >= 0) remaining-- else throw IOException("connection closed in body")
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (remaining <= 0) return -1
        val n = input.read(b, off, minOf(len.toLong(), remaining).toInt())
        if (n < 0) throw IOException("connection closed in body")
        remaining -= n
        return n
    }
}

/** Transfer-Encoding: chunked. */
internal class ChunkedInput(private val input: InputStream) : InputStream() {
    private var left = 0L
    private var done = false

    private fun nextChunk(): Boolean {
        if (done) return false
        if (left > 0) return true
        val line = HttpRequest.readLine(input) ?: throw IOException("connection closed in chunk size")
        val size = line.substringBefore(';').trim().ifEmpty {
            // The CRLF after the previous chunk.
            HttpRequest.readLine(input)?.substringBefore(';')?.trim() ?: throw IOException("bad chunk")
        }.toLong(16)
        if (size == 0L) {
            while (HttpRequest.readLine(input)?.isNotEmpty() == true) Unit // trailers
            done = true
            return false
        }
        left = size
        return true
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (!nextChunk()) return -1
        val n = input.read(b, off, minOf(len.toLong(), left).toInt())
        if (n < 0) throw IOException("connection closed in chunk")
        left -= n
        return n
    }
}
