package dev.erokhin.holt.drop

import android.content.Context
import android.os.Build
import android.provider.Settings
import dev.erokhin.holt.drop.localsend.LocalSendServer
import dev.erokhin.holt.drop.quickshare.QsAdvertising
import java.security.SecureRandom
import java.util.Base64

/** Holt Drop settings and the stable Quick Share identity (SharedPreferences). */
object Prefs {
    private const val FILE = "holt_drop"
    private const val KEY_AUTO_ACCEPT_LINKS = "auto_accept_links"
    private const val KEY_ASK = "ask"
    private const val KEY_TRUSTED = "trusted_devices"
    private const val KEY_BLE = "ble_beacon"
    private const val KEY_DEVICE_NAME = "device_name"
    private const val KEY_ENDPOINT_ID = "endpoint_id"
    private const val KEY_ENDPOINT_RANDOM = "endpoint_random"
    private const val KEY_PORT = "port"

    private fun prefs(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Name shown in the phone's Quick Share list. Defaults to the TV's own device name. */
    fun deviceName(context: Context): String = customDeviceName(context) ?: systemDeviceName(context)

    /** The name set in Holt Drop, or null when it follows the TV's name. */
    fun customDeviceName(context: Context): String? = prefs(context).getString(KEY_DEVICE_NAME, null)

    fun systemDeviceName(context: Context): String =
        Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() }
            ?: Build.MODEL

    fun setDeviceName(context: Context, name: String?) =
        prefs(context).edit().putString(KEY_DEVICE_NAME, name?.trim()?.takeIf { it.isNotBlank() }).apply()

    /** Receiving: ask every time, only for unsaved devices, never, or refuse everything. */
    enum class Ask { EVERY_TIME, NEW_DEVICES, NEVER, OFF }

    /** Whether a transfer from [deviceName] needs an OK on the TV (not asked when receiving is off). */
    fun needsConsent(context: Context, deviceName: String?): Boolean = when (ask(context)) {
        Ask.NEVER, Ask.OFF -> false
        Ask.NEW_DEVICES -> deviceName == null || deviceName !in trustedDevices(context)
        Ask.EVERY_TIME -> true
    }

    /** False when receiving is off: every incoming transfer is declined. */
    fun receiving(context: Context): Boolean = ask(context) != Ask.OFF

    fun ask(context: Context): Ask {
        val p = prefs(context)
        p.getString(KEY_ASK, null)?.let { saved -> return Ask.entries.firstOrNull { it.name == saved } ?: Ask.NEW_DEVICES }
        // Older builds had a single "auto-accept links" switch.
        return if (p.getBoolean(KEY_AUTO_ACCEPT_LINKS, false)) Ask.NEVER else Ask.NEW_DEVICES
    }

    fun setAsk(context: Context, value: Ask) = prefs(context).edit().putString(KEY_ASK, value.name).apply()

    /**
     * Senders allowed with "Always from …", by the name their phone announces. Quick Share gives
     * strangers no stable ID, so the name is what we have; fine on a home network.
     */
    fun trustedDevices(context: Context): Set<String> = prefs(context).getStringSet(KEY_TRUSTED, emptySet())!!.toSet()

    fun trustDevice(context: Context, name: String) =
        prefs(context).edit().putStringSet(KEY_TRUSTED, trustedDevices(context) + name).apply()

    fun forgetTrustedDevices(context: Context) = prefs(context).edit().remove(KEY_TRUSTED).apply()

    /** Bluetooth LE: phones find the TV in a second or two, and can send without Wi-Fi. */
    fun bleBeacon(context: Context): Boolean = prefs(context).getBoolean(KEY_BLE, true)

    fun setBleBeacon(context: Context, on: Boolean) = prefs(context).edit().putBoolean(KEY_BLE, on).apply()

    /**
     * The TCP port from the last start, reused so senders that remember the TV's address
     * (Holt Drop for iPhone) still reach it when mDNS doesn't answer. 0 = any.
     */
    fun port(context: Context): Int = prefs(context).getInt(KEY_PORT, 0)

    fun setPort(context: Context, port: Int) = prefs(context).edit().putInt(KEY_PORT, port).apply()

    private const val KEY_LANGUAGE = "language"

    /** The app's language: a code (en, de, pl), or "" to follow the TV. See [dev.erokhin.holt.drop.i18n.Languages]. */
    fun language(context: Context): String = prefs(context).getString(KEY_LANGUAGE, "") ?: ""

    fun setLanguage(context: Context, code: String) = prefs(context).edit().putString(KEY_LANGUAGE, code).commit()

    private const val KEY_SETUP_SHOWN = "setup_shown"

    /** The Setup sheet opened by itself once (first start with something missing); later only from Settings. */
    fun setupShown(context: Context): Boolean = prefs(context).getBoolean(KEY_SETUP_SHOWN, false)

    fun setSetupShown(context: Context) = prefs(context).edit().putBoolean(KEY_SETUP_SHOWN, true).apply()

    private const val KEY_AUTO_UPDATE = "auto_update"
    private const val KEY_LAST_UPDATE_CHECK = "last_update_check"
    private const val KEY_RELAUNCH = "relaunch_after_update"

    /** Install new versions from GitHub by themselves (checked once a day). */
    fun autoUpdate(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_UPDATE, true)

    fun setAutoUpdate(context: Context, on: Boolean) = prefs(context).edit().putBoolean(KEY_AUTO_UPDATE, on).apply()

    fun lastUpdateCheck(context: Context): Long = prefs(context).getLong(KEY_LAST_UPDATE_CHECK, 0)

    fun setLastUpdateCheck(context: Context, time: Long) =
        prefs(context).edit().putLong(KEY_LAST_UPDATE_CHECK, time).apply()

    /** The update was started from the Holt Drop screen: open it again afterwards. */
    fun relaunchAfterUpdate(context: Context): Boolean = prefs(context).getBoolean(KEY_RELAUNCH, false)

    fun setRelaunchAfterUpdate(context: Context, on: Boolean) =
        prefs(context).edit().putBoolean(KEY_RELAUNCH, on).commit()

    /** Stable Quick Share endpoint ID (4 chars), generated once per install. */
    fun endpointId(context: Context): String {
        val prefs = prefs(context)
        prefs.getString(KEY_ENDPOINT_ID, null)?.takeIf { it.length == 4 }?.let { return it }
        val id = QsAdvertising.newEndpointId()
        prefs.edit().putString(KEY_ENDPOINT_ID, id).apply()
        return id
    }

    private const val KEY_LOCALSEND_FINGERPRINT = "localsend_fingerprint"

    /** Stable LocalSend fingerprint, generated once per install (LocalSend apps remember devices by it). */
    fun localSendFingerprint(context: Context): String {
        val prefs = prefs(context)
        prefs.getString(KEY_LOCALSEND_FINGERPRINT, null)?.let { return it }
        val fingerprint = LocalSendServer.newFingerprint()
        prefs.edit().putString(KEY_LOCALSEND_FINGERPRINT, fingerprint).apply()
        return fingerprint
    }

    /** Stable 16 random bytes for the endpoint info, generated once per install. */
    fun endpointRandom(context: Context): ByteArray {
        val prefs = prefs(context)
        prefs.getString(KEY_ENDPOINT_RANDOM, null)
            ?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
            ?.takeIf { it.size == 16 }
            ?.let { return it }
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        prefs.edit().putString(KEY_ENDPOINT_RANDOM, Base64.getEncoder().encodeToString(bytes)).apply()
        return bytes
    }
}
