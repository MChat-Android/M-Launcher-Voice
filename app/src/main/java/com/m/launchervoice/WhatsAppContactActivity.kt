package com.m.launchervoice

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract
import android.content.pm.PackageManager
import android.Manifest
import android.widget.Toast
import java.util.Locale

/**
 * Resolves a spoken contact name against the phone address book and opens
 * that person's WhatsApp chat. This activity never sends a message.
 */
class WhatsAppContactActivity : Activity() {

    companion object {
        const val EXTRA_CONTACT_NAME = "com.m.launchervoice.EXTRA_WHATSAPP_CONTACT_NAME"
        private const val REQUEST_READ_CONTACTS = 7401
    }

    private var requestedName: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedName = intent.getStringExtra(EXTRA_CONTACT_NAME)?.trim().orEmpty()
        if (requestedName.isBlank()) {
            finish()
            return
        }

        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            openContactChat()
        } else {
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), REQUEST_READ_CONTACTS)
        }
    }

    @Deprecated("Deprecated in Android API; retained for compatibility with permission callback.")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_READ_CONTACTS) return
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            openContactChat()
        } else {
            Toast.makeText(this, "Izin membaca kontak diperlukan untuk mencari nama kontak.", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun openContactChat() {
        try {
            val filterUri = Uri.withAppendedPath(
                ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI,
                Uri.encode(requestedName)
            )
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            val normalizedRequest = normalize(requestedName)
            var selectedNumber: String? = null

            contentResolver.query(filterUri, projection, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numberIndex = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                var fallbackNumber: String? = null
                while (cursor.moveToNext()) {
                    if (nameIndex < 0 || numberIndex < 0) continue
                    val displayName = cursor.getString(nameIndex).orEmpty()
                    val number = cursor.getString(numberIndex).orEmpty()
                    if (number.isBlank()) continue
                    if (fallbackNumber == null) fallbackNumber = number
                    val normalizedDisplay = normalize(displayName)
                    if (normalizedDisplay == normalizedRequest ||
                        normalizedDisplay.startsWith(normalizedRequest)
                    ) {
                        selectedNumber = number
                        break
                    }
                }
                if (selectedNumber == null) selectedNumber = fallbackNumber
            }

            val rawDigits = selectedNumber.orEmpty().filter { it.isDigit() }
            // Ubah nomor lokal Indonesia (08xx / 8xx) menjadi format internasional 62xx.
            val digits = when {
                rawDigits.startsWith("00") -> rawDigits.drop(2)
                rawDigits.startsWith("0") -> "62" + rawDigits.drop(1)
                rawDigits.startsWith("8") -> "62" + rawDigits
                else -> rawDigits
            }
            if (digits.length < 8) {
                Toast.makeText(this, "Kontak $requestedName tidak ditemukan atau tidak memiliki nomor telepon.", Toast.LENGTH_LONG).show()
                finish()
                return
            }

            val chatUri = Uri.parse("https://wa.me/$digits")
            val packages = listOf("com.whatsapp", "com.whatsapp.w4b")
            var launched = false
            for (targetPackage in packages) {
                val chatIntent = Intent(Intent.ACTION_VIEW, chatUri).apply {
                    setPackage(targetPackage)
                }
                try {
                    startActivity(chatIntent)
                    launched = true
                    break
                } catch (_: Exception) {
                    // Coba edisi WhatsApp berikutnya.
                }
            }
            if (!launched) {
                Toast.makeText(this, "WhatsApp atau WhatsApp Business tidak ditemukan.", Toast.LENGTH_LONG).show()
            }
        } catch (_: SecurityException) {
            Toast.makeText(this, "M Asisten tidak mendapat izin membaca kontak.", Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            Toast.makeText(this, "Chat WhatsApp tidak dapat dibuka.", Toast.LENGTH_LONG).show()
        } finally {
            finish()
        }
    }

    private fun normalize(value: String): String =
        value.lowercase(Locale("id", "ID"))
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
}
