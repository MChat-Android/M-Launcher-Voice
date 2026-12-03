package com.m.launchervoice

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class AppUpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val checksumUrl: String
)

object AppUpdater {
    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/MChat-Android/M-Launcher-Voice/releases/latest"
    private const val APK_NAME = "masisten.apk"
    private const val CHECKSUM_NAME = "masisten.apk.sha256"
    private val mainHandler = Handler(Looper.getMainLooper())

    fun check(context: Context, callback: (Result<AppUpdateInfo?>) -> Unit) {
        Thread {
            val result = runCatching {
                val connection = (URL(LATEST_RELEASE_URL).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15000
                    readTimeout = 15000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "M-Asisten-Android")
                }
                try {
                    check(connection.responseCode in 200..299) {
                        "Server pembaruan tidak dapat dihubungi (\u0024{connection.responseCode})"
                    }
                    val release = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                    val tag = release.optString("tag_name")
                    val versionCode = Regex("-(\\d+)$").find(tag)?.groupValues?.get(1)?.toIntOrNull()
                        ?: error("Nomor versi pembaruan tidak valid")
                    val versionName = tag.removePrefix("v").substringBeforeLast("-")
                    val assets = release.getJSONArray("assets")
                    var apkUrl: String? = null
                    var checksumUrl: String? = null
                    for (index in 0 until assets.length()) {
                        val asset = assets.getJSONObject(index)
                        when (asset.optString("name")) {
                            APK_NAME -> apkUrl = asset.optString("browser_download_url")
                            CHECKSUM_NAME -> checksumUrl = asset.optString("browser_download_url")
                        }
                    }
                    check(!apkUrl.isNullOrBlank() && !checksumUrl.isNullOrBlank()) {
                        "Berkas pembaruan belum lengkap"
                    }
                    val currentVersion = context.packageManager
                        .getPackageInfo(context.packageName, 0).longVersionCode.toInt()
                    if (versionCode > currentVersion) {
                        AppUpdateInfo(versionCode, versionName, apkUrl!!, checksumUrl!!)
                    } else {
                        null
                    }
                } finally {
                    connection.disconnect()
                }
            }
            mainHandler.post { callback(result) }
        }.start()
    }

    fun download(context: Context, info: AppUpdateInfo, callback: (Result<File>) -> Unit) {
        Thread {
            val result = runCatching {
                val folder = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    ?: error("Penyimpanan unduhan tidak tersedia")
                if (!folder.exists()) folder.mkdirs()
                val apkFile = File(folder, "masisten-update.apk")
                val checksumText = readUrl(info.checksumUrl).trim()
                val expectedHash = checksumText.substringBefore(' ').trim().lowercase()
                check(expectedHash.matches(Regex("[a-f0-9]{64}"))) {
                    "Checksum pembaruan tidak valid"
                }
                URL(info.apkUrl).openStream().use { input ->
                    apkFile.outputStream().use { output -> input.copyTo(output) }
                }
                val actualHash = MessageDigest.getInstance("SHA-256")
                    .digest(apkFile.readBytes())
                    .joinToString("") { "%02x".format(it) }
                check(actualHash == expectedHash) { "Verifikasi keamanan APK gagal" }
                apkFile
            }
            mainHandler.post { callback(result) }
        }.start()
    }

    fun install(context: Context, apkFile: File) {
        check(apkFile.exists() && apkFile.length() > 0L) { "File pembaruan tidak ditemukan" }
        if (!context.packageManager.canRequestPackageInstalls()) {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:\u0024{context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(settingsIntent)
            return
        }
        val uri = FileProvider.getUriForFile(
            context,
            "\u0024{context.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
    }

    private fun readUrl(address: String): String {
        val connection = (URL(address).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20000
            readTimeout = 30000
            setRequestProperty("User-Agent", "M-Asisten-Android")
        }
        return try {
            check(connection.responseCode in 200..299) { "Gagal mengambil checksum APK" }
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }
}
