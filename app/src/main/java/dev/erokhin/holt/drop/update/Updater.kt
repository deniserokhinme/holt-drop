package dev.erokhin.holt.drop.update

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import dev.erokhin.holt.drop.Prefs
import dev.erokhin.holt.drop.R
import dev.erokhin.holt.drop.TAG
import dev.erokhin.holt.drop.i18n.Languages
import dev.erokhin.holt.drop.consent.ConsentRegistry
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * Updates from the GitHub releases of Holt Drop, as in Holt Web. The service asks for the latest
 * release once a day; when automatic updates are on it downloads the APK, checks its SHA-256 and
 * hands it to Android's installer without asking. Android only accepts an APK signed with the
 * same key as the installed app, so the settings stay and nobody else's APK can slip in.
 *
 * Android asks for a confirmation the first time (when Holt Drop was installed by adb or a file
 * manager) and whenever it wants to; that happens on the Holt Drop screen, never over a film.
 *
 * Nothing about the user goes to GitHub: it's an ordinary request for the latest release.
 */
object Updater {

    class Release(
        val version: String,
        val notes: String,
        val apkUrl: String,
        val size: Long,
        /** Lowercase hex, when GitHub gives it. */
        val sha256: String?,
    )

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Available(val release: Release) : State
        data class Downloading(val release: Release, val progress: Int) : State
        data class Installing(val release: Release) : State
        /** Android wants an OK on the screen ([confirm] opens its prompt). */
        data class NeedsConfirmation(val release: Release, val confirm: Intent) : State
        data class Failed(val message: String, val release: Release?) : State
    }

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<(State) -> Unit>()
    @SuppressLint("StaticFieldLeak") // the application context, which lives as long as the process
    private lateinit var app: Context

    @Volatile private var cancelled = false

    /** The downloaded and checked APK, so a second "Update" doesn't download it again. */
    private var ready: Pair<String, File>? = null

    /** The Holt Drop screen is open: Android's confirmation may show right away. */
    var screenVisible = false
        set(value) {
            field = value
            (state as? State.NeedsConfirmation)?.let { if (value) confirm(it) }
        }

    var state: State = State.Idle
        private set(value) {
            field = value
            listeners.toList().forEach { it(value) }
        }

    /** The release the window is about (whatever is happening to it). */
    val release: Release?
        get() = when (val s = state) {
            is State.Available -> s.release
            is State.Downloading -> s.release
            is State.Installing -> s.release
            is State.NeedsConfirmation -> s.release
            is State.Failed -> s.release
            else -> null
        }

    /** The installed version, e.g. "2026.1.0". */
    val current: String
        get() = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull().orEmpty()

    /** Once per process, from the service or the screen, whichever comes first. Main thread. */
    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        ContextCompat.registerReceiver(
            app,
            InstallResult(),
            IntentFilter(ACTION_INSTALL_STATUS),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // Leftovers from an update that has already happened.
        io.execute { dir.listFiles()?.forEach { it.delete() } }
    }

    fun observe(listener: (State) -> Unit) {
        listeners += listener
        listener(state)
    }

    fun remove(listener: (State) -> Unit) {
        listeners -= listener
    }

    private val dir get() = File(app.cacheDir, "update")

    /** From the service: at most once a day. */
    fun checkIfDue() {
        if (System.currentTimeMillis() - Prefs.lastUpdateCheck(app) > DAY) check(manual = false)
    }

    /** "Check for updates" (manual) or the daily check (installs by itself when that's on). */
    fun check(manual: Boolean) {
        if (state is State.Checking || state is State.Downloading || state is State.Installing) return
        state = State.Checking
        io.execute {
            val result = runCatching { latest() }
            main.post {
                result.onSuccess { latest ->
                    Prefs.setLastUpdateCheck(app, System.currentTimeMillis())
                    if (latest != null && isNewer(latest.version, current)) {
                        Log.i(TAG, "update: ${latest.version} is out (have $current)")
                        state = State.Available(latest)
                        if (!manual && Prefs.autoUpdate(app)) update(fromScreen = false)
                    } else {
                        state = State.UpToDate
                    }
                }.onFailure { e ->
                    Log.w(TAG, "update check failed: $e")
                    state = if (manual) State.Failed(NO_CONNECTION, null) else State.Idle
                }
            }
        }
    }

    fun cancel() {
        cancelled = true
    }

    /** Downloads the APK (or reuses the one already checked) and installs it. */
    fun update(fromScreen: Boolean) {
        val r = release ?: return
        if (state is State.Downloading || state is State.Installing) return
        // Don't restart under a phone that is waiting for an OK; the next check tries again.
        if (!fromScreen && ConsentRegistry.hasPending()) return
        Prefs.setRelaunchAfterUpdate(app, fromScreen)
        val done = ready?.takeIf { it.first == r.version && it.second.exists() }?.second
        if (done != null) {
            install(r, done)
            return
        }
        cancelled = false
        state = State.Downloading(r, 0)
        io.execute {
            val result = runCatching { download(r) }
            main.post {
                result.onSuccess { file ->
                    ready = r.version to file
                    install(r, file)
                }.onFailure { e ->
                    state = if (e is Cancelled) State.Available(r) else State.Failed(e.message ?: DOWNLOAD_FAILED, r)
                }
            }
        }
    }

    // region GitHub

    private fun latest(): Release? {
        val conn = open(API_URL).apply { setRequestProperty("Accept", "application/vnd.github+json") }
        try {
            if (conn.responseCode == HttpURLConnection.HTTP_NOT_FOUND) return null // no releases yet
            if (conn.responseCode != HttpURLConnection.HTTP_OK) error("GitHub: ${conn.responseCode}")
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val assets = json.optJSONArray("assets") ?: return null
            val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                .firstOrNull { it.optString("name").endsWith(".apk") } ?: return null
            return Release(
                version = json.optString("tag_name").removePrefix("v"),
                notes = cleanNotes(json.optString("body")),
                apkUrl = apk.optString("browser_download_url"),
                size = apk.optLong("size"),
                sha256 = apk.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")?.lowercase(),
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun download(r: Release): File {
        val dir = dir.apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, "holt-drop-${r.version}.apk")
        val digest = MessageDigest.getInstance("SHA-256")
        val conn = open(r.apkUrl)
        try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) error("$DOWNLOAD_FAILED (${conn.responseCode})")
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: r.size
            var read = 0L
            var shown = -1
            conn.inputStream.use { input ->
                file.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled) throw Cancelled()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        read += n
                        val percent = if (total > 0) (read * 100 / total).toInt() else 0
                        if (percent != shown) {
                            shown = percent
                            main.post { if (state is State.Downloading) state = State.Downloading(r, percent) }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            file.delete()
            throw e
        } finally {
            conn.disconnect()
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        if (r.sha256 != null && hex != r.sha256) {
            file.delete()
            error(DAMAGED)
        }
        return file
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            // GitHub wants a User-Agent; this one says nothing about the user.
            setRequestProperty("User-Agent", "HoltDrop")
        }

    // endregion

    // region Installing

    private fun install(r: Release, file: File) {
        state = State.Installing(r)
        io.execute {
            val result = runCatching {
                val installer = app.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(app.packageName)
                    setSize(file.length())
                    // Once Holt Drop installed itself, Android 12+ lets later updates go without asking.
                    if (Build.VERSION.SDK_INT >= 31) {
                        setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                    }
                }
                val id = installer.createSession(params)
                installer.openSession(id).use { session ->
                    session.openWrite("holt-drop.apk", 0, file.length()).use { out ->
                        file.inputStream().use { it.copyTo(out) }
                        session.fsync(out)
                    }
                    val intent = Intent(ACTION_INSTALL_STATUS).setPackage(app.packageName)
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    session.commit(PendingIntent.getBroadcast(app, id, intent, flags).intentSender)
                }
            }
            result.onFailure { e ->
                main.post { state = State.Failed(e.message ?: INSTALL_NOT_STARTED, r) }
            }
        }
    }

    /** Opens Android's "Update Holt Drop?" prompt (from the screen only). */
    fun confirm(s: State.NeedsConfirmation) {
        Prefs.setRelaunchAfterUpdate(app, true)
        state = State.Installing(s.release)
        runCatching { app.startActivity(Intent(s.confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { state = State.Failed(INSTALL_NOT_STARTED, s.release) }
    }

    /** What Android's installer says: needs a confirmation, failed, or was cancelled. */
    private class InstallResult : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val r = release
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            Log.i(TAG, "update: installer status $status")
            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                    if (confirm == null || r == null) {
                        state = State.Failed(INSTALL_FAILED, r)
                        return
                    }
                    val waiting = State.NeedsConfirmation(r, confirm)
                    state = waiting
                    // In the background it waits for the Holt Drop screen.
                    if (screenVisible) confirm(waiting)
                }
                // The new version replaces this process; nothing more to do.
                PackageInstaller.STATUS_SUCCESS -> Unit
                PackageInstaller.STATUS_FAILURE_ABORTED -> if (r != null) state = State.Available(r)
                else -> {
                    val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    state = State.Failed(if (message.isNullOrBlank()) INSTALL_FAILED else "$INSTALL_FAILED: $message", r)
                }
            }
        }
    }

    // endregion

    private class Cancelled : Exception()

    private const val API_URL = "https://api.github.com/repos/deniserokhinme/holt-drop/releases/latest"
    private const val ACTION_INSTALL_STATUS = "dev.erokhin.holt.drop.INSTALL_STATUS"
    private const val DAY = 24 * 60 * 60 * 1000L

    /** Messages in the app's language, made when they happen (also on the download thread). */
    private fun text(id: Int): String = Languages.wrap(app).getString(id)
    private val NO_CONNECTION get() = text(R.string.update_no_connection)
    private val DOWNLOAD_FAILED get() = text(R.string.update_download_failed)
    private val DAMAGED get() = text(R.string.update_damaged)
    private val INSTALL_NOT_STARTED get() = text(R.string.update_not_started)
    private val INSTALL_FAILED get() = text(R.string.update_install_failed)

    /** 2026.10.0 is newer than 2026.9.2; "v" and anything after "-" don't count. */
    fun isNewer(candidate: String, installed: String): Boolean {
        fun parts(v: String) = v.removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val a = parts(candidate)
        val b = parts(installed)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** GitHub's release notes without the Markdown and the "Full Changelog" link. */
    internal fun cleanNotes(body: String): String =
        body.lines()
            .map { it.trim() }
            .filterNot { it.startsWith("**Full Changelog**") || it.startsWith("<!--") }
            .map { line ->
                line.removePrefix("### ").removePrefix("## ").removePrefix("# ")
                    .replace(Regex("^[*-] "), "• ")
                    .replace("**", "")
            }
            .joinToString("\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
}
