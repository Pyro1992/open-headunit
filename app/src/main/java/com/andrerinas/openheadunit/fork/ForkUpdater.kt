package com.andrerinas.openheadunit.fork

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.lifecycle.LifecycleCoroutineScope
import com.andrerinas.openheadunit.BuildConfig
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.ssl.ConscryptInitializer
import com.andrerinas.openheadunit.utils.AppLog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * Self-update for this fork: GitHub Actions publishes every build of the fork branch as a release
 * tagged "zxw-<build>" with the signed APK attached. The app compares that build number with the
 * one baked into it (BuildConfig.FORK_BUILD), downloads the APK and hands it to the system installer.
 *
 * Kept in its own file so merges from upstream do not touch it.
 */
object ForkUpdater {

    private const val TAG = "ForkUpdater"
    private const val TAG_PREFIX = "zxw-"
    private const val PREFS = "fork_updater"
    private const val KEY_PENDING_APK = "pending_apk"

    data class Release(val build: Int, val tag: String, val apkUrl: String, val apkSize: Long, val notes: String)

    /** Only GitHub builds that know their fork repository update themselves. */
    val isEnabled: Boolean
        get() = BuildConfig.FLAVOR == "github" && BuildConfig.FORK_REPO.isNotEmpty()

    /** Parses the GitHub releases JSON and returns the newest fork release that has its APK uploaded. */
    fun newestRelease(json: String): Release? {
        val arr = JSONArray(json)
        var best: Release? = null
        for (i in 0 until arr.length()) {
            val rel = arr.optJSONObject(i) ?: continue
            if (rel.optBoolean("draft", false) || rel.optBoolean("prerelease", false)) continue
            val tag = rel.optString("tag_name", "")
            val build = tag.removePrefix(TAG_PREFIX).takeIf { tag.startsWith(TAG_PREFIX) }?.toIntOrNull() ?: continue
            val assets = rel.optJSONArray("assets") ?: continue
            var apkUrl: String? = null
            var apkSize = 0L
            for (j in 0 until assets.length()) {
                val a = assets.optJSONObject(j) ?: continue
                if (a.optString("state", "uploaded") != "uploaded") continue
                if (!a.optString("name", "").endsWith(".apk")) continue
                apkUrl = a.optString("browser_download_url", "").takeIf { it.isNotEmpty() } ?: continue
                apkSize = a.optLong("size", 0L)
                break
            }
            if (apkUrl == null) continue
            if (best == null || build > best.build) {
                best = Release(build, tag, apkUrl, apkSize, rel.optString("body", ""))
            }
        }
        return best
    }

