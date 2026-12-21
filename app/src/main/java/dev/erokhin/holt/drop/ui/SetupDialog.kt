package dev.erokhin.holt.drop.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.widget.TextView
import dev.erokhin.holt.drop.Prefs
import dev.erokhin.holt.drop.R
import dev.erokhin.holt.drop.ble.BleReceiver

/**
 * "Setup": what Holt Drop needs from the TV, so nobody needs adb after installing. Each row says
 * whether it's allowed; OK opens the TV's own setting for it (Back comes back and the row updates).
 * Some TVs have no such setting (battery optimisation on most Google TVs): then the adb command is
 * shown under the rows.
 *
 * Opens by itself on the first start if something is missing; later from Settings → Setup.
 */
internal object SetupDialog {

    /**
     * One permission. [key] names it in the Details lines (English, like the rest of them);
     * [screen] is the TV's setting for it, if this TV has one; [adb] grants it from a computer.
     */
    private class Step(
        val key: String,
        val title: Int,
        val why: Int,
        val allowed: (MainActivity) -> Boolean,
        val screen: (MainActivity) -> Intent?,
        val adb: String?,
    )

    private const val PACKAGE = "dev.erokhin.holt.drop"

    // Asking to skip battery optimisation is a Play policy matter; Holt Drop isn't on Play, and a
    // receiver that must stay reachable in standby is the use case the exemption exists for.
    @SuppressLint("BatteryLife")
    private val STEPS = listOf(
        // Links and the accept prompt open from the background only with this.
        Step(
            "overlay", R.string.overlay_title, R.string.overlay_why,
            allowed = { Settings.canDrawOverlays(it) },
            screen = { it.packageIntent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION) },
            adb = "adb shell appops set $PACKAGE SYSTEM_ALERT_WINDOW allow",
        ),
        // Self-updates from the GitHub releases.
        Step(
            "updates", R.string.install_title, R.string.install_why,
            allowed = { it.packageManager.canRequestPackageInstalls() },
            screen = { it.packageIntent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES) },
            adb = "adb shell appops set $PACKAGE REQUEST_INSTALL_PACKAGES allow",
        ),
        // Not put to sleep in a long standby (the foreground service mostly keeps it running anyway).
        Step(
            "battery", R.string.battery_title, R.string.battery_why,
            allowed = { it.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(it.packageName) == true },
            screen = {
                it.packageIntent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    ?: it.available(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            },
            adb = "adb shell dumpsys deviceidle whitelist +$PACKAGE",
        ),
        // Android 12+: Bluetooth advertising is a runtime permission, asked with the usual dialog.
        Step(
            "bluetooth", R.string.bluetooth, R.string.bluetooth_why,
            allowed = { a -> !Prefs.bleBeacon(a) || BleReceiver.PERMISSIONS.all { a.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED } },
            screen = { null },
            adb = null,
        ),
    )

    /** The permissions still missing, by [Step.key]: "overlay", "updates", "battery", "bluetooth". */
    fun missing(activity: MainActivity): List<String> = STEPS.filterNot { it.allowed(activity) }.map { it.key }

    /** On the first start, if something is missing. True if the sheet is shown. */
    fun showIfNeeded(activity: MainActivity): Boolean {
        if (Prefs.setupShown(activity) || missing(activity).isEmpty()) return false
        Prefs.setSetupShown(activity)
        show(activity)
        return true
    }

    /** The row in Settings: all done, or how many steps are left. */
    fun summary(activity: MainActivity): String {
        val left = missing(activity).size
        return if (left == 0) activity.getString(R.string.setup_sub_done)
        else activity.resources.getQuantityString(R.plurals.setup_left, left, left)
    }

    fun show(activity: MainActivity) {
        val sheet = Sheet(activity, activity.getString(R.string.setup), activity.getString(R.string.setup_hint))
        // Asked once already and still missing: Android won't show the dialog again, so the app's
        // system page (where the permission can be switched on) instead.
        var bluetoothAsked = false

        val rows = STEPS.map { step ->
            step to sheet.row(R.layout.item_setup) {
                if (step.allowed(activity)) return@row
                if (step.key == "bluetooth") {
                    if (!bluetoothAsked) activity.askForBluetooth()
                    else activity.packageIntent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)?.let(activity::startActivity)
                    bluetoothAsked = true
                    return@row
                }
                step.screen(activity)?.let {
                    try {
                        activity.startActivity(it)
                    } catch (_: Exception) {
                        // Listed but broken: the adb line below is the way.
                    }
                }
            }.also { it.view.findViewById<TextView>(R.id.option_why).setText(step.why) }
        }

        fun refresh() {
            val adb = mutableListOf<String>()
            for ((step, row) in rows) {
                val sub: Int = when {
                    step.allowed(activity) -> R.string.step_allowed
                    step.key == "bluetooth" -> R.string.step_ask
                    step.screen(activity) != null -> R.string.step_open
                    else -> {
                        step.adb?.let { adb += it }
                        R.string.step_adb
                    }
                }
                row.set(activity.getString(step.title), activity.getString(sub))
            }
            sheet.details(if (adb.isEmpty()) null else (listOf(activity.getString(R.string.setup_adb)) + adb).joinToString("\n"))
        }
        SettingsDialog.follow(activity, sheet, ::refresh)
        // Start on the first thing to do.
        sheet.show(rows.firstOrNull { !it.first.allowed(activity) }?.second?.view)
    }

    /** "This app" settings intent, if the TV has a real screen for it. */
    private fun MainActivity.packageIntent(action: String): Intent? =
        available(Intent(action, Uri.parse("package:$packageName")))

    /**
     * The intent if something real handles it. TV builds sometimes answer with an empty stub
     * (Google TV's battery dialog is `EmptyStubActivity`), which counts as missing.
     */
    private fun MainActivity.available(intent: Intent): Intent? {
        val info = packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo ?: return null
        return intent.takeUnless { info.name.contains("Stub", ignoreCase = true) }
    }
}
