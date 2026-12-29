package dev.erokhin.holt.drop.protocol

import android.content.Context
import android.os.Build
import dev.erokhin.holt.drop.Prefs
import dev.erokhin.holt.drop.quickshare.QsAdvertising
import dev.erokhin.holt.drop.quickshare.QsLogger
import java.io.File

/**
 * The TV, as every protocol presents it: the name phones see and the identities that keep it the
 * same device across restarts. Read from [Prefs] on each use, so a server started again after a
 * rename announces the new name.
 */
class DeviceContext(val android: Context, val log: QsLogger) {
    /** The name phones list (Name this TV, or the TV's own). */
    val name: String get() = Prefs.deviceName(android)

    val model: String get() = Build.MODEL

    /** Quick Share: the 4-character endpoint ID and the random part of the endpoint info. */
    val endpointId: String get() = Prefs.endpointId(android)
    val endpointRandom: ByteArray get() = Prefs.endpointRandom(android)

    /** Quick Share: name, device type and the random part, as in the mDNS record. */
    val endpointInfo: ByteArray get() = QsAdvertising.endpointInfo(name, DEVICE_TYPE, endpointRandom)

    /** LocalSend: the fingerprint the TV announces. */
    val localSendFingerprint: String get() = Prefs.localSendFingerprint(android)

    /** Where received files go before they open. */
    val downloadDir: File get() = File(android.cacheDir, "received")

    companion object {
        /** Quick Share has no TV; a laptop gets a screen icon. */
        const val DEVICE_TYPE = QsAdvertising.DEVICE_TYPE_LAPTOP
    }
}
