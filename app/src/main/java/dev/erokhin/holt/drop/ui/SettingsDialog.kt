package dev.erokhin.holt.drop.ui

import android.provider.Settings
import dev.erokhin.holt.drop.Prefs
import dev.erokhin.holt.drop.R
import dev.erokhin.holt.drop.Status
import dev.erokhin.holt.drop.i18n.Languages
import dev.erokhin.holt.drop.opener.Opener
import dev.erokhin.holt.drop.quickshare.TextKind
import dev.erokhin.holt.drop.service.HoltDropService
import dev.erokhin.holt.drop.update.Updater

/**
 * The gear on the main screen: what's set once and rarely touched. Each row shows its current value
 * and follows changes while open ([MainActivity] calls the refreshers it registers).
 *
 * - Language → [LanguageDialog]
 * - Bluetooth → on / off (or turns the TV's Bluetooth on)
 * - Updates → check now, or the update window when there's a new version
 * - Troubleshooting → test link, overlay permission, restart, the receiver's details
 * - Licenses → [LicensesDialog]
 */
internal object SettingsDialog {

    fun show(activity: MainActivity) {
        val sheet = Sheet(activity, activity.getString(R.string.settings), activity.getString(R.string.settings_hint))

        val language = sheet.row { LanguageDialog.show(activity) { sheet.dismiss(); activity.languageChanged() } }
        val bluetooth = sheet.row { activity.toggleBluetooth() }
        val updates = sheet.row { activity.onUpdatesPressed() }
        val troubleshooting = sheet.row { showTroubleshooting(activity) }
        val licenses = sheet.row { LicensesDialog.show(activity) }

        fun refresh() {
            val chosen = Languages.chosen(activity)
            language.set(
                activity.getString(R.string.language_title),
                if (chosen.isEmpty()) "${activity.getString(R.string.language_system)} · ${Languages.systemName()}"
                else Languages.available.first { it.code == chosen }.name,
            )
            bluetooth.set(activity.getString(R.string.bluetooth), activity.getString(activity.bluetoothState))
            updates.set(activity.getString(R.string.updates), updatesSub(activity))
            troubleshooting.set(activity.getString(R.string.troubleshooting), activity.getString(R.string.troubleshooting_sub))
            licenses.set(activity.getString(R.string.licenses), activity.getString(R.string.licenses_sub))
        }
        follow(activity, sheet, ::refresh)
        sheet.show()
    }

    private fun updatesSub(activity: MainActivity): String {
        val state = Updater.state
        val release = Updater.release
        return when {
            state is Updater.State.Checking -> activity.getString(R.string.update_checking)
            release != null && state !is Updater.State.Failed -> activity.getString(R.string.updates_sub_available, release.version)
            Prefs.autoUpdate(activity) -> activity.getString(R.string.updates_sub_auto, Updater.current)
            else -> activity.getString(R.string.updates_sub_manual, Updater.current)
        }
    }

    private fun showTroubleshooting(activity: MainActivity) {
        val sheet = Sheet(activity, activity.getString(R.string.troubleshooting), activity.getString(R.string.settings_hint))
        sheet.row { Opener.openText(activity, "https://example.com", TextKind.URL) }
            .set(activity.getString(R.string.test_open), activity.getString(R.string.test_open_sub))
        val overlay = sheet.row { activity.openOverlaySettings() }
        sheet.row { HoltDropService.restart(activity) }
            .set(activity.getString(R.string.restart), activity.getString(R.string.restart_sub))

        fun refresh() {
            val allowed = Settings.canDrawOverlays(activity)
            overlay.set(
                activity.getString(R.string.overlay_title),
                activity.getString(if (allowed) R.string.overlay_allowed else R.string.overlay_missing),
            )
            sheet.details(activity.details(Status.current, everything = true))
        }
        follow(activity, sheet, ::refresh)
        sheet.show()
    }

    /** Fills the rows now and again whenever the screen's state changes, until the sheet closes. */
    private fun follow(activity: MainActivity, sheet: Sheet, refresh: () -> Unit) {
        refresh()
        activity.sheets += refresh
        sheet.dialog.setOnDismissListener { activity.sheets -= refresh }
    }
}
