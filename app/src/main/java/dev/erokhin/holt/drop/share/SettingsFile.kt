package dev.erokhin.holt.drop.share

import android.content.Context
import dev.erokhin.holt.drop.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit

/**
 * Holt Drop's settings as a small JSON file (`holt-drop-settings.json`): exported with "Send to
 * phone", applied when a TV receives it (Holt Drop asks first). What identifies this install
 * (Quick Share endpoint, LocalSend fingerprint, port) stays out: two TVs must not look alike.
 */
object SettingsFile {
    const val NAME = "holt-drop-settings.json"
    const val TYPE = "application/json"
    private const val APP = "holt-drop-settings"
    private const val VERSION = 1
    private const val MAX_BYTES = 64 * 1024

    data class Settings(
        /** null: follows the TV's own name. */
        val name: String?,
        val ask: Prefs.Ask,
        val savedDevices: Set<String>,
        val bluetooth: Boolean,
        /** "" follows the TV. */
        val language: String,
        val autoUpdate: Boolean,
    )

    fun current(context: Context) = Settings(
        name = Prefs.customDeviceName(context),
        ask = Prefs.ask(context),
        savedDevices = Prefs.trustedDevices(context),
        bluetooth = Prefs.bleBeacon(context),
        language = Prefs.language(context),
        autoUpdate = Prefs.autoUpdate(context),
    )

    fun export(context: Context): ByteArray {
        val s = current(context)
        return JSONObject().apply {
            put("app", APP)
            put("version", VERSION)
            put("exported", OffsetDateTime.now().truncatedTo(ChronoUnit.SECONDS).toString())
            put("from", Prefs.deviceName(context))
            put("name", s.name ?: JSONObject.NULL)
            put("receiving", s.ask.name)
            put("savedDevices", JSONArray(s.savedDevices.sorted()))
            put("bluetooth", s.bluetooth)
            put("language", s.language)
            put("autoUpdate", s.autoUpdate)
        }.toString(2).toByteArray(Charsets.UTF_8)
    }

    /** The settings in [file], or null when it isn't a Holt Drop settings file (then it opens as any file). */
    fun read(file: File): Settings? {
        if (!file.name.endsWith(".json", ignoreCase = true) || file.length() > MAX_BYTES) return null
        return runCatching {
            val json = JSONObject(file.readText())
            if (json.optString("app") != APP || json.optInt("version") !in 1..VERSION) return null
            val devices = json.optJSONArray("savedDevices")
            Settings(
                name = json.optString("name").takeIf { !json.isNull("name") && it.isNotBlank() },
                ask = Prefs.Ask.entries.firstOrNull { it.name == json.optString("receiving") } ?: Prefs.Ask.NEW_DEVICES,
                savedDevices = (0 until (devices?.length() ?: 0)).mapNotNull { devices?.optString(it)?.takeIf(String::isNotBlank) }.toSet(),
                bluetooth = json.optBoolean("bluetooth", true),
                language = json.optString("language"),
                autoUpdate = json.optBoolean("autoUpdate", true),
            )
        }.getOrNull()
    }

    /** Saved devices are added to this TV's, never removed. */
    fun apply(context: Context, s: Settings) {
        Prefs.setDeviceName(context, s.name)
        Prefs.setAsk(context, s.ask)
        s.savedDevices.forEach { Prefs.trustDevice(context, it) }
        Prefs.setBleBeacon(context, s.bluetooth)
        Prefs.setLanguage(context, s.language)
        Prefs.setAutoUpdate(context, s.autoUpdate)
    }

    /** A received settings file waiting for OK on the TV: the settings and who sent them. */
    @Volatile
    var pending: Pair<Settings, String?>? = null
}
