package dev.erokhin.holt.drop.ui

import android.app.Activity
import android.app.Dialog
import android.text.InputFilter
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import dev.erokhin.holt.drop.Prefs
import dev.erokhin.holt.drop.R

/**
 * "Name this TV": one field with Save and Cancel. Enter or Save stores it ([onSave]; an empty
 * field means the TV's own name), Cancel/Back keeps it as it was. Sits at the top of the screen
 * so the TV keyboard fits under it.
 */
object RenameDialog {
    private const val MAX_LENGTH = 40

    fun show(activity: Activity, onSave: (String?) -> Unit) {
        val dialog = Dialog(activity, R.style.Theme_HoltDrop_Sheet)
        dialog.setContentView(R.layout.dialog_rename)
        dialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        }

        val field = dialog.findViewById<EditText>(R.id.name_field).apply {
            setText(Prefs.deviceName(activity))
            hint = Prefs.systemDeviceName(activity)
            filters = arrayOf(InputFilter.LengthFilter(MAX_LENGTH))
            setSelection(text.length)
        }
        fun save() {
            onSave(field.text.toString())
            dialog.dismiss()
        }
        dialog.findViewById<View>(R.id.save).setOnClickListener { save() }
        dialog.findViewById<View>(R.id.cancel).setOnClickListener { dialog.dismiss() }
        field.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            save()
            true
        }
        dialog.setOnShowListener { field.requestFocus() }
        dialog.show()
    }
}
