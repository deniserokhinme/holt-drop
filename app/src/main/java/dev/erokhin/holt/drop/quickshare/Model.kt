package dev.erokhin.holt.drop.quickshare

import java.io.File

/** Device type bits from the Quick Share endpoint info (see PROTOCOL.md in NearDrop). */
enum class RemoteDeviceType {
    UNKNOWN, PHONE, TABLET, LAPTOP, CAR, FOLDABLE, XR;

    companion object {
        fun fromRaw(value: Int): RemoteDeviceType = entries.getOrElse(value) { UNKNOWN }
    }
}

data class RemoteDevice(val name: String?, val type: RemoteDeviceType) {
    val displayName: String get() = name ?: "Unknown device"
}

enum class TextKind { TEXT, URL, ADDRESS, PHONE_NUMBER }

data class TextOffer(val title: String, val kind: TextKind)

data class FileOffer(val name: String, val size: Long, val mimeType: String)

/** What the sender wants to transfer; shown to the user before accepting. */
data class TransferRequest(
    val connectionId: String,
    val device: RemoteDevice,
    /** 4-digit code the sender shows on its screen too. */
    val pin: String,
    val texts: List<TextOffer>,
    val files: List<FileOffer>,
)

interface QuickShareListener {
    /**
     * Called on a connection thread. Call [decision] exactly once, from any thread.
     * Not deciding keeps the sender waiting until it times out.
     */
    fun onTransferRequest(request: TransferRequest, decision: (accepted: Boolean) -> Unit)

    fun onTextReceived(device: RemoteDevice, text: String, kind: TextKind)

    fun onFileReceived(device: RemoteDevice, file: File, offer: FileOffer)

    fun onConnectionClosed(connectionId: String, error: Throwable?) {}
}

fun interface QsLogger {
    fun log(message: String)
}

class QuickShareProtocolException(message: String) : Exception(message)
