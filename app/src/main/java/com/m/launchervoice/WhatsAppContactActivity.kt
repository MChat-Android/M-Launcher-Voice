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

/**
 * Resolves a spoken contact name against the phone address book and opens
 * that person's WhatsApp chat. This activity never sends a message.
 */
class WhatsAppContactActivity : Activity() {

    companion object {
        const val EXTRA_CONTACT_NAME = "com.m.launchervoice.EXTRA_WHATSAPP_CONTACT_NAME"
        private const val REQUEST_READ_CONTACTS = 7401
    }

    private data class ContactMatch(
        val displayName: String,
        val number: String,
        val score: Double
    )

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
            Toast.makeText(
                this,
                "Izin membaca kontak diperlukan untuk mencari nama kontak.",
                Toast.LENGTH_LONG
            ).show()
            finish()
        }
    }

    private fun openContactChat() {
        try {
            val requestedKey = normalize(requestedName)
            if (requestedKey.isBlank()) {
                showNotFound()
                return
            }

            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            val matches = LinkedHashMap<String, ContactMatch>()

            // Baca seluruh nomor agar simbol/aksen pada nama tidak menggagalkan
            // pencarian literal bawaan Android.
            contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                null
            )?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
                )
                val numberIndex = cursor.getColumnIndex(
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                )

                if (nameIndex >= 0 && numberIndex >= 0) {
                    while (cursor.moveToNext()) {
                        val displayName = cursor.getString(nameIndex).orEmpty().trim()
                        val number = cursor.getString(numberIndex).orEmpty().trim()
                        if (displayName.isBlank() || number.isBlank()) continue

                        val contactKey = normalize(displayName)
                        val score = matchScore(requestedKey, contactKey)
                        if (score < minimumMatchScore(requestedKey)) continue

                        val uniqueKey = contactKey + "|" + number.filter { it.isDigit() }
                        val previous = matches[uniqueKey]
                        if (previous == null || score > previous.score) {
                            matches[uniqueKey] = ContactMatch(displayName, number, score)
                        }
                    }
                }
            }

            val ranked = matches.values.sortedByDescending { it.score }
            if (ranked.isEmpty()) {
                showNotFound()
                return
            }

            val best = ranked.first()
            // Kandidat yang sama kuat harus dikonfirmasi, bukan dipilih diam-diam.
            val plausible = ranked.filter { best.score - it.score <= 0.08 }
            if (plausible.size > 1) {
                showContactChoices(plausible)
            } else {
                openWhatsAppChat(best.number)
            }
        } catch (_: SecurityException) {
            Toast.makeText(
                this,
                "M Asisten tidak mendapat izin membaca kontak.",
                Toast.LENGTH_LONG
            ).show()
            finish()
        } catch (_: Exception) {
            Toast.makeText(
                this,
                "Pencarian kontak tidak dapat dilakukan.",
                Toast.LENGTH_LONG
            ).show()
            finish()
        }
    }

    /**
     * Removes accents and decorative punctuation/symbols, including hearts.
     * "R♡ni" is normalized to "rni"; "Büdi" becomes "budi".
     */
    private fun normalize(value: String): String {
        val withoutAccents = Normalizer.normalize(value, Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
        return withoutAccents
            .lowercase(Locale("id", "ID"))
            .replace(Regex("[^\\p{L}\\p{N}]"), "")
            .trim()
    }

    private fun minimumMatchScore(request: String): Double =
        if (request.length < 4) 1.0 else 0.72

    private fun matchScore(request: String, candidate: String): Double {
        if (request.isBlank() || candidate.isBlank()) return 0.0
        if (request == candidate) return 1.0
        // Nama pendek hanya cocok jika benar-benar sama, untuk mencegah salah kontak.
        if (request.length < 4 || candidate.length < 4) return 0.0
        val distance = levenshteinDistance(request, candidate)
        return 1.0 - distance.toDouble() / maxOf(request.length, candidate.length)
    }

    private fun levenshteinDistance(first: String, second: String): Int {
        val previous = IntArray(second.length + 1) { it }
        val current = IntArray(second.length + 1)
        for (i in first.indices) {
            current[0] = i + 1
            for (j in second.indices) {
                val cost = if (first[i] == second[j]) 0 else 1
                current[j + 1] = minOf(
                    current[j] + 1,
                    previous[j + 1] + 1,
                    previous[j] + cost
                )
            }
            for (j in previous.indices) previous[j] = current[j]
        }
        return previous[second.length]
    }

    private fun showContactChoices(matches: List<ContactMatch>) {
        val labels = matches.map { match ->
            "${match.displayName} — ${match.number}"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Pilih kontak yang dimaksud")
            .setMessage("Ada beberapa kontak dengan nama yang mirip. Pilih orang yang benar.")
            .setItems(labels) { _, which ->
                if (which in matches.indices) {
                    openWhatsAppChat(matches[which].number)
                } else {
                    finish()
                }
            }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun showNotFound() {
        Toast.makeText(
            this,
            "Kontak $requestedName tidak ditemukan atau tidak memiliki nomor telepon.",
            Toast.LENGTH_LONG
        ).show()
        finish()
    }

    private fun openWhatsAppChat(phoneNumber: String) {
        val rawDigits = phoneNumber.filter { it.isDigit() }
        // Ubah nomor lokal Indonesia (08xx / 8xx) menjadi format internasional 62xx.
        val digits = when {
            rawDigits.startsWith("00") -> rawDigits.drop(2)
            rawDigits.startsWith("0") -> "62" + rawDigits.drop(1)
            rawDigits.startsWith("8") -> "62" + rawDigits
            else -> rawDigits
        }

        if (digits.length < 8) {
            Toast.makeText(this, "Nomor kontak tidak valid untuk WhatsApp.", Toast.LENGTH_LONG).show()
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
            Toast.makeText(
                this,
                "WhatsApp atau WhatsApp Business tidak ditemukan.",
                Toast.LENGTH_LONG
            ).show()
        }
        finish()
    }
}
