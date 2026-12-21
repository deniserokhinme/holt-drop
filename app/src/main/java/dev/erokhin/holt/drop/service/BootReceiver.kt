package dev.erokhin.holt.drop.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.erokhin.holt.drop.Prefs
import dev.erokhin.holt.drop.ui.MainActivity

/**
 * Starts the receiver after a reboot and after the app is updated. An update started from the
 * Holt Drop screen closes it, so that one opens the screen again (Android may not allow it from
 * the background; then it simply stays closed).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> HoltDropService.start(context)
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                HoltDropService.start(context)
                if (Prefs.relaunchAfterUpdate(context)) {
                    Prefs.setRelaunchAfterUpdate(context, false)
                    runCatching {
                        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
            }
        }
    }
}
