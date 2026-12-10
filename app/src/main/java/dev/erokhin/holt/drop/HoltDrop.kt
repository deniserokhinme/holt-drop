package dev.erokhin.holt.drop

import android.util.Log
import dev.erokhin.holt.drop.quickshare.QsLogger

/** Logcat tag for everything Holt Drop logs: `adb logcat -s HoltDrop`. */
const val TAG = "HoltDrop"

/** Quick Share and Bluetooth progress lines go to logcat at debug level. */
val debugLog = QsLogger { Log.d(TAG, it) }
