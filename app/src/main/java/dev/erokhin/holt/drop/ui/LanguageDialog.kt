package dev.erokhin.holt.drop.ui

import android.app.Activity
import dev.erokhin.holt.drop.R
import dev.erokhin.holt.drop.i18n.Languages

/**
 * "Language" (Settings → Language): the TV's own (named under it), English, Deutsch, Polski — each
 * in its own language. Works like [ReceivingDialog]: OK moves the check there and closes; when the
 * language changed, [onChange] brings the screen back in it.
 */
object LanguageDialog {
    private const val CLOSE_DELAY_MS = 220L

    fun show(activity: Activity, onChange: () -> Unit) {
        val sheet = Sheet(activity, activity.getString(R.string.language_title), activity.getString(R.string.receiving_hint))
        val choices = listOf("" to activity.getString(R.string.language_system)) +
            Languages.available.map { it.code to it.name }
        val chosen = Languages.chosen(activity)

        val rows = LinkedHashMap<String, Sheet.Row>()
        fun check(code: String) = rows.forEach { (c, row) -> row.view.isActivated = c == code }
        for ((code, name) in choices) {
            rows[code] = sheet.row(R.layout.item_option) { row ->
                check(code)
                val changed = code != Languages.chosen(activity)
                Languages.choose(activity, code)
                row.view.postDelayed({
                    sheet.dismiss()
                    if (changed) onChange()
                }, CLOSE_DELAY_MS)
            }.apply { set(name, if (code.isEmpty()) Languages.systemName() else null) }
        }

        check(chosen)
        sheet.show(rows.getValue(chosen).view)
    }
}