    private fun open(context: Context, url: String): HttpURLConnection {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000
            readTimeout = 20000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "OpenHeadunit-ForkUpdater")
        }
        if (conn is HttpsURLConnection) {
            ConscryptInitializer.httpsSocketFactory(context)?.let { conn.sslSocketFactory = it }
        }
        return conn
    }

    /** Opens [url], following redirects by hand: HttpURLConnection does not follow them across hosts. */
    private fun connect(context: Context, url: String): HttpURLConnection {
        var current = url
        repeat(5) {
            val conn = open(context, current)
            val code = conn.responseCode
            if (code in 300..399) {
                val next = conn.getHeaderField("Location") ?: throw Exception("Redirect without Location")
                conn.disconnect()
                current = URL(URL(current), next).toString()
            } else {
                if (code != 200) throw Exception("HTTP $code")
                return conn
            }
        }
        throw Exception("Too many redirects")
    }

    suspend fun fetchNewest(context: Context): Release? = withContext(Dispatchers.IO) {
        val conn = connect(context, "https://api.github.com/repos/${BuildConfig.FORK_REPO}/releases?per_page=15")
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        newestRelease(text)
    }

    private fun updateDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.cacheDir
        return File(base, "updates").apply { mkdirs() }
    }

    private suspend fun download(context: Context, rel: Release, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        val dir = updateDir(context)
        dir.listFiles()?.forEach { it.delete() }
        val target = File(dir, "openheadunit-${rel.tag}.apk")
        val conn = connect(context, rel.apkUrl)
        val total = if (rel.apkSize > 0) rel.apkSize else conn.contentLength.toLong()
        var done = 0L
        var lastPct = -1
        conn.inputStream.use { input ->
            FileOutputStream(target).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (total > 0) {
                        val pct = (done * 100 / total).toInt()
                        if (pct != lastPct) {
                            lastPct = pct
                            withContext(Dispatchers.Main) { onProgress(pct) }
                        }
                    }
                }
            }
        }
        if (rel.apkSize > 0 && target.length() != rel.apkSize) {
            target.delete()
            throw Exception("Download incomplete (${target.length()} of ${rel.apkSize} bytes)")
        }
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageArchiveInfo(target.absolutePath, 0)
        if (info == null || info.packageName != context.packageName) {
            target.delete()
            throw Exception("Downloaded file is not an Open Headunit APK")
        }
        target
    }

    /** Hands [apk] to the system installer, or first sends the user to allow installs from this app. */
    private fun install(activity: Activity, apk: File) {
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_PENDING_APK, apk.absolutePath).apply()
            com.andrerinas.openheadunit.utils.ToastUtils.showToast(activity, R.string.fork_update_allow_unknown_sources, Toast.LENGTH_LONG, force = true)
            try {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}")))
            } catch (e: Exception) {
                AppLog.e("$TAG: cannot open unknown-sources settings", e)
            }
            return
        }
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_PENDING_APK).apply()
        val uri = if (Build.VERSION.SDK_INT >= 24) {
            FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apk)
        } else {
            Uri.fromFile(apk)
        }
        @Suppress("DEPRECATION")
        val intent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        }
        try {
            activity.startActivity(intent)
        } catch (e: Exception) {
            AppLog.e("$TAG: installer did not start", e)
            com.andrerinas.openheadunit.utils.ToastUtils.showToast(activity, activity.getString(R.string.fork_update_failed, e.message), Toast.LENGTH_LONG, force = true)
        }
    }

    /** Call from onResume: finishes an install that waited for the "unknown sources" permission. */
    fun resumePendingInstall(activity: Activity) {
        if (!isEnabled) return
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val path = prefs.getString(KEY_PENDING_APK, null) ?: return
        val apk = File(path)
        if (!apk.exists()) { prefs.edit().remove(KEY_PENDING_APK).apply(); return }
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) return
        install(activity, apk)
    }

    private var checkedThisProcess = false
    private var checkInFlight = false

    /**
     * Checks GitHub for a newer fork build. [manual] shows the "up to date" and error dialogs too;
     * the automatic check at start runs once per app process and stays silent unless there is an update.
     */
    fun check(activity: Activity, scope: LifecycleCoroutineScope, manual: Boolean) {
        if (!isEnabled) return
        if (!manual) {
            // Retried on every resume until one check gets through: at boot the network may not be up yet.
            if (checkedThisProcess || checkInFlight) return
        } else {
            com.andrerinas.openheadunit.utils.ToastUtils.showToast(activity, R.string.checking_for_updates, Toast.LENGTH_SHORT, force = true)
        }
        checkInFlight = true
        scope.launch {
            val result = runCatching { fetchNewest(activity) }
            checkInFlight = false
            if (result.isSuccess) checkedThisProcess = true
            if (activity.isFinishing) return@launch
            result.fold(
                onSuccess = { rel ->
                    if (rel != null && rel.build > BuildConfig.FORK_BUILD) {
                        offer(activity, scope, rel)
                    } else if (manual) {
                        MaterialAlertDialogBuilder(activity, R.style.DarkAlertDialog)
                            .setTitle(R.string.update_not_available_title)
                            .setMessage(activity.getString(R.string.fork_update_up_to_date, BuildConfig.VERSION_NAME, BuildConfig.FORK_BUILD))
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                    }
                },
                onFailure = { e ->
                    AppLog.w("$TAG: update check failed: ${e.message}")
                    if (manual) {
                        com.andrerinas.openheadunit.utils.ToastUtils.showToast(activity, activity.getString(R.string.fork_update_failed, e.message), Toast.LENGTH_LONG, force = true)
                    }
                }
            )
        }
    }

    private fun offer(activity: Activity, scope: LifecycleCoroutineScope, rel: Release) {
        val notes = rel.notes.trim().take(1500)
        val message = activity.getString(R.string.fork_update_available_message, BuildConfig.FORK_BUILD, rel.build) +
            (if (notes.isNotEmpty()) "\n\n$notes" else "")
        MaterialAlertDialogBuilder(activity, R.style.DarkAlertDialog)
            .setTitle(R.string.update_available_title)
            .setMessage(message)
            .setNegativeButton(R.string.fork_update_later, null)
            .setPositiveButton(R.string.fork_update_install) { _, _ -> downloadAndInstall(activity, scope, rel) }
            .show()
    }

    private fun downloadAndInstall(activity: Activity, scope: LifecycleCoroutineScope, rel: Release) {
        val pad = (24 * activity.resources.displayMetrics.density).toInt()
        val label = TextView(activity).apply { text = activity.getString(R.string.fork_update_downloading, 0) }
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, pad)
            addView(label)
            addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val dialog: AlertDialog = MaterialAlertDialogBuilder(activity, R.style.DarkAlertDialog)
            .setTitle(rel.tag)
            .setView(layout)
            .setCancelable(false)
            .show()
        scope.launch {
            val result = runCatching {
                download(activity, rel) { pct ->
                    bar.progress = pct
                    label.text = activity.getString(R.string.fork_update_downloading, pct)
                }
            }
            if (dialog.isShowing) runCatching { dialog.dismiss() }
            if (activity.isFinishing) return@launch
            result.fold(
                onSuccess = { apk -> install(activity, apk) },
                onFailure = { e ->
                    AppLog.e("$TAG: download failed", e)
                    com.andrerinas.openheadunit.utils.ToastUtils.showToast(activity, activity.getString(R.string.fork_update_failed, e.message), Toast.LENGTH_LONG, force = true)
                }
            )
        }
    }
}
