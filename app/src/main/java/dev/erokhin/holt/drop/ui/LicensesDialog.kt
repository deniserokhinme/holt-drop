package dev.erokhin.holt.drop.ui

import android.app.Activity
import android.app.Dialog
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import dev.erokhin.holt.drop.R

/**
 * "Licenses": a card for everything built into Holt Drop (name, licence, what it's for). OK on a
 * card opens the full text over the cards; ▲ ▼ scroll it, Back closes it. Same idea as the
 * licence cards in Holt Web's About. The texts live in `assets/licenses/`.
 */
object LicensesDialog {

    /** Something built into the app, with the notice its licence asks for. [files] are shown one after another. */
    private class Notice(
        val name: String,
        val what: String,
        val license: String,
        val copyright: String?,
        val files: List<String>,
        val source: String? = null,
    )

    private val NOTICES = listOf(
        Notice(
            "Holt Drop", "This app", "MIT", "Copyright (c) 2026 Denis Erokhin",
            listOf("mit-holt-drop.txt"),
            source = "https://github.com/deniserokhinme/holt-drop",
        ),
        Notice(
            "Protocol Buffers", "Reading and writing Quick Share messages", "BSD 3-Clause",
            "Copyright 2008 Google Inc.", listOf("bsd-protobuf.txt"),
        ),
        Notice(
            "Quick Share protocol", "Message definitions (.proto), from Chromium", "Apache 2.0",
            "Copyright Google LLC", listOf("apache-2.0.txt"),
        ),
        Notice(
            "AndroidX", "Android support libraries", "Apache 2.0",
            "Copyright The Android Open Source Project", listOf("apache-2.0.txt"),
        ),
        Notice(
            "Kotlin", "The language's standard library", "Apache 2.0",
            "Copyright JetBrains s.r.o. and Kotlin Programming Language contributors", listOf("apache-2.0.txt"),
        ),
        Notice("Instrument Sans", "Font, by Instrument", "SIL OFL 1.1", null, listOf("ofl-instrument-sans.txt")),
        Notice(
            "NearDrop", "Protocol reference, by Grishka", "Unlicense", null,
            listOf("unlicense-neardrop.txt"),
            source = "https://github.com/grishka/NearDrop",
        ),
    )

    private const val GAP_DP = 10

    fun show(activity: Activity) {
        val dialog = fullScreen(activity, R.layout.dialog_licenses)
        val version = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty()
        dialog.findViewById<TextView>(R.id.licenses_hint).text = activity.getString(R.string.licenses_hint, version)
        dialog.findViewById<View>(R.id.licenses_close).setOnClickListener { dialog.dismiss() }

        val cards = dialog.findViewById<LinearLayout>(R.id.licenses_cards)
        val inflater = LayoutInflater.from(dialog.context)
        val gap = (GAP_DP * activity.resources.displayMetrics.density).toInt()
        var first: View? = null
        NOTICES.chunked(2).forEachIndexed { rowIndex, pair ->
            val row = LinearLayout(dialog.context).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                clipToPadding = false
            }
            pair.forEachIndexed { i, notice ->
                val card = inflater.inflate(R.layout.item_license, row, false)
                card.findViewById<TextView>(R.id.license_name).text = notice.name
                card.findViewById<TextView>(R.id.license_badge).text = notice.license
                card.findViewById<TextView>(R.id.license_what).text = notice.what
                card.setOnClickListener { showText(activity, notice) }
                (card.layoutParams as LinearLayout.LayoutParams).marginStart = if (i == 0) 0 else gap
                row.addView(card)
                if (first == null) first = card
            }
            // An odd count: keep the last card half-width.
            if (pair.size == 1) row.addView(Space(dialog.context), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = gap })
            cards.addView(
                row,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = if (rowIndex == 0) 0 else gap },
            )
        }
        dialog.setOnShowListener { first?.requestFocus() }
        dialog.show()
    }

    /** The full text of one licence, over the cards. */
    private fun showText(activity: Activity, notice: Notice) {
        val dialog = fullScreen(activity, R.layout.dialog_license_text)
        dialog.findViewById<TextView>(R.id.license_title).text = "${notice.name} · ${notice.license}"
        val meta = listOfNotNull(notice.copyright, notice.source?.let { "Source code: $it" })
        dialog.findViewById<TextView>(R.id.license_meta).apply {
            text = meta.joinToString("\n")
            visibility = if (meta.isEmpty()) View.GONE else View.VISIBLE
        }
        dialog.findViewById<TextView>(R.id.license_text).text = notice.files.joinToString("\n\n\n") { file ->
            runCatching { activity.assets.open("licenses/$file").bufferedReader().use { it.readText() } }
                .getOrDefault("($file is missing)")
                .trimEnd()
        }
        dialog.findViewById<View>(R.id.license_close).setOnClickListener { dialog.dismiss() }
        dialog.setOnShowListener { dialog.findViewById<View>(R.id.license_scroll).requestFocus() }
        dialog.show()
    }

    private fun fullScreen(activity: Activity, layout: Int) = Dialog(activity, R.style.Theme_HoltDrop_Sheet).apply {
        setContentView(layout)
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }
}
