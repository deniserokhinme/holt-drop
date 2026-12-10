package dev.erokhin.holt.drop.service

import android.content.Context
import android.os.Handler
import dev.erokhin.holt.drop.Prefs
import dev.erokhin.holt.drop.consent.ConsentActivity
import dev.erokhin.holt.drop.consent.ConsentRegistry
import dev.erokhin.holt.drop.opener.Opener
import dev.erokhin.holt.drop.quickshare.FileOffer
import dev.erokhin.holt.drop.quickshare.QuickShareListener
import dev.erokhin.holt.drop.quickshare.RemoteDevice
import dev.erokhin.holt.drop.quickshare.TextKind
import dev.erokhin.holt.drop.quickshare.TransferRequest
import java.io.File

/**
 * What happens with an incoming transfer: decline when receiving is off, ask (or not, see
 * [Prefs.needsConsent]), then open what arrived. Quick Share calls in on its own threads;
 * everything here runs on the main thread.
 */
class IncomingHandler(private val context: Context, private val main: Handler) : QuickShareListener {

    override fun onTransferRequest(request: TransferRequest, decision: (Boolean) -> Unit) {
        main.post {
            if (!Prefs.receiving(context)) {
                decision(false)
            } else if (Prefs.needsConsent(context, request.device.name)) {
                ConsentRegistry.add(request, decision)
                ConsentActivity.launch(context, request.connectionId)
            } else {
                decision(true)
            }
        }
    }

    override fun onTextReceived(device: RemoteDevice, text: String, kind: TextKind) {
        main.post { Opener.openText(context, text, kind) }
    }

    override fun onFileReceived(device: RemoteDevice, file: File, offer: FileOffer) {
        main.post { Opener.openFile(context, file, offer.mimeType) }
    }

    override fun onConnectionClosed(connectionId: String, error: Throwable?) {
        main.post {
            ConsentRegistry.drop(connectionId)
            ConsentActivity.dismiss(connectionId)
        }
    }
}
