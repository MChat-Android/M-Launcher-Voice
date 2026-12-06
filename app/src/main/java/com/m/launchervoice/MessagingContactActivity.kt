package com.m.launchervoice

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract
import android.Manifest
import android.widget.Toast
import java.text.Normalizer
import java.util.Locale

/** Opens a contact chat when the target app supports phone-based deep links. Never sends messages. */
class MessagingContactActivity : Activity() {
    companion object {
        const val EXTRA_CONTACT_NAME = "com.m.launchervoice.EXTRA_MESSAGING_CONTACT_NAME"
        const val EXTRA_APP_NAME = "com.m.launchervoice.EXTRA_MESSAGING_APP_NAME"
        private const val REQUEST_READ_CONTACTS = 7402
    }
    private data class Match(val name: String, val number: String, val score: Double)
    private var requestedName = ""
    private var appName = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedName = intent.getStringExtra(EXTRA_CONTACT_NAME)?.trim().orEmpty()
        appName = intent.getStringExtra(EXTRA_APP_NAME)?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (requestedName.isBlank() || appName.isBlank()) { finish(); return }
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) findContact()
        else requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), REQUEST_READ_CONTACTS)
    }

    @Deprecated("Deprecated in Android API; retained for permission callback.")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_READ_CONTACTS) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) findContact()
        else { Toast.makeText(this, "Izin membaca kontak diperlukan.", Toast.LENGTH_LONG).show(); finish() }
    }

    private fun findContact() {
        try {
            val key = normalize(requestedName)
            val projection = arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER)
            val found = LinkedHashMap<String, Match>()
            contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, projection, null, null, null)?.use { cursor ->
                val ni = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val pi = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                if (ni >= 0 && pi >= 0) while (cursor.moveToNext()) {
                    val name = cursor.getString(ni).orEmpty().trim()
                    val number = cursor.getString(pi).orEmpty().trim()
                    if (name.isBlank() || number.isBlank()) continue
                    val score = matchScore(key, normalize(name))
                    if (score < if (key.length < 4) 1.0 else 0.72) continue
                    found[normalize(name) + "|" + number.filter(Char::isDigit)] = Match(name, number, score)
                }
            }
            val ranked = found.values.sortedByDescending { it.score }
            if (ranked.isEmpty()) { Toast.makeText(this, "Kontak $requestedName tidak ditemukan atau tidak memiliki nomor.", Toast.LENGTH_LONG).show(); finish(); return }
            val close = ranked.filter { ranked.first().score - it.score <= 0.08 }
            if (close.size > 1) {
                AlertDialog.Builder(this).setTitle("Pilih kontak yang dimaksud")
                    .setItems(close.map { "${it.name} — ${it.number}" }.toTypedArray()) { _, which ->
                        if (which in close.indices) openTarget(close[which].number) else finish()
                    }.setOnCancelListener { finish() }.show()
            } else openTarget(ranked.first().number)
        } catch (_: SecurityException) {
            Toast.makeText(this, "M Asisten tidak mendapat izin membaca kontak.", Toast.LENGTH_LONG).show(); finish()
        } catch (_: Exception) {
            Toast.makeText(this, "Pencarian kontak tidak dapat dilakukan.", Toast.LENGTH_LONG).show(); finish()
        }
    }

    private fun normalize(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            .lowercase(Locale("id", "ID")).replace(Regex("[^\\p{L}\\p{N}]"), "")

    private fun matchScore(a: String, b: String): Double {
        if (a.isBlank() || b.isBlank()) return 0.0
        if (a == b) return 1.0
        if (a.length < 4 || b.length < 4) return 0.0
        var previous = IntArray(b.length + 1) { it }
        var current = IntArray(b.length + 1)
        for (i in a.indices) {
            current[0] = i + 1
            for (j in b.indices) current[j + 1] = minOf(current[j] + 1, previous[j + 1] + 1, previous[j] + if (a[i] == b[j]) 0 else 1)
            val temp = previous; previous = current; current = temp
        }
        return 1.0 - previous[b.length].toDouble() / maxOf(a.length, b.length)
    }

    private fun openTarget(phone: String) {
        val raw = phone.filter(Char::isDigit)
        val digits = when { raw.startsWith("00") -> raw.drop(2); raw.startsWith("0") -> "62" + raw.drop(1); raw.startsWith("8") -> "62$raw"; else -> raw }
        if (digits.length < 8) { Toast.makeText(this, "Nomor kontak tidak valid.", Toast.LENGTH_LONG).show(); finish(); return }
        val encoded = Uri.encode("+$digits")
        val direct = when (appName) {
            "telegram" -> "tg://resolve?phone=$digits" to "org.telegram.messenger"
            "signal" -> "https://signal.me/#p/%2B$digits" to "org.thoughtcrime.securesms"
            "viber" -> "viber://chat?number=$encoded" to "com.viber.voip"
            else -> null
        }
        if (direct != null && launchUri(direct.first, direct.second)) { finish(); return }

        val packages = when (appName) {
            "messenger", "facebook messenger" -> listOf("com.facebook.orca")
            "line" -> listOf("jp.naver.line.android", "com.linecorp.lg")
            "telegram" -> listOf("org.telegram.messenger", "org.telegram.messenger.web")
            "signal" -> listOf("org.thoughtcrime.securesms")
            "viber" -> listOf("com.viber.voip")
            else -> emptyList()
        }
        val opened = packages.any { pkg ->
            try { val i = packageManager.getLaunchIntentForPackage(pkg) ?: return@any false; startActivity(i); true }
            catch (_: Exception) { false }
        }
        val label = when (appName) { "messenger", "facebook messenger" -> "Messenger"; "line" -> "LINE"; else -> appName.replaceFirstChar { it.uppercase() } }
        val message = if (!opened) "$label tidak ditemukan atau tidak dapat dibuka."
            else if (appName == "messenger" || appName == "facebook messenger" || appName == "line")
                "$label dibuka. Cari nama kontak di dalam aplikasi; tautan chat langsung berdasarkan nomor tidak didukung."
            else "$label dibuka, tetapi chat langsung tidak tersedia pada perangkat ini."
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun launchUri(uri: String, targetPackage: String): Boolean = try {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage(targetPackage)); true
    } catch (_: Exception) { false }
}
