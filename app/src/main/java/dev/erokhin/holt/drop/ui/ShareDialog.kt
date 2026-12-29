package dev.erokhin.holt.drop.ui

import android.os.Build
import android.os.Process
import dev.erokhin.holt.drop.Prefs
import dev.erokhin.holt.drop.R
import dev.erokhin.holt.drop.Status
import dev.erokhin.holt.drop.send.OutFile
import dev.erokhin.holt.drop.send.Outgoing
import dev.erokhin.holt.drop.share.SettingsFile
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import kotlin.concurrent.thread

/**
 * Settings → Send to phone: the settings file (for another TV) or the details for help, sent to a
 * device nearby through [SendActivity].
 */
internal object ShareDialog {
    private const val DETAILS_NAME = "holt-drop-details.txt"
    private const val LOG_LINES = 400

    fun showMenu(activity: MainActivity) {
        val sheet = Sheet(activity, activity.getString(R.string.send_to_phone), activity.getString(R.string.send_hint))
        sheet.row {
            val bytes = SettingsFile.export(activity)
            SendActivity.start(
                activity,
                Outgoing(listOf(OutFile(SettingsFile.NAME, SettingsFile.TYPE, bytes.size.toLong()) { bytes.inputStream() })),
            )
        }.set(activity.getString(R.string.settings), activity.getString(R.string.send_settings_sub))
        sheet.row {
            val head = detailsHead(activity)
            // logcat takes a moment: off the main thread.
            thread(name = "holt-details") {
                val bytes = (head + "\n\n--- log ---\n" + ownLog()).toByteArray()
                activity.runOnUiThread {
                    if (activity.isFinishing) return@runOnUiThread
                    SendActivity.start(
                        activity,
                        Outgoing(listOf(OutFile(DETAILS_NAME, "text/plain; charset=utf-8", bytes.size.toLong()) { bytes.inputStream() })),
                    )
                }
            }
        }.set(activity.getString(R.string.send_details), activity.getString(R.string.send_details_sub))
        sheet.show()
    }

    /**
     * What helps with a bug report (English, like Details). The list of saved devices stays out,
     * only their number is in; the log after it does name devices and addresses, as logged.
     */
    private fun detailsHead(activity: MainActivity): String = buildString {
        appendLine("Holt Drop details, ${LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS)}")
        appendLine("TV ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine(activity.details(Status.current, everything = true))
        appendLine("receiving ${Prefs.ask(activity).name}, saved devices ${Prefs.trustedDevices(activity).size}")
        append("language ${Prefs.language(activity).ifEmpty { "TV" }}, auto-update ${Prefs.autoUpdate(activity)}")
    }

    /** This process's recent log lines (an app may read its own log without any permission). */
    private fun ownLog(): String = runCatching {
        val process = ProcessBuilder("logcat", "-d", "-v", "time", "-t", "$LOG_LINES", "--pid", "${Process.myPid()}")
            .redirectErrorStream(true)
            .start()
        process.inputStream.bufferedReader().use { it.readText() }.ifBlank { "(empty)" }
    }.getOrElse { "(log not available: $it)" }
}
