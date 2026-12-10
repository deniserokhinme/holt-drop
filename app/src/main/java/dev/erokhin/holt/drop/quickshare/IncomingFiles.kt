package dev.erokhin.holt.drop.quickshare

import com.google.protobuf.ByteString
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * The files of one transfer, written to [dir] chunk by chunk as they arrive. Unfinished files are
 * deleted when the connection ends early ([discardUnfinished]).
 */
internal class IncomingFiles(private val dir: File, private val log: (String) -> Unit) {

    private class Entry(val offer: FileOffer, val file: File) {
        var output: OutputStream? = null
        var received = 0L
    }

    private val entries = LinkedHashMap<Long, Entry>()

    val offers: List<FileOffer> get() = entries.values.map { it.offer }
    val isEmpty: Boolean get() = entries.isEmpty()

    operator fun contains(payloadId: Long) = payloadId in entries

    fun add(payloadId: Long, name: String, size: Long, mimeType: String) {
        dir.mkdirs()
        val clean = sanitizeName(name)
        entries[payloadId] = Entry(FileOffer(clean, size, mimeType), uniqueFile(dir, clean))
    }

    /** The transfer was accepted: create the files. */
    fun open() {
        for (entry in entries.values) entry.output = FileOutputStream(entry.file)
    }

    /**
     * Appends one chunk. Returns the finished file and its offer after the last chunk, else null.
     */
    fun write(payloadId: Long, offset: Long, body: ByteString, last: Boolean): Pair<File, FileOffer>? {
        val entry = entries[payloadId] ?: throw QuickShareProtocolException("Unknown file payload $payloadId")
        if (offset != entry.received) throw QuickShareProtocolException("File chunk offset $offset, expected ${entry.received}")
        val size = body.size()
        if (size > 0) {
            if (entry.received + size > entry.offer.size) {
                throw QuickShareProtocolException("File ${entry.offer.name} is larger than announced")
            }
            body.writeTo(entry.output ?: throw QuickShareProtocolException("File data before the transfer was accepted"))
            val total = entry.offer.size.coerceAtLeast(1)
            val before = entry.received * 10 / total
            entry.received += size
            val after = entry.received * 10 / total
            if (after != before) log("${entry.offer.name}: ${after * 10}%")
        }
        if (!last) return null
        entry.output?.close()
        entry.output = null
        entries.remove(payloadId)
        log("received file ${entry.file} (${entry.received} bytes)")
        return entry.file to entry.offer
    }

    fun discardUnfinished() {
        for (entry in entries.values) {
            runCatching { entry.output?.close() }
            if (entry.output != null || entry.received > 0) entry.file.delete()
        }
        entries.clear()
    }

    companion object {
        fun sanitizeName(name: String): String {
            val cleaned = name.replace(Regex("""[/\\:\u0000]"""), "_").trim().trimStart('.')
            return cleaned.ifEmpty { "received" }.take(200)
        }

        /** "photo.jpg", then "photo (1).jpg", "photo (2).jpg", … */
        fun uniqueFile(dir: File, name: String): File {
            var candidate = File(dir, name)
            if (!candidate.exists()) return candidate
            val dot = name.lastIndexOf('.')
            val base = if (dot > 0) name.substring(0, dot) else name
            val ext = if (dot > 0) name.substring(dot) else ""
            var counter = 1
            while (candidate.exists()) {
                candidate = File(dir, "$base ($counter)$ext")
                counter++
            }
            return candidate
        }
    }
}
