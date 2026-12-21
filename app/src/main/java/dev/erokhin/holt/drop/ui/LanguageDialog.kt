package dev.erokhin.holt.drop.ui

import android.app.Activity
import android.app.Dialog
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import dev.erokhin.holt.drop.R
import dev.erokhin.holt.drop.i18n.Languages

/**
 * "Language": the TV's own (named under it), English, Deutsch, Polski — each in its own language.
 * Works like [ReceivingDialog]: OK moves the check there and closes; the screen then comes back in
 * the new language ([onChange]).
 */
object LanguageDialog {
    private const val CLOSE_DELAY_MS = 220L

    fun show(activity: Activity, onChange: () -> Unit) {
        val dialog = Dialog(activity, R.style.Theme_HoltDrop_Sheet)
        dialog.setContentView(R.layout.dialog_language)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        val container = dialog.findViewById<LinearLayout>(R.id.options)

        val choices = listOf("" to activity.getString(R.string.language_system)) +
            Languages.available.map { it.code to it.name }
        val chosen = Languages.chosen(activity)
        val rows = LinkedHashMap<String, View>()
        val inflater = LayoutInflater.from(activity)
        for ((index, choice) in choices.withIndex()) {
            val (code, name) = choice
            val row = inflater.inflate(R.layout.item_option, container, false)
            row.findViewById<TextView>(R.id.option_title).text = name
            row.findViewById<TextView>(R.id.option_sub).apply {
                if (code.isEmpty()) text = Languages.systemName() else visibility = View.GONE
            }
            if (index > 0) (row.layoutParams as LinearLayout.LayoutParams).topMargin =
                (8 * activity.resources.displayMetrics.density).toInt()
            container.addView(row)
            rows[code] = row
        }
        fun check(code: String) = rows.forEach { (c, row) -> row.isActivated = c == code }

        for ((code, row) in rows) {
            row.setOnClickListener {
                check(code)
                val changed = code != Languages.chosen(activity)
                Languages.choose(activity, code)
                row.postDelayed({
                    if (dialog.isShowing) dialog.dismiss()
                    if (changed) onChange()
                }, CLOSE_DELAY_MS)
            }
        }

        check(chosen)
        dialog.setOnShowListener { rows.getValue(chosen).requestFocus() }
        dialog.show()
    }
}
