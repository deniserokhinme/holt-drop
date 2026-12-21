package dev.erokhin.holt.drop.ui

import android.app.Activity
import android.app.Dialog
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.LayoutRes
import dev.erokhin.holt.drop.R

/**
 * A sheet of rows over the screen ([R.layout.dialog_sheet]): Settings, Troubleshooting, Language.
 * Rows are [R.layout.item_setting] (leads somewhere / does something) or [R.layout.item_option]
 * (a choice with a check mark). Back closes it.
 */
internal class Sheet(private val activity: Activity, title: String, hint: String) {
    val dialog = Dialog(activity, R.style.Theme_HoltDrop_Sheet)
    private val options: LinearLayout
    private val details: TextView

    init {
        dialog.setContentView(R.layout.dialog_sheet)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.findViewById<TextView>(R.id.sheet_title).text = title
        dialog.findViewById<TextView>(R.id.sheet_hint).text = hint
        options = dialog.findViewById(R.id.options)
        details = dialog.findViewById(R.id.sheet_details)
    }

    class Row(val view: View) {
        private val title = view.findViewById<TextView>(R.id.option_title)
        private val sub = view.findViewById<TextView>(R.id.option_sub)

        fun set(title: CharSequence, sub: CharSequence? = null) {
            this.title.text = title
            this.sub.text = sub
            this.sub.visibility = if (sub.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
    }

    fun row(@LayoutRes layout: Int = R.layout.item_setting, onClick: (Row) -> Unit): Row {
        val view = LayoutInflater.from(activity).inflate(layout, options, false)
        if (options.childCount > 0) {
            (view.layoutParams as LinearLayout.LayoutParams).topMargin = (8 * activity.resources.displayMetrics.density).toInt()
        }
        options.addView(view)
        return Row(view).also { row -> view.setOnClickListener { onClick(row) } }
    }

    /** The monospace lines under the rows (Troubleshooting); null hides them. */
    fun details(text: CharSequence?) {
        details.text = text
        details.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    fun show(focus: View? = null) {
        dialog.setOnShowListener { (focus ?: options.getChildAt(0))?.requestFocus() }
        dialog.show()
    }

    fun dismiss() {
        if (dialog.isShowing) dialog.dismiss()
    }
}
