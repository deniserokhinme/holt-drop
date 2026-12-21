package dev.erokhin.holt.drop.opener

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import dev.erokhin.holt.drop.R
import dev.erokhin.holt.drop.TAG
import dev.erokhin.holt.drop.i18n.Languages
import dev.erokhin.holt.drop.quickshare.TextKind
import java.io.File

/**
 * Opens what arrived:
 * - links: the app made for them (YouTube, …), else Holt Web, else whatever handles VIEW;
 * - plain text: to the clipboard, for the Paste button in Holt Web;
 * - files: ACTION_VIEW with their type, so the TV's default app opens them (pictures → Holt Web,
 *   video → player, APK → package installer).
 *
 * Starting an activity from a background service needs the "display over other apps" permission
 * on Android 10+: adb shell appops set dev.erokhin.holt.drop SYSTEM_ALERT_WINDOW allow
 */
object Opener {
    private val URL_REGEX = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)

    /**
     * Holt Web package names, newest first. Google TV ships a stub that swallows plain web links
     * ("no browser"), so links go straight to Holt Web when it is installed.
     */
    private val HOLT_WEB_PACKAGES = listOf("dev.erokhin.holt.web", "dev.couch.browser")

    fun openText(context: Context, text: String, kind: TextKind) {
        val url = when (kind) {
            TextKind.URL -> text.trim()
            else -> URL_REGEX.find(text)?.value
        }
        when {
            url != null -> openUrl(context, Uri.parse(url))
            else -> copyText(context, text)
        }
    }

    /**
     * Plain text (no link) goes to the clipboard instead of a window, so it doesn't cover the field
     * it is meant for: the Paste button in Holt Web (or hold OK in a field) picks it up.
     */
    private fun copyText(context: Context, text: String) {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("Holt Drop", text))
        Toast.makeText(context, Languages.wrap(context).getString(R.string.text_copied), Toast.LENGTH_LONG).show()
    }

    private fun openUrl(context: Context, uri: Uri) {
        val scheme = uri.scheme?.lowercase()
        if (scheme == "http" || scheme == "https") {
            // A YouTube link should open YouTube, a Netflix link Netflix, …; everything else Holt Web.
            if (openInSpecialistApp(context, uri)) return
            val browser = HOLT_WEB_PACKAGES.firstOrNull { isInstalled(context, it) }
            if (browser != null && openInHoltWeb(context, browser, uri)) return
        }
        view(context, uri, mimeType = null, grantRead = false)
    }

    /**
     * Apps that claim this exact link but are not browsers. A browser (or Google TV's "no browser"
     * stub) also claims a link to a made-up site, so anything that does is left out.
     */
    private fun specialistApps(context: Context, uri: Uri): List<String> {
        val pm = context.packageManager
        fun handlers(target: Uri): List<String> =
            pm.queryIntentActivities(
                // No CATEGORY_BROWSABLE: TV apps (YouTube for TV) often declare their links without it.
                Intent(Intent.ACTION_VIEW, target),
                PackageManager.MATCH_ALL,
            ).map { it.activityInfo.packageName }.distinct()
        val generic = handlers(Uri.parse("https://holt-drop-probe.invalid/x")).toSet()
        val apps = handlers(uri).filter { it !in generic && it != context.packageName && it !in HOLT_WEB_PACKAGES }
        Log.d(TAG, "Apps for $uri: $apps (browsers: $generic)")
        return apps
    }

    private fun openInSpecialistApp(context: Context, uri: Uri): Boolean {
        for (pkg in specialistApps(context, uri)) {
            val intent = Intent(Intent.ACTION_VIEW, uri)
                .setPackage(pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
                Log.d(TAG, "Opened $uri in app $pkg")
                return true
            } catch (e: Exception) {
                Log.d(TAG, "$pkg can't take $uri: $e")
            }
        }
        return false
    }

    /** Prefer Holt Web's own VIEW handler; if it has none yet, start its launcher activity with the URL. */
    private fun openInHoltWeb(context: Context, packageName: String, uri: Uri): Boolean {
        val view = Intent(Intent.ACTION_VIEW, uri)
            .setPackage(packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launch = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: context.packageManager.getLeanbackLaunchIntentForPackage(packageName)
        for (intent in listOfNotNull(view, launch?.setAction(Intent.ACTION_VIEW)?.setData(uri)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) {
            try {
                context.startActivity(intent)
                Log.d(TAG, "Opened $uri in $packageName (${intent.component ?: "VIEW"})")
                return true
            } catch (e: ActivityNotFoundException) {
                Log.d(TAG, "$packageName can't take $intent: $e")
            }
        }
        return false
    }

    private fun isInstalled(context: Context, packageName: String): Boolean = try {
        context.packageManager.getPackageInfo(packageName, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    fun openFile(context: Context, file: File, announcedMimeType: String) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        // Photos too: whatever shows pictures on this TV (Holt Web does).
        view(context, uri, resolveMimeType(file, announcedMimeType), grantRead = true)
    }

    private fun resolveMimeType(file: File, announced: String): String {
        if (announced.isNotBlank() && announced != "application/octet-stream") return announced
        val ext = file.extension.lowercase()
        if (ext == "apk") return "application/vnd.android.package-archive"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private fun view(context: Context, uri: Uri, mimeType: String?, grantRead: Boolean) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            if (mimeType != null) setDataAndType(uri, mimeType) else data = uri
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (grantRead) addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        Log.d(TAG, "ACTION_VIEW $uri ($mimeType)")
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "No app for $uri ($mimeType)", e)
            Toast.makeText(context, Languages.wrap(context).getString(R.string.no_app_to_open, uri.toString()), Toast.LENGTH_LONG).show()
        }
    }
}
