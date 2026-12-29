package dev.erokhin.holt.drop.ui

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.erokhin.holt.drop.Prefs
import dev.erokhin.holt.drop.R
import dev.erokhin.holt.drop.Status
import dev.erokhin.holt.drop.ble.BleReceiver
import dev.erokhin.holt.drop.i18n.Languages
import dev.erokhin.holt.drop.service.HoltDropService
import dev.erokhin.holt.drop.update.Updater

/**
 * The Holt Drop screen on the TV: how phones see the TV (OK renames it), receiving (ask every
 * time / saved devices only / never ask / off), what's wrong if anything, and Settings ([SettingsDialog]:
 * language, Bluetooth, updates, troubleshooting, licences). A new version gets its own button.
 */
class MainActivity : Activity() {

    private lateinit var details: TextView
    private lateinit var previewName: TextView
    private lateinit var askTitle: TextView
    private lateinit var askSub: TextView
    private lateinit var updateButton: Button
    private val statusListener: (Status.Snapshot) -> Unit = { render(it) }
    private val updateListener: (Updater.State) -> Unit = { renderUpdate(it) }

    /** "Check for updates" was pressed: say what the check found. */
    private var manualCheck = false

    /** The open sheets (Settings, Troubleshooting): refreshed whenever the state changes. */
    internal val sheets = mutableSetOf<() -> Unit>()

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(Languages.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        details = findViewById(R.id.details)
        previewName = findViewById(R.id.preview_name)
        askTitle = findViewById(R.id.ask_title)
        askSub = findViewById(R.id.ask_sub)

        val preview = findViewById<View>(R.id.preview_chip)
        preview.setOnClickListener { RenameDialog.show(this, ::saveName) }
        findViewById<View>(R.id.ask_row).setOnClickListener { ReceivingDialog.show(this) { render(Status.current) } }
        findViewById<View>(R.id.settings).setOnClickListener { SettingsDialog.show(this) }
        updateButton = findViewById(R.id.update)
        updateButton.setOnClickListener { onUpdatesPressed() }
        Updater.init(this)

        if (resources.configuration.screenWidthDp < WIDE_DP) stackForNarrowScreen()
        showName()
        preview.requestFocus()

        HoltDropService.start(this)
        if (intent?.action == ACTION_IMPORT) {
            // Handled once: a recreated screen (Apply, language) does its usual first-start checks.
            setIntent(Intent(intent).setAction(Intent.ACTION_MAIN))
            if (dev.erokhin.holt.drop.share.SettingsFile.pending != null) {
                ImportDialog.show(this)
                return
            }
        }
        // First start: the Setup sheet (it asks for Bluetooth too), otherwise just Bluetooth.
        if (!SetupDialog.showIfNeeded(this) && Prefs.bleBeacon(this)) askForBluetooth()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == ACTION_IMPORT) ImportDialog.show(this)
    }

    override fun onResume() {
        super.onResume()
        Status.observe(statusListener)
        Updater.observe(updateListener)
        Updater.screenVisible = true
        // Back from a system setting (Setup): show what changed.
        render(Status.current)
    }

    override fun onPause() {
        Status.remove(statusListener)
        Updater.remove(updateListener)
        Updater.screenVisible = false
        super.onPause()
    }

    // region Actions

    private fun showName() {
        previewName.text = Prefs.deviceName(this)
    }

    /** Stores the name and re-announces the TV so phones pick it up. Null = the TV's own name. */
    private fun saveName(name: String?) {
        val clean = name?.trim()?.takeIf { it.isNotEmpty() && it != Prefs.systemDeviceName(this) }
        if (clean != Prefs.customDeviceName(this)) {
            Prefs.setDeviceName(this, clean)
            HoltDropService.restart(this)
            Toast.makeText(this, R.string.name_saved, Toast.LENGTH_SHORT).show()
        }
        showName()
    }

    private val tvBluetoothOn: Boolean
        get() = getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true

    /**
     * On ⇄ off in Holt Drop. If Holt Drop wants Bluetooth but the TV has it off, the button asks the
     * TV to turn it on instead (system dialog, or the Bluetooth settings).
     */
    internal fun toggleBluetooth() {
        if (Prefs.bleBeacon(this) && !tvBluetoothOn) {
            turnOnTvBluetooth()
            return
        }
        val on = !Prefs.bleBeacon(this)
        Prefs.setBleBeacon(this, on)
        if (on) askForBluetooth()
        if (on && !tvBluetoothOn) turnOnTvBluetooth()
        HoltDropService.restart(this)
        render(Status.current)
    }

    @Suppress("MissingPermission") // BLUETOOTH_CONNECT is asked for in askForBluetooth
    private fun turnOnTvBluetooth() {
        val attempts = listOf(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        for (intent in attempts) {
            try {
                startActivity(intent)
                return
            } catch (e: ActivityNotFoundException) {
                // next
            } catch (e: SecurityException) {
                // no BLUETOOTH_CONNECT yet: try the settings screen
            }
        }
        Toast.makeText(this, R.string.ble_settings_missing, Toast.LENGTH_LONG).show()
    }

    /** Android 12+ asks the user for Bluetooth advertising; once allowed, re-announce. */
    internal fun askForBluetooth() {
        val missing = BleReceiver.PERMISSIONS.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQUEST_BLUETOOTH)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_BLUETOOTH) HoltDropService.restart(this)
        render(Status.current)
    }

    /** A newer version known: its window. Otherwise ask GitHub now. */
    internal fun onUpdatesPressed() {
        if (Updater.release != null && Updater.state !is Updater.State.Failed) {
            UpdateDialog.show(this)
        } else {
            manualCheck = true
            Updater.check(manual = true)
        }
    }

    // endregion

    // region Rendering

    private fun render(status: Status.Snapshot) {
        val ask = Prefs.ask(this)
        askTitle.setText(ask.label)
        askSub.setText(ask.explanation)

        details.text = getString(R.string.details) + "\n" + details(status, everything = false)
        sheets.toList().forEach { it() }
    }

    /**
     * The receiver's state as technical lines (English on purpose): ports and names, then what's
     * wrong. With [everything] (Troubleshooting), the version and Bluetooth too.
     */
    internal fun details(status: Status.Snapshot, everything: Boolean): String = buildString {
        if (everything) appendLine("version ${Updater.current}")
        appendLine("port ${status.port}")
        appendLine("mDNS ${status.mdnsName ?: "not registered yet"}")
        appendLine("LocalSend ${status.localSend ?: "not running"}")
        if (everything) appendLine("Bluetooth ${status.ble ?: "-"}")
        if (!status.running) appendLine("receiver: not running")
        SetupDialog.missing(this@MainActivity).takeIf { it.isNotEmpty() }
            ?.let { appendLine("setup: ${it.joinToString()} missing") }
        status.error?.let { append("error: ").appendLine(it) }
    }.trimEnd()

    /** Bluetooth in Settings: on, off, or on in Holt Drop but off on the TV. */
    internal val bluetoothState: Int
        get() = when {
            !Prefs.bleBeacon(this) -> R.string.ble_sub_off
            tvBluetoothOn -> R.string.ble_sub_on
            else -> R.string.ble_sub_tv_off
        }

    /** A new language was picked: the notification follows, the screen comes back in it. */
    internal fun languageChanged() {
        HoltDropService.languageChanged(this)
        recreate()
    }

    private fun renderUpdate(state: Updater.State) {
        // The new version has its own button; checking by hand is in Settings → Updates.
        val release = Updater.release
        if (release != null && state !is Updater.State.Failed) {
            updateButton.text = getString(R.string.update_available, release.version)
            updateButton.visibility = View.VISIBLE
        } else {
            if (updateButton.hasFocus()) findViewById<View>(R.id.settings).requestFocus()
            updateButton.visibility = View.GONE
        }
        sheets.toList().forEach { it() }
        if (!manualCheck) return
        when (state) {
            is Updater.State.Available -> {
                manualCheck = false
                UpdateDialog.show(this)
            }
            is Updater.State.UpToDate -> {
                manualCheck = false
                Toast.makeText(this, getString(R.string.update_latest, Updater.current), Toast.LENGTH_SHORT).show()
            }
            is Updater.State.Failed -> {
                manualCheck = false
                Toast.makeText(this, state.message, Toast.LENGTH_LONG).show()
            }
            else -> Unit
        }
    }

    internal val Prefs.Ask.label: Int
        get() = when (this) {
            Prefs.Ask.EVERY_TIME -> R.string.ask_every_time
            Prefs.Ask.NEW_DEVICES -> R.string.ask_saved
            Prefs.Ask.NEVER -> R.string.ask_never
            Prefs.Ask.OFF -> R.string.ask_off
        }

    private val Prefs.Ask.explanation: Int
        get() = when (this) {
            Prefs.Ask.EVERY_TIME -> R.string.ask_every_time_sub
            Prefs.Ask.NEW_DEVICES -> R.string.ask_saved_sub
            Prefs.Ask.NEVER -> R.string.ask_never_sub
            Prefs.Ask.OFF -> R.string.ask_off_sub
        }

    /**
     * The layout is made for a TV (two columns side by side). On a phone-width screen the columns
     * and the buttons go under each other instead.
     */
    private fun stackForNarrowScreen() {
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        findViewById<LinearLayout>(R.id.root_row).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(24), px(32), px(24), px(32))
        }
        findViewById<View>(R.id.left_col).layoutParams =
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        findViewById<View>(R.id.right_col).layoutParams =
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = px(28) }
        for (id in intArrayOf(R.id.preview_chip, R.id.ask_row)) findViewById<View>(id).layoutParams.width = LinearLayout.LayoutParams.MATCH_PARENT
        findViewById<View>(R.id.mark).visibility = View.GONE
    }

    // endregion

    companion object {
        /** Narrower than this (dp), the two columns stack. TVs are 960dp wide. */
        private const val WIDE_DP = 720
        private const val REQUEST_BLUETOOTH = 1
        private const val ACTION_IMPORT = "dev.erokhin.holt.drop.IMPORT"

        /** A settings file arrived ([dev.erokhin.holt.drop.share.SettingsFile.pending]): the screen asks to apply it. */
        fun showImport(context: Context) {
            val intent = Intent(context, MainActivity::class.java)
                .setAction(ACTION_IMPORT)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            try {
                context.startActivity(intent)
            } catch (e: Exception) {
                android.util.Log.w(dev.erokhin.holt.drop.TAG, "Can't show the settings import", e)
            }
        }
    }
}
