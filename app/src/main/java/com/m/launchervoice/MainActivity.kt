package com.m.launchervoice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.io.File
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                MAsistenHome()
            }
        }
    }
}

private val Night = Color(0xFF081321)
private val Panel = Color(0xFF14243A)
private val Blue = Color(0xFF397BFF)
private val Cyan = Color(0xFF41D9E8)
private val SoftText = Color(0xFFB7C7D9)

@Composable
private fun MAsistenHome() {
    val context = LocalContext.current
    var recognizedText by remember { mutableStateOf("Tekan mikrofon dan ucapkan perintah.") }
    var statusText by remember { mutableStateOf("Mode Standar siap digunakan") }
    var vipActive by remember { mutableStateOf(false) }
    var showVipInfo by remember { mutableStateOf(false) }
    var updateStatus by remember { mutableStateOf("Periksa pembaruan M Asisten di sini.") }
    var updateInfo by remember { mutableStateOf<AppUpdateInfo?>(null) }
    var downloadedUpdate by remember { mutableStateOf<File?>(null) }
    var isCheckingUpdate by remember { mutableStateOf(false) }
    var isDownloadingUpdate by remember { mutableStateOf(false) }
    var speechLanguage by remember { mutableStateOf("Menyiapkan suara perangkat...") }

    val speechOutput = remember {
        StandardSpeechOutput(context) { ready, languageLabel ->
            speechLanguage = if (ready) "Bahasa suara: $languageLabel" else languageLabel
        }
    }

    DisposableEffect(speechOutput) {
        onDispose { speechOutput.shutdown() }
    }

    fun speak(message: String) {
        speechOutput.speak(message)
    }

    fun handleCommand(raw: String) {
        val command = raw.lowercase(Locale.ROOT).trim().replace(Regex("\\s+"), " ")
        recognizedText = raw
        when {
            command.contains("bantuan perintah") || command == "bantuan" -> {
                statusText = "Daftar perintah dasar dibacakan"
                speak("Ucapkan: buka telepon, buka pesan, buka kamera, buka kontak, buka jam, buka kalender, buka peta, buka pengaturan, atau buka browser.")
            }
            command.contains("buka telepon") || command.contains("buka panggilan") -> {
                val opened = runCatching { context.startActivity(Intent(Intent.ACTION_DIAL)) }.isSuccess
                statusText = if (opened) "Membuka telepon" else "Aplikasi telepon tidak tersedia"
                speak(statusText)
            }
            command.contains("buka pesan") || command.contains("buka sms") -> {
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING)
                val opened = runCatching { context.startActivity(intent) }.isSuccess
                statusText = if (opened) "Membuka pesan" else "Aplikasi pesan tidak ditemukan"
                speak(statusText)
            }
            command.contains("buka kamera") || command.contains("ambil foto") -> {
                val intent = Intent("android.media.action.STILL_IMAGE_CAMERA")
                val opened = runCatching { context.startActivity(intent) }.isSuccess
                statusText = if (opened) "Membuka kamera" else "Kamera tidak tersedia"
                speak(statusText)
            }
            command.contains("buka kontak") || command.contains("lihat kontak") -> {
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CONTACTS)
                val opened = runCatching { context.startActivity(intent) }.isSuccess
                statusText = if (opened) "Membuka kontak" else "Aplikasi kontak tidak tersedia"
                speak(statusText)
            }
            command.contains("buka jam") || command.contains("buka alarm") -> {
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_ALARM)
                val opened = runCatching { context.startActivity(intent) }.isSuccess
                statusText = if (opened) "Membuka jam" else "Aplikasi jam tidak tersedia"
                speak(statusText)
            }
            command.contains("buka kalender") -> {
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALENDAR)
                val opened = runCatching { context.startActivity(intent) }.isSuccess
                statusText = if (opened) "Membuka kalender" else "Aplikasi kalender tidak tersedia"
                speak(statusText)
            }
            command.contains("buka peta") || command.contains("buka maps") -> {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q="))
                val opened = runCatching { context.startActivity(intent) }.isSuccess
                statusText = if (opened) "Membuka peta" else "Aplikasi peta tidak tersedia"
                speak(statusText)
            }
            command.contains("buka pengaturan") || command.contains("buka setelan") -> {
                val opened = runCatching {
                    context.startActivity(Intent(android.provider.Settings.ACTION_SETTINGS))
                }.isSuccess
                statusText = if (opened) "Membuka pengaturan" else "Pengaturan tidak dapat dibuka"
                speak(statusText)
            }
            command.contains("buka browser") || command.contains("buka internet") -> {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com"))
                val opened = runCatching { context.startActivity(intent) }.isSuccess
                statusText = if (opened) "Membuka browser" else "Browser tidak tersedia"
                speak(statusText)
            }
            command.contains("mode vip") || command.contains("fitur vip") -> {
                statusText = if (vipActive) "Mode VIP aktif" else "Mode VIP belum aktif"
                speak(if (vipActive) "Mode VIP aktif" else "Mode VIP hanya tersedia setelah paket diverifikasi")
            }
            else -> {
                statusText = "Perintah belum dikenali"
                speak("Maaf, perintah belum dikenali. Ucapkan bantuan perintah untuk mendengar daftar perintah.")
            }
        }
    }

    val speechLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val spoken = result.data
            ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()
        if (!spoken.isNullOrBlank()) handleCommand(spoken)
        else statusText = "Suara belum tertangkap, silakan coba lagi"
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "id-ID")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "id-ID")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Silakan ucapkan perintah")
            }
            runCatching { speechLauncher.launch(intent) }
                .onFailure { statusText = "Layanan pengenalan suara tidak tersedia" }
        } else {
            statusText = "Izin mikrofon diperlukan untuk perintah suara"
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = Night) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .background(Brush.verticalGradient(listOf(Color(0xFF10243C), Night)))
                .padding(horizontal = 22.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "M ASISTEN",
                color = Color.White,
                fontSize = 27.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 2.sp
            )
            Text(
                text = "Asisten suara pintar",
                color = SoftText,
                fontSize = 14.sp
            )
            Spacer(modifier = Modifier.height(28.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Panel),
                shape = RoundedCornerShape(22.dp)
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("MODE STANDAR", color = Color.White, fontWeight = FontWeight.Bold)
                        Spacer(modifier = Modifier.weight(1f))
                        Text("GRATIS", color = Cyan, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "Gunakan perintah suara untuk membuka fungsi dasar ponsel.",
                        color = SoftText,
                        fontSize = 13.sp
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Button(
                        onClick = {
                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                                PackageManager.PERMISSION_GRANTED
                            ) {
                                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "id-ID")
                                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "id-ID")
                                    putExtra(RecognizerIntent.EXTRA_PROMPT, "Silakan ucapkan perintah")
                                }
                                runCatching { speechLauncher.launch(intent) }
                                    .onFailure { statusText = "Layanan pengenalan suara tidak tersedia" }
                            } else {
                                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = Blue),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Text("🎙  MULAI BICARA", fontWeight = FontWeight.Bold, modifier = Modifier.padding(vertical = 7.dp))
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF192A40)),
                shape = RoundedCornerShape(22.dp)
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("MODE VIP", color = Color.White, fontWeight = FontWeight.Bold)
                        Spacer(modifier = Modifier.weight(1f))
                        Text(if (vipActive) "AKTIF" else "TERKUNCI", color = if (vipActive) Cyan else Color(0xFFFFC46B), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "Fitur tambahan tersedia setelah pembelian paket VIP diverifikasi.",
                        color = SoftText,
                        fontSize = 13.sp
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = { showVipInfo = !showVipInfo },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF30445F)),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text(if (showVipInfo) "TUTUP INFORMASI" else "INFORMASI VIP")
                    }
                    if (showVipInfo) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            "Mode VIP akan terbuka di aplikasi yang sama setelah status pembayaran diverifikasi. Tidak perlu memasang aplikasi lain.",
                            color = SoftText,
                            fontSize = 12.sp
                        )
                    }
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Panel),
                shape = RoundedCornerShape(20.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("PEMBARUAN APLIKASI", color = Color.White, fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(updateStatus, color = SoftText, fontSize = 12.sp)
                    Spacer(modifier = Modifier.height(10.dp))
                    Button(
                        onClick = {
                            isCheckingUpdate = true
                            updateInfo = null
                            downloadedUpdate = null
                            updateStatus = "Sedang memeriksa versi terbaru..."
                            AppUpdater.check(context) { result ->
                                isCheckingUpdate = false
                                result.fold(
                                    onSuccess = { info ->
                                        updateInfo = info
                                        updateStatus = if (info == null) {
                                            "M Asisten sudah menggunakan versi terbaru."
                                        } else {
                                            "Versi ${info.versionName} tersedia untuk diunduh."
                                        }
                                    },
                                    onFailure = { error ->
                                        updateStatus = error.message ?: "Pemeriksaan pembaruan gagal."
                                    }
                                )
                            }
                        },
                        enabled = !isCheckingUpdate && !isDownloadingUpdate,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = Blue),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text(if (isCheckingUpdate) "MEMERIKSA..." else "PERIKSA PEMBARUAN")
                    }
                    if (updateInfo != null && downloadedUpdate == null) {
                        Button(
                            onClick = {
                                val info = updateInfo ?: return@Button
                                isDownloadingUpdate = true
                                updateStatus = "Mengunduh dan memverifikasi APK..."
                                AppUpdater.download(context, info) { result ->
                                    isDownloadingUpdate = false
                                    result.fold(
                                        onSuccess = { file ->
                                            downloadedUpdate = file
                                            updateStatus = "Unduhan selesai dan checksum cocok. Siap dipasang."
                                        },
                                        onFailure = { error ->
                                            updateStatus = error.message ?: "Unduhan pembaruan gagal."
                                        }
                                    )
                                }
                            },
                            enabled = !isDownloadingUpdate,
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF167C68)),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text(if (isDownloadingUpdate) "MENGUNDUH..." else "UNDUH PEMBARUAN")
                        }
                    }
                    if (downloadedUpdate != null) {
                        Button(
                            onClick = {
                                runCatching { AppUpdater.install(context, downloadedUpdate!!) }
                                    .onFailure { error ->
                                        updateStatus = error.message ?: "Tidak dapat membuka pemasang Android."
                                    }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF167C68)),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text("PASANG PEMBARUAN")
                        }
                        Text(
                            "Android akan meminta izin pemasangan dan konfirmasi sebelum aplikasi diperbarui.",
                            color = SoftText,
                            fontSize = 11.sp
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
            Text("HASIL PERINTAH", color = Cyan, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                recognizedText,
                color = Color.White,
                fontSize = 16.sp,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(statusText, color = SoftText, fontSize = 12.sp, textAlign = TextAlign.Center)
            Spacer(modifier = Modifier.weight(1f))
            Text("Satu aplikasi • Dua mode • M Asisten", color = Color(0xFF8298B1), fontSize = 11.sp)
        }
    }
}
