package dev.erokhin.holt.drop.ui

import android.app.Activity
import android.app.Dialog
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import dev.erokhin.holt.drop.Prefs
import dev.erokhin.holt.drop.R
import dev.erokhin.holt.drop.update.Updater
import dev.erokhin.holt.drop.update.Updater.State

/**
 * The new version: what's in it, Update / Later, and whether Holt Drop installs updates by itself.
 * Follows the [Updater] while open (download progress, Android's confirmation). Back closes it;
 * a download goes on in the background.
 */
object UpdateDialog {

    fun show(activity: Activity) {
        val release = Updater.release ?: return
        val dialog = Dialog(activity, R.style.Theme_HoltDrop_Sheet)
        dialog.setContentView(R.layout.dialog_update)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        val title = dialog.findViewById<TextView>(R.id.update_title)
        val sub = dialog.findViewById<TextView>(R.id.update_sub)
        val notes = dialog.findViewById<TextView>(R.id.update_notes)
        val status = dialog.findViewById<TextView>(R.id.update_status)
        val progress = dialog.findViewById<ProgressBar>(R.id.update_progress)
        val go = dialog.findViewById<Button>(R.id.update_go)
        val later = dialog.findViewById<Button>(R.id.update_later)
        val auto = dialog.findViewById<Button>(R.id.update_auto)

        title.text = activity.getString(R.string.update_title, release.version)
        val size = if (release.size > 0) activity.getString(R.string.update_size, release.size / (1024 * 1024)) else ""
        sub.text = activity.getString(R.string.update_sub, Updater.current, size)
        notes.text = release.notes
        notes.visibility = if (release.notes.isBlank()) View.GONE else View.VISIBLE

        fun showAuto() = auto.setText(if (Prefs.autoUpdate(activity)) R.string.update_auto_on else R.string.update_auto_off)
        showAuto()
        auto.setOnClickListener {
            Prefs.setAutoUpdate(activity, !Prefs.autoUpdate(activity))
            showAuto()
        }
        later.setOnClickListener { dialog.dismiss() }
        go.setOnClickListener {
            when (val s = Updater.state) {
                is State.Downloading -> Updater.cancel()
                is State.NeedsConfirmation -> Updater.confirm(s)
                else -> Updater.update(fromScreen = true)
            }
        }

        val listener: (State) -> Unit = { s ->
            progress.visibility = if (s is State.Downloading) View.VISIBLE else View.GONE
            if (s is State.Downloading) progress.progress = s.progress
            status.text = when (s) {
                is State.Downloading -> activity.getString(R.string.update_downloading, s.progress)
                is State.Installing -> activity.getString(R.string.update_installing)
                is State.NeedsConfirmation -> activity.getString(R.string.update_confirm)
                is State.Failed -> s.message
                else -> activity.getString(R.string.update_keeps)
            }
            go.isEnabled = s !is State.Installing
            go.setText(
                when (s) {
                    is State.Downloading -> R.string.cancel
                    is State.Failed -> R.string.update_retry
                    else -> R.string.update_go
                },
            )
        }
        Updater.observe(listener)
        dialog.setOnDismissListener { Updater.remove(listener) }
        dialog.setOnShowListener { go.requestFocus() }
        dialog.show()
    }
}
