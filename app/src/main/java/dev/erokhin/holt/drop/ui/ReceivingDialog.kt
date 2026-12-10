package dev.erokhin.holt.drop.ui

import android.app.Activity
import android.app.Dialog
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.Toast
import dev.erokhin.holt.drop.Prefs
import dev.erokhin.holt.drop.R

/**
 * "Receiving": ask every time / saved devices only / never ask / off. The check marks the current
 * choice. The focused row is grey, or lavender when it's the checked one; OK moves the check
 * there, saves and closes a moment later. Back cancels. "Forget saved devices" shows up when
 * there are any.
 */
object ReceivingDialog {
    /** Long enough to see the lavender row before the dialog goes. */
    private const val CLOSE_DELAY_MS = 220L

    fun show(activity: Activity, onChange: () -> Unit) {
        val dialog = Dialog(activity, R.style.Theme_HoltDrop_Sheet)
        dialog.setContentView(R.layout.dialog_receiving)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        val rows: Map<Prefs.Ask, View> = mapOf(
            Prefs.Ask.EVERY_TIME to dialog.findViewById(R.id.option_every_time),
            Prefs.Ask.NEW_DEVICES to dialog.findViewById(R.id.option_saved),
            Prefs.Ask.NEVER to dialog.findViewById(R.id.option_never),
            Prefs.Ask.OFF to dialog.findViewById(R.id.option_off),
        )
        fun check(ask: Prefs.Ask) = rows.forEach { (value, row) -> row.isActivated = value == ask }

        for ((ask, row) in rows) {
            row.setOnClickListener {
                check(ask)
                Prefs.setAsk(activity, ask)
                onChange()
                row.postDelayed({ if (dialog.isShowing) dialog.dismiss() }, CLOSE_DELAY_MS)
            }
        }

        val forget = dialog.findViewById<Button>(R.id.forget_saved)
        val saved = Prefs.trustedDevices(activity).size
        if (saved == 0) {
            forget.visibility = View.GONE
        } else {
            forget.text = activity.getString(R.string.forget_saved, saved)
            forget.setOnClickListener {
                Prefs.forgetTrustedDevices(activity)
                Toast.makeText(activity, R.string.trusted_forgotten, Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                onChange()
            }
        }

        val current = Prefs.ask(activity)
        check(current)
        dialog.setOnShowListener { rows.getValue(current).requestFocus() }
        dialog.show()
    }
}
