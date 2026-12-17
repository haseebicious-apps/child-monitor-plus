/*
 * This file is part of Child Monitor Plus.
 * GitHub flavor updater: checks GitHub Releases on user request and installs signed APKs.
 * Excluded from the F-Droid flavor at compile time.
 *
 * Child Monitor Plus is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Child Monitor Plus is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Child Monitor Plus. If not, see <http://www.gnu.org/licenses/>.
 */
package de.rochefort.childmonitor

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

object AppUpdater {
    const val isSupported: Boolean = true

    private const val TAG = "AppUpdater"
    private const val RELEASES_API_URL =
        "https://api.github.com/repos/haseebicious-apps/child-monitor-plus/releases/latest"
    private const val RELEASES_WEB_URL =
        "https://github.com/haseebicious-apps/child-monitor-plus/releases"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val checking = AtomicBoolean(false)

    private data class ReleaseInfo(
        val version: String,
        val notes: String,
        val apkName: String,
        val apkUrl: String,
        val htmlUrl: String
    )

    fun checkForUpdates(activity: AppCompatActivity) {
        if (!checking.compareAndSet(false, true)) return
        Toast.makeText(activity, R.string.checkingForUpdates, Toast.LENGTH_SHORT).show()

        val currentVersion = getInstalledVersionName(activity)
        Thread({
            try {
                val release = fetchLatestRelease(currentVersion)
                mainHandler.post {
                    checking.set(false)
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    if (release == null) {
                        Toast.makeText(activity, R.string.updateCheckFailed, Toast.LENGTH_LONG).show()
                        return@post
                    }
                    if (compareVersions(release.version, currentVersion) > 0) {
                        showUpdateAvailableDialog(activity, currentVersion, release)
                    } else {
                        Toast.makeText(
                            activity,
                            activity.getString(R.string.alreadyUpToDate, currentVersion),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Update check failed", e)
                mainHandler.post {
                    checking.set(false)
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        Toast.makeText(activity, R.string.updateCheckFailed, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }, "AppUpdaterCheck").apply {
            isDaemon = true
            start()
        }
    }

    private fun fetchLatestRelease(currentVersion: String): ReleaseInfo? {
        val conn = (URL(RELEASES_API_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "ChildMonitorPlus/$currentVersion")
        }
        return try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "GitHub API returned HTTP ${conn.responseCode}")
                return null
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name", "").removePrefix("v").removePrefix("V").trim()
            if (tag.isEmpty()) return null
            val notes = json.optString("body", "").trim()
            val htmlUrl = json.optString("html_url", RELEASES_WEB_URL)
            val assets = json.optJSONArray("assets")

            var apkName = ""
            var apkUrl = ""
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    val url = asset.optString("browser_download_url", "")
                    if (name.endsWith(".apk", ignoreCase = true) && url.startsWith("https://")) {
                        apkName = name
                        apkUrl = url
                        break
                    }
                }
            }
            if (apkUrl.isEmpty()) return null
            ReleaseInfo(tag, notes, apkName, apkUrl, htmlUrl)
        } finally {
            conn.disconnect()
        }
    }

    private fun showUpdateAvailableDialog(
        activity: AppCompatActivity,
        currentVersion: String,
        release: ReleaseInfo
    ) {
        val msg = StringBuilder()
            .append(activity.getString(R.string.updateAvailableSummary, currentVersion, release.version))
        if (release.notes.isNotBlank()) {
            msg.append("\n\n").append(release.notes.take(600))
        }

        MaterialAlertDialogBuilder(activity, R.style.Theme_ChildMonitor_Dialog)
            .setTitle(R.string.updateAvailableTitle)
            .setMessage(msg.toString())
            .setPositiveButton(R.string.downloadAndInstall) { _, _ ->
                startDownloadAndInstall(activity, release)
            }
            .setNeutralButton(R.string.openInBrowser) { _, _ ->
                try {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.htmlUrl)))
                } catch (_: Exception) {
                }
            }
            .setNegativeButton(R.string.later, null)
            .show()
    }

    private fun startDownloadAndInstall(activity: AppCompatActivity, release: ReleaseInfo) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            MaterialAlertDialogBuilder(activity, R.style.Theme_ChildMonitor_Dialog)
                .setTitle(R.string.installPermissionTitle)
                .setMessage(R.string.installPermissionMessage)
                .setPositiveButton(R.string.openSettings) { _, _ ->
                    try {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${activity.packageName}")
                        )
                        activity.startActivity(intent)
                    } catch (_: Exception) {
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }

        val cancelled = AtomicBoolean(false)
        val density = activity.resources.displayMetrics.density
        val pad = (20 * density).toInt()

        val statusTv = TextView(activity).apply {
            text = activity.getString(R.string.downloadingUpdate, release.version)
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(statusTv)
            addView(progressBar)
        }

        val dialog = MaterialAlertDialogBuilder(activity, R.style.Theme_ChildMonitor_Dialog)
            .setTitle(R.string.updateAvailableTitle)
            .setView(container)
            .setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ ->
                cancelled.set(true)
            }
            .create()
        dialog.show()

        val currentVersion = getInstalledVersionName(activity)
        Thread({
            var targetFile: File? = null
            try {
                val updatesDir = File(activity.cacheDir, "updates").apply { mkdirs() }
                // Clean old cached APKs
                updatesDir.listFiles()?.forEach { it.delete() }

                val safeName = release.apkName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                    .ifBlank { "update.apk" }
                val outFile = File(updatesDir, safeName)
                targetFile = outFile

                val conn = (URL(release.apkUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    setRequestProperty("User-Agent", "ChildMonitorPlus/$currentVersion")
                }
                try {
                    if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                        throw IllegalStateException("HTTP ${conn.responseCode}")
                    }
                    val totalBytes = conn.contentLengthLong
                    if (totalBytes > 0) {
                        mainHandler.post { progressBar.isIndeterminate = false }
                    }

                    BufferedInputStream(conn.inputStream).use { input ->
                        FileOutputStream(outFile).use { output ->
                            val buf = ByteArray(16 * 1024)
                            var downloaded = 0L
                            var lastPct = -1
                            while (true) {
                                if (cancelled.get()) {
                                    outFile.delete()
                                    return@Thread
                                }
                                val read = input.read(buf)
                                if (read < 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                if (totalBytes > 0) {
                                    val pct = ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        mainHandler.post { progressBar.progress = pct }
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    conn.disconnect()
                }

                if (cancelled.get()) {
                    outFile.delete()
                    return@Thread
                }

                mainHandler.post {
                    try { dialog.dismiss() } catch (_: Exception) {}
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        launchInstaller(activity, outFile)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to download update APK", e)
                targetFile?.delete()
                mainHandler.post {
                    try { dialog.dismiss() } catch (_: Exception) {}
                    if (!activity.isFinishing && !activity.isDestroyed && !cancelled.get()) {
                        Toast.makeText(activity, R.string.updateDownloadFailed, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }, "AppUpdaterDownload").apply {
            isDaemon = true
            start()
        }
    }

    private fun launchInstaller(activity: AppCompatActivity, apkFile: File) {
        try {
            val uri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.updater.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch APK installer", e)
            Toast.makeText(activity, R.string.updateDownloadFailed, Toast.LENGTH_LONG).show()
        }
    }

    private fun getInstalledVersionName(activity: AppCompatActivity): String {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                activity.packageManager.getPackageInfo(
                    activity.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                activity.packageManager.getPackageInfo(activity.packageName, 0)
            }
            info.versionName ?: "0.0.0"
        } catch (_: Exception) {
            "0.0.0"
        }
    }

    internal fun compareVersions(latest: String, current: String): Int {
        val a = latest.split(".").map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        val b = current.split(".").map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        val maxLen = maxOf(a.size, b.size)
        for (i in 0 until maxLen) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        return 0
    }
}
