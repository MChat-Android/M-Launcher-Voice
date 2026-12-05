package com.m.launchervoice

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import org.json.JSONArray

/** Checks official GitHub Releases and installs a signed APK through Android. */
object MAsistenInAppUpdater {
    private const val RELEASE_API = "https://api.github.com/repos/MChat-Android/M-Launcher-Voice/releases?per_page=100"
    private const val APK_NAME = "masisten.apk"
    private const val APK_MIME = "application/vnd.android.package-archive"
    private const val PREFS = "m_asisten_in_app_update"
    private const val KEY_DOWNLOAD_ID = "download_id"
    private const val KEY_PENDING_URI = "pending_install_uri"
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var receiverRegistered = false

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
            val expected = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_DOWNLOAD_ID, -2L)
            if (id == expected) handleCompletedDownload(context.applicationContext, id)
        }
    }

    fun checkAndInstall(context: Context, onStatus: (String) -> Unit) {
        val app = context.applicationContext
        val pending = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PENDING_URI, null)
        if (!pending.isNullOrBlank()) {
            if (installPending(context, requestPermission = true)) onStatus("Pemasang Android dibuka.")
            else onStatus("Izinkan pemasangan aplikasi dari sumber ini, lalu kembali ke M Asisten.")
            return
        }

        if (resumeExistingDownload(context, onStatus)) return
        onStatus("Memeriksa versi terbaru...")
        executor.execute {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(RELEASE_API).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15000
                    readTimeout = 15000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("Cache-Control", "no-cache")
                    setRequestProperty("Pragma", "no-cache")
                    setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                    setRequestProperty("User-Agent", "M-Asisten-Android-Updater")
                }
                val code = connection.responseCode
                if (code != HttpURLConnection.HTTP_OK) {
                    throw IllegalStateException(if (code == 404) "Belum ada pembaruan resmi yang diterbitkan." else "GitHub tidak dapat diperiksa (HTTP $code).")
                }
                val releases = JSONArray(connection.inputStream.bufferedReader().use { it.readText() })
                @Suppress("DEPRECATION")
                val installedInfo = context.packageManager.getPackageInfo(context.packageName, 0)
                val installedCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    installedInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    installedInfo.versionCode.toLong()
                }
                val installedName = installedInfo.versionName.orEmpty()

                // Jangan mengandalkan urutan API GitHub: stable dan pre-release dapat
                // tercampur. Pilih kode versi Android paling tinggi dari seluruh rilis
                // yang memiliki masisten.apk, agar build terbaru tidak terlewat.
                var selectedVersion = ""
                var selectedUrl: String? = null
                var selectedCode: Int? = null
                var highestVersionCode = Long.MIN_VALUE
                for (index in 0 until releases.length()) {
                    val release = releases.optJSONObject(index) ?: continue
                    if (release.optBoolean("draft", true)) continue
                    val tag = release.optString("tag_name").trim().removePrefix("v").removePrefix("V")
                    if (tag.isBlank()) continue
                    val assets = release.optJSONArray("assets") ?: continue
                    var candidateUrl: String? = null
                    for (assetIndex in 0 until assets.length()) {
                        val asset = assets.optJSONObject(assetIndex) ?: continue
                        if (asset.optString("name") == APK_NAME) {
                            candidateUrl = asset.optString("browser_download_url")
                                .takeIf { it.startsWith("https://") }
                            break
                        }
                    }
                    if (candidateUrl == null) continue
                    val body = release.optString("body")
                    val codeFromBody = Regex("(?im)^Kode versi:\\s*(\\d+)\\s*$")
                        .find(body)?.groupValues?.get(1)?.toIntOrNull()
                    val candidateCode = codeFromBody ?: tag.substringAfterLast('-').toIntOrNull()
                    val priority = candidateCode?.toLong() ?: 0L
                    if (selectedUrl == null || priority > highestVersionCode) {
                        selectedVersion = tag
                        selectedUrl = candidateUrl
                        selectedCode = candidateCode
                        highestVersionCode = priority
                    }
                }

                val latest = selectedVersion
                val downloadUrl = selectedUrl
                    ?: throw IllegalStateException("Belum ada APK pembaruan yang diterbitkan.")
                val isNewer = if (selectedCode != null) {
                    selectedCode.toLong() > installedCode
                } else {
                    compareVersions(latest, installedName) > 0
                }
                if (!isNewer) {
                    onMain(context, onStatus, "M Asisten sudah menggunakan versi terbaru.")
                    return@execute
                }
                onMain(context, onStatus, "Versi $latest ditemukan. Mengunduh APK...")
                enqueueDownload(context, downloadUrl, latest)
                onMain(context, onStatus, "Mengunduh versi $latest. Tunggu notifikasi unduhan selesai.")
            } catch (error: Exception) {
                val message = if (error is java.io.IOException) {
                    "Koneksi internet terputus saat memeriksa pembaruan. Sambungkan kembali lalu tekan UPDATE."
                } else {
                    error.message?.takeIf { it.isNotBlank() } ?: "Pemeriksaan pembaruan gagal. Periksa koneksi internet."
                }
                onMain(context, onStatus, message)
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun enqueueDownload(context: Context, url: String, version: String) {
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle("M Asisten $version")
            .setDescription("Mengunduh pembaruan resmi M Asisten")
            .setMimeType(APK_MIME)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(false)
            .setDestinationInExternalFilesDir(context, android.os.Environment.DIRECTORY_DOWNLOADS, "masisten-update.apk")
        val id = manager.enqueue(request)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_DOWNLOAD_ID, id).remove(KEY_PENDING_URI).apply()
        registerDownloadReceiver(context.applicationContext)
    }

    @Synchronized
    private fun registerDownloadReceiver(context: Context) {
        if (receiverRegistered) return
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(downloadReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            context.registerReceiver(downloadReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun resumeExistingDownload(context: Context, onStatus: (String) -> Unit): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val id = prefs.getLong(KEY_DOWNLOAD_ID, -1L)
        if (id < 0L) return false
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        manager.query(DownloadManager.Query().setFilterById(id)).use { cursor ->
            if (!cursor.moveToFirst()) {
                prefs.edit().remove(KEY_DOWNLOAD_ID).apply()
                return false
            }
            val index = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
            val status = if (index >= 0) cursor.getInt(index) else -1
            when (status) {
                DownloadManager.STATUS_PENDING,
                DownloadManager.STATUS_RUNNING,
                DownloadManager.STATUS_PAUSED -> {
                    val reasonIndex = cursor.getColumnIndex(DownloadManager.COLUMN_REASON)
                    val reason = if (reasonIndex >= 0) cursor.getInt(reasonIndex) else 0
                    val message = if (reason == DownloadManager.PAUSED_WAITING_FOR_NETWORK ||
                        reason == DownloadManager.PAUSED_WAITING_TO_RETRY) {
                        "Unduhan pembaruan masih berlangsung. Jaringan terputus; unduhan akan dilanjutkan otomatis setelah internet kembali."
                    } else {
                        "Unduhan pembaruan masih berlangsung. Tunggu hingga selesai."
                    }
                    onStatus(message)
                    return true
                }
                DownloadManager.STATUS_SUCCESSFUL -> {
                    val uri = manager.getUriForDownloadedFile(id)
                    if (uri != null) {
                        prefs.edit().putString(KEY_PENDING_URI, uri.toString()).apply()
                        if (installPending(context, requestPermission = true)) onStatus("Pemasang Android dibuka.")
                        else onStatus("Unduhan selesai. Izinkan pemasangan aplikasi dari sumber ini.")
                    } else {
                        onStatus("Unduhan selesai, tetapi berkas tidak dapat dibaca. Coba periksa pembaruan lagi.")
                    }
                    return true
                }
                DownloadManager.STATUS_FAILED -> {
                    prefs.edit().remove(KEY_DOWNLOAD_ID).apply()
                    return false
                }
                else -> {
                    onStatus("Status unduhan sedang diperiksa. Coba lagi sebentar.")
                    return true
                }
            }
        }
    }

    /** Returns download percentage while DownloadManager is transferring the APK. */
    fun getDownloadProgress(context: Context): Int? {
        val id = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_DOWNLOAD_ID, -1L)
        if (id < 0L) return null
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        manager.query(DownloadManager.Query().setFilterById(id)).use { cursor ->
            if (!cursor.moveToFirst()) return null
            val statusIndex = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
            val status = if (statusIndex >= 0) cursor.getInt(statusIndex) else -1
            when (status) {
                DownloadManager.STATUS_SUCCESSFUL -> return 100
                DownloadManager.STATUS_FAILED -> return -1
                DownloadManager.STATUS_PENDING,
                DownloadManager.STATUS_RUNNING,
                DownloadManager.STATUS_PAUSED -> {
                    val downloadedIndex = cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                    val totalIndex = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                    val downloaded = if (downloadedIndex >= 0) cursor.getLong(downloadedIndex) else 0L
                    val total = if (totalIndex >= 0) cursor.getLong(totalIndex) else -1L
                    return if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                }
                else -> return null
            }
        }
    }

    private fun handleCompletedDownload(context: Context, id: Long) {
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        manager.query(DownloadManager.Query().setFilterById(id)).use { cursor ->
            if (!cursor.moveToFirst()) return
            val index = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
            val status = if (index >= 0) cursor.getInt(index) else -1
            if (status == DownloadManager.STATUS_SUCCESSFUL) {
                val uri = manager.getUriForDownloadedFile(id) ?: return
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_PENDING_URI, uri.toString()).apply()
                installPending(context, requestPermission = false)
            } else if (status == DownloadManager.STATUS_FAILED) {
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_DOWNLOAD_ID).apply()
            }
        }
    }

    /** Recovers a completed DownloadManager transfer after the app is reopened. */
    fun resumeCompletedDownload(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_PENDING_URI, null) != null) {
            installPending(context, requestPermission = false)
            return
        }
        val id = prefs.getLong(KEY_DOWNLOAD_ID, -1L)
        if (id < 0L) return
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        manager.query(DownloadManager.Query().setFilterById(id)).use { cursor ->
            if (!cursor.moveToFirst()) return
            val index = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
            val status = if (index >= 0) cursor.getInt(index) else -1
            if (status == DownloadManager.STATUS_SUCCESSFUL) {
                val uri = manager.getUriForDownloadedFile(id) ?: return
                prefs.edit().putString(KEY_PENDING_URI, uri.toString()).apply()
                installPending(context, requestPermission = false)
            }
        }
    }

    /** Keeps the APK URI until Android permits installation. */
    fun installPending(context: Context, requestPermission: Boolean): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val uriText = prefs.getString(KEY_PENDING_URI, null) ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            if (requestPermission) {
                context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            return false
        }
        return try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(uriText), APK_MIME)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            prefs.edit().remove(KEY_PENDING_URI).remove(KEY_DOWNLOAD_ID).apply()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun compareVersions(first: String, second: String): Int {
        val a = first.split(".", "-", "+").map { it.toIntOrNull() ?: 0 }
        val b = second.split(".", "-", "+").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val comparison = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 })
            if (comparison != 0) return comparison
        }
        return 0
    }

    private fun onMain(context: Context, callback: (String) -> Unit, message: String) {
        android.os.Handler(context.mainLooper).post { callback(message) }
    }
}
