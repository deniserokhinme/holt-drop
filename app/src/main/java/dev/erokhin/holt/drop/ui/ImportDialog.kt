package dev.erokhin.holt.drop.ui

import android.widget.Toast
import dev.erokhin.holt.drop.R
import dev.erokhin.holt.drop.i18n.Languages
import dev.erokhin.holt.drop.service.HoltDropService
import dev.erokhin.holt.drop.share.SettingsFile

/**
 * A settings file arrived (exported on another TV with "Send to phone", then sent here): what it
 * would change, Apply or Cancel. Nothing changes without OK.
 */
internal object ImportDialog {

    fun show(activity: MainActivity) {
        val (incoming, sender) = SettingsFile.pending ?: return
        SettingsFile.pending = null
        val changes = changes(activity, SettingsFile.current(activity), incoming)

        // the changes go in the hint, above the buttons: read first, then decide
        val hint = if (changes.isEmpty()) {
            activity.getString(R.string.import_same)
        } else {
            activity.getString(R.string.import_hint, sender ?: activity.getString(R.string.import_someone)) +
                "\n\n" + changes.joinToString("\n") { "• $it" }
        }
        val sheet = Sheet(activity, activity.getString(R.string.import_title), hint)
        if (changes.isEmpty()) {
            sheet.row { sheet.dismiss() }.set(activity.getString(R.string.close))
        } else {
            sheet.row {
                val language = incoming.language != Languages.chosen(activity)
                SettingsFile.apply(activity, incoming)
                HoltDropService.restart(activity)
                Toast.makeText(activity, R.string.import_done, Toast.LENGTH_SHORT).show()
                sheet.dismiss()
                if (language) activity.languageChanged() else activity.recreate()
            }.set(activity.getString(R.string.import_apply), activity.getString(R.string.import_apply_sub))
            sheet.row { sheet.dismiss() }.set(activity.getString(R.string.cancel))
        }
        sheet.show()
    }

    /** "Label: now → then" for each setting that would change. */
    private fun changes(activity: MainActivity, now: SettingsFile.Settings, then: SettingsFile.Settings): List<String> {
        fun name(s: SettingsFile.Settings) = s.name ?: activity.getString(R.string.import_tv_name)
        fun onOff(on: Boolean) = activity.getString(if (on) R.string.value_on else R.string.value_off)
        fun language(code: String) =
            Languages.available.firstOrNull { it.code == code }?.name ?: activity.getString(R.string.language_system)
        val lines = mutableListOf<String>()
        fun line(label: Int, a: String, b: String) {
            if (a != b) lines += "${activity.getString(label)}: $a → $b"
        }
        line(R.string.import_name, name(now), name(then))
        with(activity) { line(R.string.receiving_title, getString(now.ask.label), getString(then.ask.label)) }
        line(R.string.bluetooth, onOff(now.bluetooth), onOff(then.bluetooth))
        line(R.string.language_title, language(now.language), language(then.language))
        line(R.string.import_auto_update, onOff(now.autoUpdate), onOff(then.autoUpdate))
        val added = (then.savedDevices - now.savedDevices).sorted()
        if (added.isNotEmpty()) lines += "${activity.getString(R.string.import_saved)}: + ${added.joinToString()}"
        return lines
    }
}
