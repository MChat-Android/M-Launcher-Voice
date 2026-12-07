package com.m.launchervoice

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Canvas
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.messaging.FirebaseMessaging
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import java.util.Locale
import kotlinx.coroutines.delay

private data class AdminTotalAccountRow(
    val uid: String,
    val text: String,
    val hasProblem: Boolean
)

private val Navy = Color(0xFF07111F)
private val Panel = Color(0xFF111F32)
private val Cyan = Color(0xFF35D6E8)
private val Blue = Color(0xFF397BFF)
private val Muted = Color(0xFF9DB2C9)

private const val TEST_INTERSTITIAL_AD_UNIT_ID = "ca-app-pub-3940256099942544/1033173712"

private fun installedVersionLabel(context: android.content.Context): String {
    val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
    val installedCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        packageInfo.longVersionCode
    } else {
        @Suppress("DEPRECATION")
        packageInfo.versionCode.toLong()
    }
    return "V ${packageInfo.versionName.orEmpty()}-$installedCode"
}

// Hak VIP+ yang sudah diverifikasi disimpan agar tetap tersedia tanpa internet.
// Cache terikat ke UID dan tidak boleh melewati masa berlaku membership.
object VipEntitlementCache {
    private const val PREFS = "vip_entitlement_cache"
    private const val KEY_UID = "uid"
    private const val KEY_ACTIVE = "active"
    private const val KEY_ADMIN = "admin"
    private const val KEY_EXPIRES_AT = "expires_at"
    private const val KEY_VERIFIED_AT = "verified_at"
    private const val KEY_VERIFIED_ELAPSED = "verified_elapsed"
    private const val KEY_VERIFIED_BOOT = "verified_boot"
    private const val KEY_REMAINING_VALIDITY = "remaining_validity_ms"
    private const val OFFLINE_GRACE_MS = 30L * 24L * 60L * 60L * 1000L

    private fun currentBootCount(context: android.content.Context): Int {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.N) return -1
        return try {
            android.provider.Settings.Global.getInt(
                context.contentResolver,
                android.provider.Settings.Global.BOOT_COUNT,
                -1
            )
        } catch (_: Exception) {
            -1
        }
    }

    fun save(
        context: android.content.Context,
        uid: String,
        active: Boolean,
        expiresAt: Long = 0L,
        admin: Boolean = false
    ) {
        val prefs = context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
        val previousUid = prefs.getString(KEY_UID, null)
        val previousState = prefs.getString("last_notified_state", null)
        if (previousUid == uid && previousState == "INACTIVE" && active) {
            MAsistenNotifications.post(
                context,
                4201,
                "VIP berhasil diaktifkan",
                "Paket VIP Anda sudah aktif. Selamat menggunakan fitur VIP M Asisten."
            )
        }
        prefs.edit()
            .putString(KEY_UID, uid)
            .putBoolean(KEY_ACTIVE, active)
            .putBoolean(KEY_ADMIN, admin)
            .putLong(KEY_EXPIRES_AT, expiresAt)
            .putLong(KEY_VERIFIED_AT, System.currentTimeMillis())
            .putLong(KEY_VERIFIED_ELAPSED, android.os.SystemClock.elapsedRealtime())
            .putInt(KEY_VERIFIED_BOOT, currentBootCount(context))
            // Simpan sisa masa berlaku saat cache diperbarui setelah verifikasi server.
            // Setelah itu, pemeriksaan offline memakai elapsedRealtime, bukan jam perangkat.
            .putLong(
                KEY_REMAINING_VALIDITY,
                if (expiresAt > 0L) (expiresAt - System.currentTimeMillis()).coerceAtLeast(0L) else 0L
            )
            .putString("last_notified_state", if (active) "ACTIVE" else "INACTIVE")
            .apply()
        if (active && !admin && expiresAt > 0L) {
            VipNotificationScheduler.schedule(context, uid, expiresAt)
        } else {
            VipNotificationScheduler.cancel(context)
        }
    }

    fun clear(context: android.content.Context, uid: String? = null) {
        val prefs = context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
        if (uid == null || prefs.getString(KEY_UID, null) == uid) {
            val wasActive = prefs.getBoolean(KEY_ACTIVE, false)
            prefs.edit().clear().putString("last_notified_state", "INACTIVE").apply()
            VipNotificationScheduler.cancel(context)
            if (wasActive) {
                MAsistenNotifications.post(
                    context,
                    4202,
                    "Masa VIP telah berakhir",
                    "Akses VIP tidak lagi aktif. Anda dapat memeriksa atau memperpanjang paket di M Asisten."
                )
            }
        }
    }

    fun isActive(context: android.content.Context, uid: String): Boolean {
        val prefs = context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
        if (prefs.getString(KEY_UID, null) != uid || !prefs.getBoolean(KEY_ACTIVE, false)) {
            return false
        }
        // Cache offline hanya berlaku pada boot yang sama. Setelah restart,
        // pengguna wajib tersambung ke Firebase untuk verifikasi ulang.
        val bootCount = currentBootCount(context)
        val verifiedBoot = prefs.getInt(KEY_VERIFIED_BOOT, -1)
        val verifiedElapsed = prefs.getLong(KEY_VERIFIED_ELAPSED, 0L)
        val elapsedNow = android.os.SystemClock.elapsedRealtime()
        // Android sebelum API 24 tidak menyediakan BOOT_COUNT yang dapat dibaca.
        // Pada perangkat tersebut, elapsedRealtime tetap dipakai untuk mendeteksi
        // restart karena nilainya kembali ke awal setelah perangkat dinyalakan ulang.
        if (verifiedElapsed <= 0L || elapsedNow < verifiedElapsed ||
            (bootCount >= 0 && verifiedBoot >= 0 && bootCount != verifiedBoot)) {
            return false
        }

        val elapsedSinceVerification = elapsedNow - verifiedElapsed
        val verifiedAt = prefs.getLong(KEY_VERIFIED_AT, 0L)
        val expiresAt = prefs.getLong(KEY_EXPIRES_AT, 0L)
        val remainingValidity = prefs.getLong(KEY_REMAINING_VALIDITY, -1L)
        val membershipStillValid = expiresAt <= 0L ||
            (remainingValidity > 0L && elapsedSinceVerification < remainingValidity)
        return verifiedAt > 0L &&
            elapsedSinceVerification <= OFFLINE_GRACE_MS &&
            membershipStillValid
    }

    fun isAdmin(context: android.content.Context, uid: String): Boolean {
        val prefs = context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
        return prefs.getString(KEY_UID, null) == uid &&
            prefs.getBoolean(KEY_ADMIN, false) && isActive(context, uid)
    }

    fun expiry(context: android.content.Context, uid: String): Long {
        val prefs = context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
        return if (prefs.getString(KEY_UID, null) == uid) prefs.getLong(KEY_EXPIRES_AT, 0L) else 0L
    }
}

object MAsistenNotifications {
    const val UPDATE_CHANNEL = "m_asisten_updates"
    const val ADMIN_ALERT_CHANNEL = "m_asisten_admin_alerts"
    const val SERVICE_CHANNEL = "m_asisten_service"

    fun createChannels(context: android.content.Context) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        manager.createNotificationChannel(
            android.app.NotificationChannel(
                UPDATE_CHANNEL,
                "Pemberitahuan M Asisten",
                android.app.NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Informasi paket VIP, pembayaran, dan pengingat masa berlaku"
            }
        )
        manager.createNotificationChannel(
            android.app.NotificationChannel(
                ADMIN_ALERT_CHANNEL,
                "Peringatan Admin M Asisten",
                android.app.NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Peringatan transaksi baru yang menunggu dan ketidaksesuaian sistem"
                enableVibration(true)
                setSound(
                    android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION),
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
            }
        )
        manager.createNotificationChannel(
            android.app.NotificationChannel(
                SERVICE_CHANNEL,
                "Layanan widget M Asisten",
                android.app.NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Status layanan widget mikrofon yang sedang berjalan"
                setShowBadge(false)
            }
        )
    }

    fun post(context: android.content.Context, id: Int, title: String, body: String) {
        postOnChannel(context, id, title, body, UPDATE_CHANNEL)
    }

    fun postAdminAlert(context: android.content.Context, id: Int, title: String, body: String) {
        postOnChannel(context, id, title, body, ADMIN_ALERT_CHANNEL)
    }

    private fun postOnChannel(
        context: android.content.Context,
        id: Int,
        title: String,
        body: String,
        channelId: String
    ) {
        createChannels(context)
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val openApp = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingFlags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or
            if (android.os.Build.VERSION.SDK_INT >= 23) android.app.PendingIntent.FLAG_IMMUTABLE else 0
        val pending = android.app.PendingIntent.getActivity(context, id, openApp, pendingFlags)
        val notification = android.app.Notification.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(android.app.Notification.BigTextStyle().bigText(body))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        manager.notify(id, notification)
    }
}

object VipNotificationScheduler {
    private const val PREFS = "vip_entitlement_cache"
    private const val KEY_UID = "uid"
    private const val KEY_EXPIRES_AT = "expires_at"
    private const val DAY_MS = 24L * 60L * 60L * 1000L
    private val requestCodes = intArrayOf(4100, 4101, 4102)

    fun schedule(context: android.content.Context, uid: String, expiresAt: Long) {
        cancel(context)
        if (expiresAt <= System.currentTimeMillis()) return
        val alarms = context.getSystemService(android.content.Context.ALARM_SERVICE) as android.app.AlarmManager
        val moments = longArrayOf(expiresAt - 3L * DAY_MS, expiresAt - DAY_MS, expiresAt)
        val titles = arrayOf("VIP akan berakhir", "VIP berakhir besok", "Masa VIP berakhir")
        val messages = arrayOf(
            "Masa VIP Anda tersisa sekitar 3 hari.",
            "Masa VIP Anda akan berakhir dalam sekitar 24 jam.",
            "Masa VIP Anda telah mencapai tanggal berakhir. Periksa status paket di M Asisten."
        )
        for (i in moments.indices) {
            if (moments[i] <= System.currentTimeMillis()) continue
            val alarmIntent = Intent(context, VipNotificationReceiver::class.java).apply {
                action = "com.m.launchervoice.VIP_EXPIRY_$i"
                putExtra("uid", uid)
                putExtra("expiresAt", expiresAt)
                putExtra("title", titles[i])
                putExtra("message", messages[i])
            }
            val flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                if (android.os.Build.VERSION.SDK_INT >= 23) android.app.PendingIntent.FLAG_IMMUTABLE else 0
            val pending = android.app.PendingIntent.getBroadcast(context, requestCodes[i], alarmIntent, flags)
            alarms.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, moments[i], pending)
        }
    }

    fun cancel(context: android.content.Context) {
        val alarms = context.getSystemService(android.content.Context.ALARM_SERVICE) as android.app.AlarmManager
        for (i in requestCodes.indices) {
            val alarmIntent = Intent(context, VipNotificationReceiver::class.java).apply {
                action = "com.m.launchervoice.VIP_EXPIRY_$i"
            }
            val flags = android.app.PendingIntent.FLAG_NO_CREATE or
                if (android.os.Build.VERSION.SDK_INT >= 23) android.app.PendingIntent.FLAG_IMMUTABLE else 0
            val pending = android.app.PendingIntent.getBroadcast(context, requestCodes[i], alarmIntent, flags)
            if (pending != null) {
                alarms.cancel(pending)
                pending.cancel()
            }
        }
    }

    fun restoreAfterBoot(context: android.content.Context) {
        val prefs = context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
        val uid = prefs.getString(KEY_UID, null) ?: return
        if (!prefs.getBoolean("active", false)) return
        val expiresAt = prefs.getLong(KEY_EXPIRES_AT, 0L)
        if (expiresAt > System.currentTimeMillis()) schedule(context, uid, expiresAt)
    }
}

class VipNotificationReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: android.content.Context, intent: Intent) {
        val uid = intent.getStringExtra("uid") ?: return
        val expiresAt = intent.getLongExtra("expiresAt", 0L)
        val prefs = context.getSharedPreferences("vip_entitlement_cache", android.content.Context.MODE_PRIVATE)
        if (prefs.getString("uid", null) != uid ||
            !prefs.getBoolean("active", false) ||
            prefs.getLong("expires_at", 0L) != expiresAt
        ) return
        val title = intent.getStringExtra("title") ?: "Informasi VIP"
        val message = intent.getStringExtra("message") ?: "Periksa status VIP Anda di M Asisten."
        val notificationId = when {
            title.contains("akan berakhir") -> 4103
            title.contains("besok") -> 4104
            else -> 4105
        }
        MAsistenNotifications.post(context, notificationId, title, message)
    }
}

class VipNotificationBootReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: android.content.Context, intent: Intent) {
        if (intent.action == android.content.Intent.ACTION_BOOT_COMPLETED) {
            VipNotificationScheduler.restoreAfterBoot(context)
        }
    }
}

class MAsistenAdminMessagingService : com.google.firebase.messaging.FirebaseMessagingService() {
    private fun signOutPending(): Boolean =
        getSharedPreferences("m_asisten_admin_push", android.content.Context.MODE_PRIVATE)
            .getBoolean("signout_pending", false)

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        if (signOutPending()) return
        val user = FirebaseAuth.getInstance().currentUser ?: return
        user.getIdToken(true).addOnSuccessListener { result ->
            if (result.claims["admin"] == true &&
                user.email.equals("m.suara.pintar@gmail.com", ignoreCase = true) &&
                FirebaseAuth.getInstance().currentUser?.uid == user.uid &&
                !signOutPending()
            ) {
                saveAdminToken(user.uid, token)
            }
        }
    }

    override fun onMessageReceived(message: com.google.firebase.messaging.RemoteMessage) {
        super.onMessageReceived(message)
        if (signOutPending()) return
        val user = FirebaseAuth.getInstance().currentUser ?: return
        user.getIdToken(true).addOnSuccessListener { result ->
            if (result.claims["admin"] != true ||
                !user.email.equals("m.suara.pintar@gmail.com", ignoreCase = true) ||
                FirebaseAuth.getInstance().currentUser?.uid != user.uid ||
                signOutPending()
            ) return@addOnSuccessListener

            val visibilityPrefs = getSharedPreferences("m_asisten_admin_push", android.content.Context.MODE_PRIVATE)
            val sameProcess = visibilityPrefs.getInt("process_pid", -1) == android.os.Process.myPid()
            val appInForeground = sameProcess && visibilityPrefs.getBoolean("app_in_foreground", false)
            val adminPanelOpen = sameProcess && visibilityPrefs.getBoolean("admin_panel_open", false)
            // Admin tidak boleh diganggu ketika sedang memakai aplikasi atau panel admin terbuka.
            if (appInForeground || adminPanelOpen) return@addOnSuccessListener

            val title = message.data["title"] ?: "M Asisten • Admin"
            val body = message.data["body"] ?: "Ada aktivitas baru di M Asisten."
            val type = message.data["type"].orEmpty()
            val eventId = message.data["eventId"].orEmpty()
            val notificationId = if (eventId.isNotBlank()) {
                (eventId.hashCode() and 0x7fffffff).coerceAtLeast(1)
            } else {
                (System.currentTimeMillis() % Int.MAX_VALUE).toInt()
            }
            if (type == "VIP_PAYMENT_PENDING" || type == "ADMIN_SYSTEM_DANGER") {
                MAsistenNotifications.postAdminAlert(this, notificationId, title, body)
            } else {
                MAsistenNotifications.post(this, notificationId, title, body)
            }
        }
    }

}

private fun saveAdminToken(uid: String, token: String) {
    val data = hashMapOf<String, Any>(
        "uid" to uid,
        "token" to token,
        "platform" to "android",
        "updatedAt" to FieldValue.serverTimestamp()
    )
    FirebaseFirestore.getInstance()
        .collection("admin_devices")
        .document(uid)
        .set(data, SetOptions.merge())
}

class MainActivity : ComponentActivity() {
    private var vipExpiryLogoutInProgress = false
    private val vipExpiryHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val vipExpiryCheck = object : Runnable {
        override fun run() {
            val user = FirebaseAuth.getInstance().currentUser
            if (user != null && !isAdminAccount) {
                val expiresAt = VipEntitlementCache.expiry(this@MainActivity, user.uid)
                // Logout otomatis hanya berlaku untuk sesi yang sudah terverifikasi
                // sedang memakai VIP. Saat aplikasi baru dibuka, status masih BELUM AKTIF
                // sampai Firestore selesai diperiksa; akun VIP kedaluwarsa harus masuk
                // sebagai Standar, bukan langsung dikeluarkan oleh cache lama.
                val vipSessionVerified = vipMembershipStatus.startsWith("VIP+ AKTIF")
                if (vipSessionVerified && expiresAt > 0L &&
                    System.currentTimeMillis() >= expiresAt
                ) {
                    vipExpiryLogoutInProgress = true
                    VipEntitlementCache.clear(this@MainActivity, user.uid)
                    signOutAccount()
                    return
                }
            }
            vipExpiryHandler.postDelayed(this, 15_000L)
        }
    }

    override fun onResume() {
        super.onResume()
        permissionRefresh++
        if (isAuthenticated) showPermissionCenter = shouldShowPermissionCenter()
        MAsistenInAppUpdater.resumeCompletedDownload(this)
        MAsistenInAppUpdater.installPending(this, requestPermission = false)
        vipExpiryHandler.removeCallbacks(vipExpiryCheck)
        vipExpiryCheck.run()
    }

    override fun onDestroy() {
        vipExpiryHandler.removeCallbacks(vipExpiryCheck)
        super.onDestroy()
    }

    private var message by mutableStateOf("Silakan masuk untuk melanjutkan.")
    private var isAuthenticated by mutableStateOf(false)
    private var showPermissionCenter by mutableStateOf(false)
    private var permissionRefresh by mutableStateOf(0)
    private var isGoogleSignInLoading by mutableStateOf(false)
    private var googleAccountName by mutableStateOf("")
    private var googleAccountEmail by mutableStateOf("")
    private var vipMembershipStatus by mutableStateOf("BELUM AKTIF")
    private var vipMembershipPlan by mutableStateOf("")
    private var isAdminAccount by mutableStateOf(false)
    private var interstitialAd: InterstitialAd? = null
    private var isAdLoading = false
    private var standardActivationPending = false
    private var standardWidgetStarter: (() -> Unit)? = null

    private val voiceMessageReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            when (intent?.action) {
                FloatingVoiceService.ACTION_WIDGET_ACTIVE -> {
                    // Tutup halaman utama hanya setelah overlay benar-benar berhasil tampil.
                    moveTaskToBack(true)
                }
                "com.m.launchervoice.VOICE_MESSAGE" -> {
                    message = intent.getStringExtra("message").orEmpty().ifBlank { message }
                }
            }
        }
    }

    private val googleSignInLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            try {
                val account = GoogleSignIn.getSignedInAccountFromIntent(result.data).getResult(ApiException::class.java)
                val token = account.idToken
                if (token.isNullOrBlank()) {
                    isGoogleSignInLoading = false
                    message = "Token Google tidak tersedia. Periksa konfigurasi OAuth Firebase."
                } else {
                    FirebaseAuth.getInstance().signInWithCredential(GoogleAuthProvider.getCredential(token, null))
                        .addOnSuccessListener { authResult ->
                            val user = authResult.user
                            if (user == null) {
                                isGoogleSignInLoading = false
                                message = "Login Google gagal membaca akun."
                            } else {
                                isAuthenticated = true
                                showPermissionCenter = shouldShowPermissionCenter()
                                isGoogleSignInLoading = false
                                refreshAdminClaim(user)
                                googleAccountName = user.displayName ?: account.displayName ?: "Pengguna M Asisten"
                                googleAccountEmail = user.email ?: account.email.orEmpty()
                                val memberRef = FirebaseFirestore.getInstance().collection("vip_members").document(user.uid)
                                memberRef.get()
                                    .addOnSuccessListener { existing ->
                                        val profileData = hashMapOf<String, Any>(
                                            "uid" to user.uid, "email" to googleAccountEmail,
                                            "displayName" to googleAccountName, "provider" to "google",
                                            "lastLoginAt" to FieldValue.serverTimestamp(),
                                            "updatedAt" to FieldValue.serverTimestamp()
                                        )
                                        if (existing.exists()) {
                                            memberRef.update(profileData as Map<String, Any>)
                                                .addOnSuccessListener {
                                                    message = "Akun Google berhasil terhubung."
                                                    loadVipMembership(user.uid)
                                                }
                                                .addOnFailureListener { err -> message = "Pembaruan akun gagal: " + err.localizedMessage }
                                        } else {
                                            // Status keanggotaan hanya boleh ditetapkan oleh server.
                                            // Dokumen awal hanya berisi profil Google yang diizinkan Firestore Rules.
                                            memberRef.set(profileData)
                                                .addOnSuccessListener {
                                                    message = "Akun Google berhasil terhubung."
                                                    loadVipMembership(user.uid)
                                                }
                                                .addOnFailureListener { err -> message = "Pembuatan profil VIP gagal: " + err.localizedMessage }
                                        }
                                    }
                                    .addOnFailureListener { err -> message = "Sinkronisasi VIP gagal: " + err.localizedMessage }
                            }
                        }
                        .addOnFailureListener { err ->
                            isGoogleSignInLoading = false
                            message = "Login Firebase gagal: " + err.localizedMessage
                        }
                }
            } catch (err: ApiException) {
                isGoogleSignInLoading = false
                message = "Login Google gagal (kode " + err.statusCode + ")."
            } catch (err: Exception) {
                isGoogleSignInLoading = false
                message = "Gagal memproses akun Google: " + err.localizedMessage
            }
        } else {
            isGoogleSignInLoading = false
            message = "Login Google dibatalkan."
        }
    }

    private fun startGoogleSignIn() {
        if (isGoogleSignInLoading) return
        val id = resources.getIdentifier("default_web_client_id", "string", packageName)
        if (id == 0) {
            isGoogleSignInLoading = false
            message = "OAuth Google belum dikonfigurasi di Firebase."
            return
        }
        val options = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail().requestIdToken(getString(id)).build()
        isGoogleSignInLoading = true
        try {
            googleSignInLauncher.launch(GoogleSignIn.getClient(this, options).signInIntent)
        } catch (err: Exception) {
            isGoogleSignInLoading = false
            message = "Tidak dapat membuka login Google: " + err.localizedMessage
        }
    }

    private fun refreshAdminClaim(user: com.google.firebase.auth.FirebaseUser) {
        user.getIdToken(true)
            .addOnSuccessListener { token ->
                isAdminAccount = token.claims["admin"] == true && user.email.equals("m.suara.pintar@gmail.com", ignoreCase = true)
                if (isAdminAccount) {
                    VipEntitlementCache.save(this, user.uid, true, 0L, true)
                    vipMembershipStatus = "VIP+ AKTIF • ADMIN"
                    ensureAdminPushPermission(user)
                }
            }
            .addOnFailureListener { isAdminAccount = false }
    }

    private fun ensureAdminPushPermission(user: com.google.firebase.auth.FirebaseUser) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            if (shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                message = "Izinkan notifikasi agar pemberitahuan admin M Asisten dapat diterima."
            }
            adminNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            registerAdminPushToken(user)
        }
    }

    private fun registerAdminPushToken(user: com.google.firebase.auth.FirebaseUser) {
        FirebaseMessaging.getInstance().token
            .addOnSuccessListener { token ->
                user.getIdToken(true).addOnSuccessListener { result ->
                    if (result.claims["admin"] == true && user.email.equals("m.suara.pintar@gmail.com", ignoreCase = true) && FirebaseAuth.getInstance().currentUser?.uid == user.uid) {
                        getSharedPreferences("m_asisten_admin_push", MODE_PRIVATE)
                            .edit().putBoolean("signout_pending", false).apply()
                        saveAdminToken(user.uid, token)
                    }
                }
            }
    }

    private fun loadVipMembership(uid: String) {
        val user = FirebaseAuth.getInstance().currentUser
        if (user == null || user.uid != uid) {
            vipMembershipStatus = "BELUM AKTIF"
            isAdminAccount = false
            return
        }

        user.getIdToken(true)
            .addOnSuccessListener { token ->
                val admin = token.claims["admin"] == true && user.email.equals("m.suara.pintar@gmail.com", ignoreCase = true)
                isAdminAccount = admin
                if (admin) {
                    // Hak VIP+ admin berasal dari Custom Claims, tidak dari dokumen pembayaran.
                    VipEntitlementCache.save(this, uid, true, 0L, true)
                    vipMembershipStatus = "VIP+ AKTIF • ADMIN"
                } else {
                    loadRegularVipMembership(uid)
                }
            }
            .addOnFailureListener {
                isAdminAccount = false
                loadRegularVipMembership(uid)
            }
    }

    private fun loadRegularVipMembership(uid: String) {
        FirebaseFirestore.getInstance().collection("vip_members").document(uid)
            .get(com.google.firebase.firestore.Source.SERVER)
            .addOnSuccessListener { snap ->
                val status = snap.getString("membershipStatus") ?: "FREE"
                val isTestEntitlement = snap.getBoolean("testMode") == true
                val expiresAt = snap.getTimestamp("expiresAt")?.toDate()?.time ?: 0L
                val now = System.currentTimeMillis()
                // VIP yang sudah kedaluwarsa tidak boleh mengeluarkan pengguna
                // setiap kali login. Logout otomatis ditangani oleh pemeriksaan masa
                // berlaku saat sesi VIP masih berjalan; login berikutnya menjadi Standar.
                val expired = !isTestEntitlement && status == "ACTIVE" &&
                    expiresAt > 0L && expiresAt <= now
                val active = !isTestEntitlement && status == "ACTIVE" &&
                    (expiresAt == 0L || expiresAt > now)
                if (expired || !active) {
                    VipEntitlementCache.clear(this, uid)
                } else {
                    VipEntitlementCache.save(this, uid, true, expiresAt, false)
                }
                vipMembershipPlan = if (active) snap.getString("membershipPlan").orEmpty() else ""
                vipMembershipStatus = if (active) "VIP+ AKTIF" else "PAKET STANDAR"
            }
            .addOnFailureListener {
                val cached = VipEntitlementCache.isActive(this, uid)
                vipMembershipStatus = if (cached) "VIP+ AKTIF • OFFLINE" else "PAKET STANDAR"
            }
    }

    private fun shouldShowPermissionCenter(): Boolean {
        val prefs = getSharedPreferences("m_asisten_permission_state", MODE_PRIVATE)
        val firstReview = !prefs.getBoolean("initial_review_completed", false)
        val runtimePermissions = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= 33) runtimePermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        val runtimeMissing = runtimePermissions.any {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        val overlayMissing = !Settings.canDrawOverlays(this)
        val settingsMissing = Build.VERSION.SDK_INT >= 23 && !Settings.System.canWrite(this)
        return firstReview || runtimeMissing || overlayMissing || settingsMissing
    }

    private val onboardingPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            permissionRefresh++
        }

    private val permissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { grants ->
            if (grants[Manifest.permission.RECORD_AUDIO] == false ||
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            ) {
                message = "Izin mikrofon diperlukan untuk menjalankan widget Standar maupun VIP."
            } else {
                continueSetup()
            }
        }

    private val adminNotificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val user = FirebaseAuth.getInstance().currentUser
            if (granted && user != null && isAdminAccount) {
                registerAdminPushToken(user)
            }
        }

    private val overlayLauncher =
        registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) {
            if (Settings.canDrawOverlays(this)) {
                startFloatingService()
            } else {
                message = "Izin tampil di atas aplikasi belum diberikan"
            }
        }

    override fun onStart() {
        super.onStart()
        getSharedPreferences("m_asisten_admin_push", MODE_PRIVATE)
            .edit().putBoolean("app_in_foreground", true).apply()
        val filter = android.content.IntentFilter().apply {
            addAction("com.m.launchervoice.VOICE_MESSAGE")
            addAction(FloatingVoiceService.ACTION_WIDGET_ACTIVE)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(
                voiceMessageReceiver,
                filter,
                android.content.Context.RECEIVER_NOT_EXPORTED
            )
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(voiceMessageReceiver, filter)
        }
        message = getSharedPreferences("m_voice_status", MODE_PRIVATE)
            .getString("latest_message", message) ?: message
    }

    override fun onStop() {
        getSharedPreferences("m_asisten_admin_push", MODE_PRIVATE)
            .edit().putBoolean("app_in_foreground", false).apply()
        try {
            unregisterReceiver(voiceMessageReceiver)
        } catch (_: Exception) {}
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        getSharedPreferences("m_asisten_admin_push", MODE_PRIVATE)
            .edit()
            .putInt("process_pid", android.os.Process.myPid())
            .putBoolean("app_in_foreground", false)
            .putBoolean("admin_panel_open", false)
            .apply()
        MAsistenNotifications.createChannels(this)
        MobileAds.initialize(this) {
            runOnUiThread { loadStandardInterstitial() }
        }

        FirebaseAuth.getInstance().currentUser?.let { user ->
            isAuthenticated = true
            showPermissionCenter = shouldShowPermissionCenter()
            googleAccountName = user.displayName ?: "Pengguna M Asisten"
            googleAccountEmail = user.email.orEmpty()
            refreshAdminClaim(user)
            loadVipMembership(user.uid)
        }

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Cyan,
                    background = Navy,
                    surface = Panel,
                    onPrimary = Navy,
                    onBackground = Color.White,
                    onSurface = Color.White
                )
            ) {
                if (isAuthenticated && FirebaseAuth.getInstance().currentUser != null) {
                    if (showPermissionCenter) {
                        val permissionSnapshot = permissionRefresh
                        val runtimePermissions = listOf(
                            Manifest.permission.RECORD_AUDIO,
                            Manifest.permission.CAMERA,
                            Manifest.permission.READ_CONTACTS,
                            Manifest.permission.ACCESS_COARSE_LOCATION,
                            Manifest.permission.ACCESS_FINE_LOCATION
                        ) + if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
                        val permissionRows = listOf(
                            Triple("Mikrofon", checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED, "Diperlukan untuk perintah suara"),
                            Triple("Kamera", checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED, "Untuk fitur yang menggunakan kamera"),
                            Triple("Kontak", checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED, "Untuk mencari dan membuka kontak"),
                            Triple("Lokasi", checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED, "Untuk mengetahui posisi perangkat saat diminta melalui suara"),
                            Triple("Notifikasi", Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED, "Untuk pemberitahuan M Asisten"),
                            Triple("Tampil di atas aplikasi lain", Settings.canDrawOverlays(this), "Diperlukan untuk widget mengambang"),
                            Triple("Ubah pengaturan sistem", Build.VERSION.SDK_INT < 23 || Settings.System.canWrite(this), "Untuk fungsi pengaturan perangkat yang tersedia pada paket VIP")
                        )
                        Column(
                            modifier = Modifier.fillMaxSize().background(Navy).verticalScroll(rememberScrollState()).padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text("PUSAT PERIZINAN", color = Cyan, fontSize = 21.sp, fontWeight = FontWeight.ExtraBold)
                            Text("Halo, $googleAccountName. Periksa izin M Asisten setelah login. Izin yang belum diberikan dapat diaktifkan satu per satu.", color = Color.White, fontSize = 13.sp)
                            permissionRows.forEach { item ->
                                Card(
                                    modifier = Modifier.fillMaxWidth(),
                                    colors = CardDefaults.cardColors(containerColor = Panel),
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(item.first, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                            Text(item.third, color = Muted, fontSize = 10.sp)
                                            Text(if (item.second) "SUDAH AKTIF" else "BELUM AKTIF", color = if (item.second) Cyan else Color(0xFFFFC46B), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                        }
                                        if (!item.second) {
                                            TextButton(onClick = {
                                                when (item.first) {
                                                    "Tampil di atas aplikasi lain" -> {
                                                        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                                                        startActivity(intent)
                                                    }
                                                    "Ubah pengaturan sistem" -> {
                                                        if (Build.VERSION.SDK_INT >= 23) {
                                                            val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))
                                                            startActivity(intent)
                                                        }
                                                    }
                                                    else -> {
                                                        val permission = when (item.first) {
                                                            "Mikrofon" -> Manifest.permission.RECORD_AUDIO
                                                            "Kamera" -> Manifest.permission.CAMERA
                                                            "Kontak" -> Manifest.permission.READ_CONTACTS
                                                            "Lokasi" -> Manifest.permission.ACCESS_FINE_LOCATION
                                                            else -> Manifest.permission.POST_NOTIFICATIONS
                                                        }
                                                        onboardingPermissionLauncher.launch(arrayOf(permission))
                                                    }
                                                }
                                            }) { Text("AKTIFKAN", color = Cyan, fontSize = 10.sp) }
                                        }
                                    }
                                }
                            }
                            Button(
                                onClick = {
                                    val missing = runtimePermissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
                                    if (missing.isNotEmpty()) onboardingPermissionLauncher.launch(missing.toTypedArray())
                                    else {
                                        val nextMissing = permissionRows.firstOrNull { !it.second }
                                        when (nextMissing?.first) {
                                            "Tampil di atas aplikasi lain" -> startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                                            "Ubah pengaturan sistem" -> if (Build.VERSION.SDK_INT >= 23) startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")))
                                            else -> showPermissionCenter = false
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Navy)
                            ) { Text("AKTIFKAN IZIN YANG BELUM DIBERIKAN", fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                            OutlinedButton(
                                onClick = {
                                    getSharedPreferences("m_asisten_permission_state", MODE_PRIVATE)
                                        .edit().putBoolean("initial_review_completed", true).apply()
                                    showPermissionCenter = false
                                },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = Cyan)
                            ) { Text("LANJUT KE M ASISTEN") }
                            Text("Pusat perizinan tampil saat pertama kali digunakan. Jika izin ditolak atau dicabut, halaman ini akan muncul kembali saat M Asisten dibuka.", color = Muted, fontSize = 10.sp)
                        }
                    } else {
                        MLauncherHome(
                            message = message,
                            onActivate = { beginSetup() },
                            googleAccountName = googleAccountName,
                            googleAccountEmail = googleAccountEmail,
                            vipMembershipStatus = vipMembershipStatus,
                            vipMembershipPlan = vipMembershipPlan,
                            isAdminAccount = isAdminAccount,
                            onGoogleSignIn = { startGoogleSignIn() },
                            onLogout = { signOutAccount() }
                        )
                    }
                } else {
                    MAsistenLoginScreen(
                        message = message,
                        isLoading = isGoogleSignInLoading,
                        onGoogleSignIn = { startGoogleSignIn() }
                    )
                }
            }
        }
    }

    private fun loadStandardInterstitial() {
        if (isAdLoading || interstitialAd != null || isFinishing) return
        isAdLoading = true
        InterstitialAd.load(
            this,
            TEST_INTERSTITIAL_AD_UNIT_ID,
            AdRequest.Builder().build(),
            object : InterstitialAdLoadCallback() {
                override fun onAdLoaded(ad: InterstitialAd) {
                    isAdLoading = false
                    interstitialAd = ad
                    if (standardActivationPending) showLoadedStandardInterstitial()
                }

                override fun onAdFailedToLoad(error: LoadAdError) {
                    isAdLoading = false
                    interstitialAd = null
                    if (standardActivationPending) completeStandardActivation()
                }
            }
        )
    }

    private fun showStandardAdThen(activateWidget: () -> Unit) {
        if (standardActivationPending) return
        standardActivationPending = true
        standardWidgetStarter = activateWidget
        message = "Menyiapkan iklan sebelum widget diaktifkan..."
        if (interstitialAd != null) {
            showLoadedStandardInterstitial()
        } else if (!isAdLoading) {
            loadStandardInterstitial()
        }
    }

    private fun showLoadedStandardInterstitial() {
        val ad = interstitialAd
        if (ad == null) {
            if (!isAdLoading) loadStandardInterstitial()
            return
        }
        interstitialAd = null
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdDismissedFullScreenContent() {
                completeStandardActivation()
                loadStandardInterstitial()
            }

            override fun onAdFailedToShowFullScreenContent(error: AdError) {
                completeStandardActivation()
                loadStandardInterstitial()
            }
        }
        try {
            ad.show(this)
        } catch (_: Exception) {
            completeStandardActivation()
            loadStandardInterstitial()
        }
    }

    private fun completeStandardActivation() {
        if (!standardActivationPending) return
        standardActivationPending = false
        val startWidget = standardWidgetStarter
        standardWidgetStarter = null
        startWidget?.invoke()
    }

    private fun startWidgetService(mode: String) {
        try {
            val intent = Intent(this, FloatingVoiceService::class.java)
                .putExtra(FloatingVoiceService.EXTRA_MODE, mode)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            message = if (mode == FloatingVoiceService.MODE_VIP) {
                "Memverifikasi keanggotaan VIP dan menyiapkan widget..."
            } else {
                "Widget Standar aktif. Ketuk lalu ucapkan perintah untuk aplikasi bawaan."
            }
        } catch (e: Exception) {
            message = "Tidak dapat mengaktifkan widget: ${e.message}"
        }
    }

    private fun signOutAccount() {
        val currentUser = FirebaseAuth.getInstance().currentUser
        val pushPrefs = getSharedPreferences("m_asisten_admin_push", MODE_PRIVATE)
        val finishLogout = {
            stopService(Intent(this, FloatingVoiceService::class.java))
            isAuthenticated = false
            showPermissionCenter = true
            isGoogleSignInLoading = false
            FirebaseAuth.getInstance().signOut()
            val webClientId = resources.getIdentifier("default_web_client_id", "string", packageName)
            val optionsBuilder = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN).requestEmail()
            if (webClientId != 0) optionsBuilder.requestIdToken(getString(webClientId))
            GoogleSignIn.getClient(this, optionsBuilder.build()).signOut()
            googleAccountName = ""
            googleAccountEmail = ""
            vipMembershipStatus = "BELUM AKTIF"
            vipMembershipPlan = ""
            isAdminAccount = false
            message = if (vipExpiryLogoutInProgress) {
                vipExpiryLogoutInProgress = false
                "Masa aktif VIP telah berakhir. Silakan login kembali."
            } else {
                "Akun berhasil keluar. Silakan masuk dengan akun lain."
            }
        }

        if (currentUser != null && isAdminAccount) {
            pushPrefs.edit().putBoolean("signout_pending", true).apply()
            FirebaseFirestore.getInstance().collection("admin_devices")
                .document(currentUser.uid).delete()
                .addOnSuccessListener {
                    FirebaseMessaging.getInstance().deleteToken()
                        .addOnCompleteListener { finishLogout() }
                }
                .addOnFailureListener {
                    pushPrefs.edit().putBoolean("signout_pending", false).apply()
                    message = "Pendaftaran notifikasi admin gagal dihapus. Akun belum dikeluarkan. Periksa koneksi lalu coba lagi."
                }
        } else {
            finishLogout()
        }
    }

    private fun beginSetup() {
        // Kedua paket memakai mikrofon setelah widget diketuk.
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)

        if (Build.VERSION.SDK_INT >= 33) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val missing = permissions.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            continueSetup()
        }
    }

    private fun continueSetup() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            message = "Izinkan akses mikrofon untuk mengaktifkan widget."
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            message = "Izinkan M Asisten tampil di atas aplikasi lain"
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayLauncher.launch(intent)
        } else {
            startFloatingService()
        }
    }

    private fun startFloatingService() {
        // Pengguna Standar tidak perlu menunggu token Google atau pembacaan
        // Firestore VIP. Hak VIP tetap diverifikasi ulang oleh service sebelum
        // mode VIP benar-benar diaktifkan.
        val verifiedVip = isAdminAccount || vipMembershipStatus.startsWith("VIP")

        if (!verifiedVip) {
            showStandardAdThen {
                startWidgetService(FloatingVoiceService.MODE_STANDARD)
            }
            return
        }

        startWidgetService(FloatingVoiceService.MODE_VIP)
    }

}

private fun mAsistenUiText(id: String, english: Boolean): String {
    if (!english) return id
    return mapOf(
        "Asisten suara pintar Anda" to "Your smart voice assistant",
        "Selamat Datang" to "Welcome",
        "Masuk dengan akun Google untuk melanjutkan ke beranda M Asisten." to "Sign in with your Google account to continue to the M Asisten home screen.",
        "Menghubungkan akun..." to "Connecting account...",
        "Masuk dengan Google" to "Continue with Google",
        "Dengan masuk, Anda dapat menggunakan paket Standar dan mengelola keanggotaan VIP." to "Sign in to use the Standard plan and manage your VIP membership.",
        "Ketentuan Layanan  •  Kebijakan Privasi" to "Terms of Service  •  Privacy Policy",
        "DIBUAT DI INDONESIA" to "MADE IN INDONESIA",
        "Semua jadi lebih mudah." to "Everything made easier.",
        "Kendalikan ponselmu cukup dengan suara." to "Control your phone with just your voice.",
        "MULAI GUNAKAN ASISTEN" to "START USING ASSISTANT",
        "🎙   AKTIFKAN WIDGET" to "🎙   ACTIVATE WIDGET",
        "TINGKATKAN KE VIP" to "UPGRADE TO VIP",
        "Buka semua aplikasi dengan perintah suara" to "Open all apps with voice commands",
        "VIP Permanen Rp75.000" to "Permanent VIP Rp75,000",
        "LIHAT PAKET VIP" to "VIEW VIP PLANS",
        "PAKET APLIKASI STANDAR" to "STANDARD APP PACKAGE",
        "Perintah suara untuk fitur dan aplikasi bawaan ponsel:" to "Voice commands for built-in phone features and apps:",
        "Telepon dan kontak" to "Phone and contacts",
        "Pesan dan SMS" to "Messages and SMS",
        "Kamera dan perekam video" to "Camera and video recorder",
        "Galeri dan foto" to "Gallery and photos",
        "Peramban internet" to "Internet browser",
        "Peta dan navigasi" to "Maps and navigation",
        "Kalender dan alarm" to "Calendar and alarms",
        "Senter dan lampu kilat" to "Flashlight and torch",
        "Paket Standar berfokus pada aplikasi bawaan dan kendali dasar ponsel." to "The Standard plan focuses on built-in apps and basic phone controls.",
        "PAKET APLIKASI VIP" to "VIP APP PACKAGE",
        "Dapat membuka semua aplikasi terpasang yang memiliki ikon aplikasi dan dapat dijalankan Android." to "Can open installed apps that have an app icon and can be launched by Android.",
        "Contoh aplikasi:" to "Example apps:",
        "WhatsApp, Instagram, Facebook, YouTube, Chrome, Google Maps, Gmail, TikTok, Telegram, Spotify, dan aplikasi lain yang tersedia di ponsel." to "WhatsApp, Instagram, Facebook, YouTube, Chrome, Google Maps, Gmail, TikTok, Telegram, Spotify, and other apps available on your phone.",
        "KEBIJAKAN & PRIVASI" to "POLICY & PRIVACY",
        "PANEL ADMIN VIP" to "VIP ADMIN PANEL",
        "QRIS STATIS" to "STATIC QRIS",
        "Nama merchant" to "Merchant name",
        "Pindai QRIS dan masukkan nominal tepat Rp75.000." to "Scan the QRIS code and enter exactly Rp75,000.",
        "Nama pengirim" to "Sender name",
        "Setelah mengirim konfirmasi di aplikasi, kirim tangkapan layar atau PDF bukti pembayaran ke m.suara.pintar@gmail.com." to "Keep your QRIS payment receipt. Direct attachments are not yet supported in the app, so email a screenshot or PDF of the transaction receipt to the official admin address m.suara.pintar@gmail.com after submitting your payment confirmation in the app.",
        "Setelah bukti pembayaran QRIS dikirim ke email resmi dan konfirmasi pembayaran diajukan di aplikasi, admin akan memeriksa riwayat transaksi merchant. Jika pembayaran dinyatakan valid, VIP akan diaktifkan paling lambat 1 x 24 jam setelah pemeriksaan admin. Jika belum aktif setelah batas waktu tersebut, hubungi m.suara.pintar@gmail.com." to "After emailing your QRIS receipt to the official address and submitting the payment confirmation in the app, the admin will review the merchant transaction history. If the payment is confirmed valid, VIP will be activated within a maximum of 24 hours after admin review. If it is not active after that period, contact m.suara.pintar@gmail.com.",
        "Catatan (opsional)" to "Note (optional)",
        "KIRIM KONFIRMASI PEMBAYARAN" to "SUBMIT PAYMENT CONFIRMATION",
        "PEMBAYARAN QRIS" to "QRIS PAYMENT",
        "Cocokkan pembayaran QRIS M Digi Studio dengan riwayat transaksi merchant secara manual sebelum verifikasi." to "Manually match the M Digi Studio QRIS payment with the merchant transaction history before approval.",
        "SIMULASI MASA AKTIF VIP" to "VIP MEMBERSHIP PERIOD SIMULATION",
        "Uji masa aktif VIP Permanen secara lokal. Tidak membuat transaksi, tidak mengubah Firestore, dan tidak mengaktifkan akun." to "Test the permanent VIP duration locally. This does not create a transaction, change Firestore, or activate an account.",
        "UJI VIP PERMANEN" to "TEST PERMANENT VIP",
        "VERIFIKASI" to "APPROVE",
        "TOLAK" to "REJECT",
        "SIMULASI AKTIFKAN VIP 7 HARI (BUKAN PEMBAYARAN)" to "SIMULATE 7-DAY VIP ACTIVATION (NOT A PAYMENT)",
        "STATUS KEANGGOTAAN" to "MEMBERSHIP STATUS",
        "G   LANJUTKAN DENGAN GOOGLE" to "G   CONTINUE WITH GOOGLE",
        "KELUAR AKUN" to "SIGN OUT",
        "Kendali Wi-Fi dan Bluetooth" to "Wi-Fi and Bluetooth controls",
        "Kendali hotspot dan tethering" to "Hotspot and tethering controls",
        "Pengaturan volume suara" to "Volume controls",
        "Pengaturan kecerahan layar" to "Screen brightness controls",
        "Membuka Pengaturan ponsel" to "Open phone Settings",
        "KEUNTUNGAN VIP" to "VIP BENEFITS",
        "PILIHAN PAKET" to "PLAN OPTIONS",
        "PEMBAYARAN QRIS" to "QRIS PAYMENT",
        "Nama merchant" to "Merchant name",
        "Nama merchant" to "QRIS recipient: M Digi Studio",
        "Pindai QRIS dan masukkan nominal tepat Rp75.000." to "Scan the QRIS code and enter exactly Rp75,000.",
        "BUKTI PEMBAYARAN" to "PAYMENT PROOF",
        "Setelah mengirim konfirmasi di aplikasi, kirim tangkapan layar atau PDF bukti pembayaran ke m.suara.pintar@gmail.com." to "Keep your QRIS payment receipt. Direct attachments are not yet supported in the app, so email a screenshot or PDF of the transaction receipt to the official admin address m.suara.pintar@gmail.com after submitting your payment confirmation in the app.",
        "INFORMASI AKTIVASI VIP" to "VIP ACTIVATION INFORMATION",
        "Setelah bukti pembayaran QRIS dikirim ke email resmi dan konfirmasi pembayaran diajukan di aplikasi, admin akan memeriksa riwayat transaksi merchant. Jika pembayaran dinyatakan valid, VIP akan diaktifkan paling lambat 1 x 24 jam setelah pemeriksaan admin. Jika belum aktif setelah batas waktu tersebut, hubungi m.suara.pintar@gmail.com." to "After emailing your QRIS receipt to the official address and submitting the payment confirmation in the app, the admin will review the merchant transaction history. If the payment is confirmed valid, VIP will be activated within a maximum of 24 hours after admin review. If it is not active after that period, contact m.suara.pintar@gmail.com.",
        "Nama pengirim" to "Sender name",
        "Setelah mengirim konfirmasi di aplikasi, kirim tangkapan layar atau PDF bukti pembayaran ke m.suara.pintar@gmail.com." to "Keep your QRIS payment receipt. Direct attachments are not yet supported in the app, so email a screenshot or PDF of the transaction receipt to the official admin address m.suara.pintar@gmail.com after submitting your payment confirmation in the app.",
        "Setelah bukti pembayaran QRIS dikirim ke email resmi dan konfirmasi pembayaran diajukan di aplikasi, admin akan memeriksa riwayat transaksi merchant. Jika pembayaran dinyatakan valid, VIP akan diaktifkan paling lambat 1 x 24 jam setelah pemeriksaan admin. Jika belum aktif setelah batas waktu tersebut, hubungi m.suara.pintar@gmail.com." to "After emailing your QRIS receipt to the official address and submitting the payment confirmation in the app, the admin will review the merchant transaction history. If the payment is confirmed valid, VIP will be activated within a maximum of 24 hours after admin review. If it is not active after that period, contact m.suara.pintar@gmail.com.",
        "Catatan (opsional)" to "Note (optional)",
        "KIRIM KONFIRMASI PEMBAYARAN" to "SUBMIT PAYMENT CONFIRMATION",
        "TUTUP" to "CLOSE",
        "KEBIJAKAN PRIVASI M ASISTEN" to "M ASISTEN PRIVACY POLICY",
        "Ketuk setiap bagian untuk membaca penjelasan lengkap mengenai data, izin, akun, dan layanan yang digunakan M Asisten." to "Tap each section to read details about the data, permissions, accounts, and services used by M Asisten"
    )[id] ?: id
}

@Composable
private fun MAsistenLoginScreen(
    message: String,
    isLoading: Boolean,
    onGoogleSignIn: () -> Unit
) {
    val isEnglish = Locale.getDefault().language.equals("en", ignoreCase = true)
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFF030914), Color(0xFF0A1B30), Color(0xFF07111F))
                )
            ),
        contentAlignment = Alignment.Center
    ) {
        val compact = maxHeight < 650.dp
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 480.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 28.dp, vertical = if (compact) 20.dp else 36.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Image(
                painter = painterResource(id = R.drawable.launcher_home),
                contentDescription = "Logo M Asisten",
                modifier = Modifier.size(if (compact) 132.dp else 164.dp).clip(CircleShape),
                contentScale = ContentScale.Fit
            )
            Spacer(Modifier.height(22.dp))
            Text(mAsistenUiText("M Asisten", isEnglish), color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.ExtraBold)
            Spacer(Modifier.height(8.dp))
            Text(mAsistenUiText("Asisten suara pintar Anda", isEnglish), color = Color(0xFF9DB2C9), fontSize = 15.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(34.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = Color(0xE6111F32),
                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0x5535D6E8))
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(mAsistenUiText("Selamat Datang", isEnglish), color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Masuk dengan akun Google untuk melanjutkan ke beranda M Asisten.",
                        color = Color(0xFFB7C7D9),
                        fontSize = 14.sp,
                        textAlign = TextAlign.Center,
                        lineHeight = 21.sp
                    )
                    Spacer(Modifier.height(24.dp))
                    Button(
                        onClick = onGoogleSignIn,
                        enabled = !isLoading,
                        modifier = Modifier.fillMaxWidth().height(54.dp),
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.White,
                            contentColor = Color(0xFF172337),
                            disabledContainerColor = Color(0xFFD9E0E8),
                            disabledContentColor = Color(0xFF526174)
                        )
                    ) {
                        if (isLoading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(21.dp),
                                strokeWidth = 2.dp,
                                color = Color(0xFF397BFF)
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(mAsistenUiText("Menghubungkan akun...", isEnglish))
                        } else {
                            Box(
                                modifier = Modifier.size(25.dp).clip(CircleShape).background(Color(0xFFF1F4F8)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(mAsistenUiText("G", isEnglish), color = Color(0xFF4285F4), fontSize = 18.sp, fontWeight = FontWeight.Black)
                            }
                            Spacer(Modifier.width(12.dp))
                            Text(mAsistenUiText("Masuk dengan Google", isEnglish), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    if (message.isNotBlank() && message != "Silakan masuk untuk melanjutkan.") {
                        Spacer(Modifier.height(16.dp))
                        Text(message, color = Color(0xFFFFD28A), fontSize = 12.sp, textAlign = TextAlign.Center)
                    }
                }
            }
            Spacer(Modifier.height(22.dp))
            Text(
                "Dengan masuk, Anda dapat menggunakan paket Standar dan mengelola keanggotaan VIP.",
                color = Color(0xFF8298B1),
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
                lineHeight = 18.sp
            )
            Spacer(Modifier.height(12.dp))
            Text(
                "Ketentuan Layanan  •  Kebijakan Privasi",
                color = Color(0xFF35D6E8),
                fontSize = 12.sp,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun MLauncherHome(
    message: String,
    onActivate: () -> Unit,
    googleAccountName: String,
    googleAccountEmail: String,
    vipMembershipStatus: String,
    vipMembershipPlan: String,
    isAdminAccount: Boolean,
    onGoogleSignIn: () -> Unit,
    onLogout: () -> Unit
) {
    val isEnglish = Locale.getDefault().language.equals("en", ignoreCase = true)
    var showVipPlus by remember { mutableStateOf(false) }
    var showVipBenefits by remember { mutableStateOf(false) }
    var showVipPaymentDetails by remember { mutableStateOf(false) }
    var selectedVipPlan by remember { mutableStateOf("VIP+ Permanen") }
    var payerName by remember { mutableStateOf("") }
    var transferReference by remember { mutableStateOf("") }
    var paymentSubmitting by remember { mutableStateOf(false) }
    var paymentSubmitMessage by remember { mutableStateOf("") }
    var paymentHistory by remember { mutableStateOf(listOf<String>()) }
    var historyLoading by remember { mutableStateOf(false) }
    var adminItems by remember { mutableStateOf(listOf<Pair<String, String>>()) }
    var adminBusy by remember { mutableStateOf(false) }
    var adminMessage by remember { mutableStateOf("") }
    var showAdminPanel by remember { mutableStateOf(false) }
    var adminDashboardLoading by remember { mutableStateOf(false) }
    var adminUnreadCount by remember { mutableStateOf(0) }
    var adminUnreadEventKeys by remember { mutableStateOf(setOf<String>()) }
    var adminActiveCount by remember { mutableStateOf(0) }
    var adminTotalCount by remember { mutableStateOf(0) }
    var adminPendingCount by remember { mutableStateOf(0) }
    var adminVerifiedCount by remember { mutableStateOf(0) }
    var adminStandardCount by remember { mutableStateOf(0) }
    var adminIntegrityStatus by remember { mutableStateOf("BAHAYA") }
    var adminVipRows by remember { mutableStateOf(listOf<String>()) }
    var adminTotalAccountRows by remember { mutableStateOf(listOf<AdminTotalAccountRow>()) }
    var adminProblemAccountUids by remember { mutableStateOf(setOf<String>()) }
    var accountUidPendingDeletion by remember { mutableStateOf<String?>(null) }
    var accountDeletionBusy by remember { mutableStateOf(false) }
    var accountDeletionMessage by remember { mutableStateOf("") }
    var adminActiveVipRows by remember { mutableStateOf(listOf<String>()) }
    var adminVerifiedVipRows by remember { mutableStateOf(listOf<String>()) }
    var adminActiveMismatchNames by remember { mutableStateOf(setOf<String>()) }
    var adminVerifiedMismatchNames by remember { mutableStateOf(setOf<String>()) }
    var adminStandardRows by remember { mutableStateOf(listOf<String>()) }
    var adminPaymentRows by remember { mutableStateOf(listOf<String>()) }
    var adminAuditEvents by remember { mutableStateOf(listOf<String>()) }
    var expandedPrivacySection by remember { mutableStateOf<String?>(null) }
    val isVipPlus = vipMembershipStatus.startsWith("VIP")
    val isPermanentVip = isVipPlus && vipMembershipPlan.contains("permanen", ignoreCase = true)
    val notificationContext = LocalContext.current
    DisposableEffect(notificationContext, showAdminPanel) {
        notificationContext.getSharedPreferences("m_asisten_admin_push", android.content.Context.MODE_PRIVATE)
            .edit()
            .putBoolean("admin_panel_open", showAdminPanel)
            .apply()
        onDispose { }
    }

    // Pantau perubahan status VIP dan pembayaran akun ini selama beranda terbuka.
    DisposableEffect(googleAccountEmail) {
        val currentUser = FirebaseAuth.getInstance().currentUser
        if (currentUser == null) {
            onDispose { }
        } else {
            val uid = currentUser.uid
            var firstPaymentSnapshot = true
            val db = FirebaseFirestore.getInstance()
            val memberListener = db.collection("vip_members").document(uid)
                .addSnapshotListener { snapshot, error ->
                    if (error == null && snapshot != null && !snapshot.metadata.isFromCache) {
                        val expiresAt = snapshot.getTimestamp("expiresAt")?.toDate()?.time ?: 0L
                        val active = snapshot.getString("membershipStatus") == "ACTIVE" &&
                            snapshot.getBoolean("testMode") != true &&
                            (expiresAt == 0L || expiresAt > System.currentTimeMillis())
                        if (active) {
                            VipEntitlementCache.save(notificationContext, uid, true, expiresAt, false)
                        } else {
                            VipEntitlementCache.clear(notificationContext, uid)
                        }
                    }
                }
            val paymentListener = db.collection("vip_payment_requests")
                .whereEqualTo("uid", uid)
                .limit(30)
                .addSnapshotListener { snapshot, error ->
                    if (error == null && snapshot != null) {
                        if (firstPaymentSnapshot) {
                            firstPaymentSnapshot = false
                        } else {
                            snapshot.documentChanges.forEach { change ->
                                if (change.type == com.google.firebase.firestore.DocumentChange.Type.MODIFIED) {
                                    val status = change.document.getString("status").orEmpty()
                                    val plan = change.document.getString("plan").orEmpty().replace("VIP+", "VIP")
                                    when (status) {
                                        "VERIFIED" -> MAsistenNotifications.post(
                                            notificationContext, 4401,
                                            "Pembayaran terverifikasi",
                                            "Pembayaran $plan telah diverifikasi. Periksa status paket VIP Anda."
                                        )
                                        "REJECTED" -> MAsistenNotifications.post(
                                            notificationContext, 4402,
                                            "Konfirmasi pembayaran ditolak",
                                            "Konfirmasi $plan ditolak. Buka riwayat transaksi untuk melihat status terbaru."
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            onDispose {
                memberListener.remove()
                paymentListener.remove()
            }
        }
    }

    // Pantau perubahan administrasi hanya selama sesi admin aktif.
    // Snapshot pertama menjadi baseline dan tidak memunculkan notifikasi palsu.
    DisposableEffect(isAdminAccount) {
        if (!isAdminAccount) {
            onDispose { }
        } else {
            val db = FirebaseFirestore.getInstance()
            val accountDirectoryRegistration = db.collection("admin_account_directory")
                .addSnapshotListener { snapshot, error ->
                    if (error == null && snapshot != null) {
                        adminTotalCount = snapshot.size()
                        adminTotalAccountRows = snapshot.documents.map { document ->
                            val email = document.getString("email").orEmpty().ifBlank { document.id }
                            val displayName = document.getString("displayName").orEmpty()
                            val disabled = document.getBoolean("disabled") == true
                            val membershipStatus = document.getString("membershipStatus") ?: "STANDARD"
                            val plan = document.getString("membershipPlan") ?: "Standard"
                            val expiry = document.getTimestamp("expiresAt")?.toDate()?.let {
                                java.text.SimpleDateFormat("dd MMM yyyy, HH:mm", java.util.Locale("id", "ID")).format(it)
                            } ?: "Tidak ada batas"
                            val identity = if (displayName.isBlank() || displayName == email) email else "$displayName • $email"
                            val status = if (disabled) "NONAKTIF" else membershipStatus
                            AdminTotalAccountRow(document.id, "$identity • $status • $plan • Berakhir: $expiry", document.id in adminProblemAccountUids)
                        }.sortedBy { it.text.lowercase(Locale.ROOT) }
                    }
                }
            var firstMemberSnapshot = true
            var firstPaymentSnapshot = true
            var latestMemberDocuments: List<com.google.firebase.firestore.DocumentSnapshot>? = null
            var latestVerifiedPaymentOwners: Map<String, String>? = null
            var latestVerifiedPaymentEmails: Map<String, String>? = null
            fun updateIntegrityStatus() {
                val members = latestMemberDocuments
                val verifiedPayments = latestVerifiedPaymentOwners
                val verifiedPaymentEmails = latestVerifiedPaymentEmails
                if (members == null || verifiedPayments == null || verifiedPaymentEmails == null) {
                    adminIntegrityStatus = "BAHAYA"
                    return
                }
                val nowForAudit = System.currentTimeMillis()
                val activeForAudit = members.filter { document ->
                    val expiry = document.getTimestamp("expiresAt")?.toDate()?.time ?: 0L
                    document.getString("membershipStatus") == "ACTIVE" &&
                        document.getBoolean("testMode") != true &&
                        (expiry == 0L || expiry > nowForAudit)
                }
                val requestIdsByUid = verifiedPayments.entries
                    .filter { it.value.isNotBlank() }
                    .groupBy({ it.value }, { it.key })
                val matchedVerifiedMembers = activeForAudit.filter { member ->
                    val requestId = member.getString("verifiedPaymentRequestId").orEmpty()
                    requestId.isNotBlank() && verifiedPayments[requestId] == member.id
                }
                val matchedVerifiedUids = matchedVerifiedMembers.map { it.id }.toSet()
                val nameFor: (com.google.firebase.firestore.DocumentSnapshot) -> String = { member ->
                    member.getString("email").orEmpty().ifBlank { member.id }
                }
                val activeMismatchUids = activeForAudit
                    .filter { it.id !in matchedVerifiedUids }
                    .map { it.id }.toSet()
                val verifiedMismatchUids = verifiedUids.filter { uid ->
                    val member = memberByUid[uid]
                    member == null || member !in activeForAudit ||
                        member.getString("verifiedPaymentRequestId").orEmpty() !in requestIdsByUid[uid].orEmpty()
                }.toSet()
                val problemUids = activeMismatchUids + verifiedMismatchUids
                adminProblemAccountUids = problemUids
                adminTotalAccountRows = members.map { document ->
                    val email = document.getString("email").orEmpty().ifBlank { document.id }
                    val rawStatus = document.getString("membershipStatus") ?: "FREE"
                    val expiresAt = document.getTimestamp("expiresAt")?.toDate()?.time ?: 0L
                    val test = document.getBoolean("testMode") == true
                    val status = if (rawStatus == "ACTIVE" && (test || (expiresAt > 0L && expiresAt <= nowForAudit)))
                        "EXPIRED / INACTIVE" else rawStatus
                    val plan = document.getString("membershipPlan") ?: "Standard"
                    val expiry = document.getTimestamp("expiresAt")?.toDate()?.let { formatterForAudit.format(it) } ?: "Tidak ada batas"
                    AdminTotalAccountRow(document.id, "$email • $status • $plan • Berakhir: $expiry", document.id in problemUids)
                }.sortedBy { it.text.lowercase(Locale.ROOT) }
                adminActiveMismatchNames = activeForAudit
                    .filter { it.id !in matchedVerifiedUids }
                    .map { nameFor(it) }.toSet()
                val verifiedUids = requestIdsByUid.keys
                val memberByUid = members.associateBy { it.id }
                adminVerifiedMismatchNames = verifiedUids
                    .filter { uid ->
                        val member = memberByUid[uid]
                        member == null ||
                            member !in activeForAudit ||
                            member.getString("verifiedPaymentRequestId").orEmpty() !in requestIdsByUid[uid].orEmpty()
                    }
                    .map { uid -> memberByUid[uid]?.let { nameFor(it) } ?: verifiedPaymentEmails[uid].orEmpty().ifBlank { uid } }
                    .toSet()
                val formatterForAudit = java.text.SimpleDateFormat("dd MMM yyyy, HH:mm", java.util.Locale("id", "ID"))
                adminVerifiedVipRows = verifiedUids.map { uid ->
                    val member = memberByUid[uid]
                    val displayName = member?.let { nameFor(it) } ?: verifiedPaymentEmails[uid].orEmpty().ifBlank { uid }
                    val plan = member?.getString("membershipPlan") ?: "VIP"
                    val expiry = member?.getTimestamp("expiresAt")?.toDate()?.let { formatterForAudit.format(it) } ?: "Tidak ditemukan di VIP aktif"
                    "$displayName • TERVERIFIKASI • $plan • Berakhir: $expiry"
                }.sorted()
                adminVerifiedCount = matchedVerifiedUids.size
                // Dua akun VIP manual admin menjadi pengecualian jumlah.
                // Selain dua akun tersebut, setiap VIP aktif wajib cocok dengan pembayaran VERIFIED.
                val expectedVerifiedCount = activeForAudit.size - 2
                adminIntegrityStatus = if (
                    expectedVerifiedCount >= 0 &&
                    matchedVerifiedUids.size == expectedVerifiedCount
                ) "AMAN" else "BAHAYA"

            }
            val memberRegistration = db.collection("vip_members")
                .addSnapshotListener { snapshot, error ->
                    if (error != null || snapshot == null) {
                        adminIntegrityStatus = "BAHAYA"
                    } else {
                        latestMemberDocuments = snapshot.documents
                        updateIntegrityStatus()
                    }
                    if (error == null && snapshot != null) {
                        // Sinkronkan daftar dan angka secara langsung setiap ada akun
                        // baru, perubahan status VIP, atau perubahan masa berlaku.
                        val now = System.currentTimeMillis()
                        val formatter = java.text.SimpleDateFormat("dd MMM yyyy, HH:mm", java.util.Locale("id", "ID"))
                        val validActiveDocuments = snapshot.documents.filter { document ->
                            val status = document.getString("membershipStatus") == "ACTIVE"
                            val isTestEntitlement = document.getBoolean("testMode") == true
                            val expiresAt = document.getTimestamp("expiresAt")?.toDate()?.time ?: 0L
                            status && !isTestEntitlement && (expiresAt == 0L || expiresAt > now)
                        }
                        adminActiveVipRows = validActiveDocuments.map { document ->
                            val email = document.getString("email").orEmpty().ifBlank { document.id }
                            val plan = document.getString("membershipPlan") ?: "VIP"
                            val expiry = document.getTimestamp("expiresAt")?.toDate()?.let { formatter.format(it) } ?: "Permanen"
                            "$email • ACTIVE • $plan • Berakhir: $expiry"
                        }

                        val activeUids = validActiveDocuments.map { it.id }.toSet()
                        val standardDocuments = snapshot.documents.filter { it.id !in activeUids }
                        adminStandardCount = standardDocuments.size
                        adminStandardRows = standardDocuments.map { document ->
                            val email = document.getString("email").orEmpty().ifBlank { document.id }
                            val rawStatus = document.getString("membershipStatus") ?: "STANDARD"
                            "$email • PENGGUNA STANDAR • $rawStatus"
                        }
                        adminVipRows = snapshot.documents.map { document ->
                            val email = document.getString("email").orEmpty().ifBlank { document.id }
                            val rawStatus = document.getString("membershipStatus") ?: "FREE"
                            val expiresAt = document.getTimestamp("expiresAt")?.toDate()?.time ?: 0L
                            val isTestEntitlement = document.getBoolean("testMode") == true
                            val status = if (rawStatus == "ACTIVE" &&
                                (isTestEntitlement || (expiresAt > 0L && expiresAt <= now))
                            ) "EXPIRED / INACTIVE" else rawStatus
                            val plan = document.getString("membershipPlan") ?: "Standard"
                            val expiry = document.getTimestamp("expiresAt")?.toDate()?.let { formatter.format(it) } ?: "Tidak ada batas"
                            "$email • $status • $plan • Berakhir: $expiry"
                        }
                        adminTotalAccountRows = snapshot.documents.map { document ->
                            val email = document.getString("email").orEmpty().ifBlank { document.id }
                            val rawStatus = document.getString("membershipStatus") ?: "FREE"
                            val expiresAt = document.getTimestamp("expiresAt")?.toDate()?.time ?: 0L
                            val test = document.getBoolean("testMode") == true
                            val status = if (rawStatus == "ACTIVE" && (test || (expiresAt > 0L && expiresAt <= now)))
                                "EXPIRED / INACTIVE" else rawStatus
                            val plan = document.getString("membershipPlan") ?: "Standard"
                            val expiry = document.getTimestamp("expiresAt")?.toDate()?.let { formatter.format(it) } ?: "Tidak ada batas"
                            AdminTotalAccountRow(document.id, "$email • $status • $plan • Berakhir: $expiry", document.id in adminProblemAccountUids)
                        }.sortedBy { it.text.lowercase(Locale.ROOT) }
                        adminActiveCount = validActiveDocuments.size

                        if (firstMemberSnapshot) {
                            firstMemberSnapshot = false
                        } else if (snapshot.documentChanges.isNotEmpty()) {
                            val events = snapshot.documentChanges.map { change ->
                                val email = change.document.getString("email").orEmpty()
                                val label = if (email.isBlank()) change.document.id else email
                                "Data keanggotaan berubah • $label • ${change.type.name}"
                            }
                            adminAuditEvents = (events + adminAuditEvents).take(30)
                            // Satu aktivitas pembayaran dapat mengubah dokumen VIP dan
                            // dokumen permintaannya. Gunakan ID permintaan sebagai kunci
                            // bersama agar perubahan yang sama hanya dihitung sekali.
                            val eventKeys = snapshot.documentChanges.map { change ->
                                val requestId = change.document.getString("verifiedPaymentRequestId").orEmpty()
                                if (requestId.isNotBlank()) "payment:$requestId"
                                else "member:${change.document.id}:${change.type.name}"
                            }.toSet()
                            adminUnreadEventKeys = adminUnreadEventKeys + eventKeys
                            adminUnreadCount = adminUnreadEventKeys.size
                        }
                    }
                }
            val verifiedIntegrityRegistration = db.collection("vip_payment_requests")
                .whereEqualTo("status", "VERIFIED")
                .addSnapshotListener { snapshot, error ->
                    if (error != null || snapshot == null) {
                        adminIntegrityStatus = "BAHAYA"
                    } else {
                        latestVerifiedPaymentOwners = snapshot.documents.associate { document ->
                            document.id to document.getString("uid").orEmpty()
                        }
                        latestVerifiedPaymentEmails = snapshot.documents
                            .filter { it.getString("uid").orEmpty().isNotBlank() }
                            .associate { document -> document.getString("uid").orEmpty() to document.getString("email").orEmpty() }
                        updateIntegrityStatus()
                    }
                }
            val paymentRegistration = db.collection("vip_payment_requests")
                .orderBy("createdAt", com.google.firebase.firestore.Query.Direction.DESCENDING)
                .limit(50)
                .addSnapshotListener { snapshot, error ->
                    if (error == null && snapshot != null) {
                        if (firstPaymentSnapshot) {
                            firstPaymentSnapshot = false
                        } else if (snapshot.documentChanges.isNotEmpty()) {
                            val events = snapshot.documentChanges.map { change ->
                                val email = change.document.getString("email").orEmpty()
                                val status = change.document.getString("status").orEmpty()
                                "Administrasi pembayaran berubah • ${email.ifBlank { change.document.id }} • $status"
                            }
                            adminAuditEvents = (events + adminAuditEvents).take(30)
                            val eventKeys = snapshot.documentChanges.map { change ->
                                "payment:${change.document.id}"
                            }.toSet()
                            adminUnreadEventKeys = adminUnreadEventKeys + eventKeys
                            adminUnreadCount = adminUnreadEventKeys.size
                        }
                    }
                }
            // Angka MENUNGGU mengikuti seluruh permintaan yang masih perlu diperiksa,
            // termasuk permintaan baru dan perubahan status verifikasi/penolakan.
            var previousPendingCount: Int? = null
            val pendingPaymentRegistration = db.collection("vip_payment_requests")
                .whereEqualTo("status", "PENDING_REVIEW")
                .addSnapshotListener { snapshot, error ->
                    if (error == null && snapshot != null) {
                        val newCount = snapshot.size()
                        val oldCount = previousPendingCount
                        adminPendingCount = newCount
                        if (oldCount == null || newCount != oldCount) {
                            // Perubahan hanya memperbarui angka dashboard.
                            // Notifikasi latar belakang dikirim oleh FCM, bukan dari layar ini.
                            previousPendingCount = newCount
                        }
                    }
                }
            onDispose {
                accountDirectoryRegistration.remove()
                memberRegistration.remove()
                verifiedIntegrityRegistration.remove()
                paymentRegistration.remove()
                pendingPaymentRegistration.remove()
            }
        }
    }

    val refreshAdminDashboard: () -> Unit = {
        adminDashboardLoading = true
        val db = FirebaseFirestore.getInstance()
        db.collection("vip_members").get()
            .addOnSuccessListener { snapshot ->
                val now = System.currentTimeMillis()
                val formatter = java.text.SimpleDateFormat("dd MMM yyyy, HH:mm", java.util.Locale("id", "ID"))
                val validActiveDocuments = snapshot.documents.filter { document ->
                    val status = document.getString("membershipStatus") == "ACTIVE"
                    val isTestEntitlement = document.getBoolean("testMode") == true
                    val expiresAt = document.getTimestamp("expiresAt")?.toDate()?.time ?: 0L
                    status && !isTestEntitlement && (expiresAt == 0L || expiresAt > now)
                }
                adminActiveVipRows = validActiveDocuments.map { document ->
                    val email = document.getString("email").orEmpty().ifBlank { document.id }
                    val plan = document.getString("membershipPlan") ?: "VIP"
                    val expiry = document.getTimestamp("expiresAt")?.toDate()?.let { formatter.format(it) } ?: "Permanen"
                    "$email • ACTIVE • $plan • Berakhir: $expiry"
                }
                // Daftar TERVERIFIKASI dan jumlah cocok diperbarui oleh
                // listener pembayaran VERIFIED agar UID dan ID permintaan selalu dicocokkan.
                val activeUids = validActiveDocuments.map { it.id }.toSet()
                val standardDocuments = snapshot.documents.filter { it.id !in activeUids }
                adminStandardCount = standardDocuments.size
                adminStandardRows = standardDocuments.map { document ->
                    val email = document.getString("email").orEmpty().ifBlank { document.id }
                    val rawStatus = document.getString("membershipStatus") ?: "STANDARD"
                    "$email • PENGGUNA STANDAR • $rawStatus"
                }
                adminVipRows = snapshot.documents.map { document ->
                    val email = document.getString("email").orEmpty().ifBlank { document.id }
                    val rawStatus = document.getString("membershipStatus") ?: "FREE"
                    val expiresAt = document.getTimestamp("expiresAt")?.toDate()?.time ?: 0L
                    val isTestEntitlement = document.getBoolean("testMode") == true
                    val status = if (rawStatus == "ACTIVE" &&
                        (isTestEntitlement || (expiresAt > 0L && expiresAt <= now))
                    ) "EXPIRED / INACTIVE" else rawStatus
                    val plan = document.getString("membershipPlan") ?: "Standard"
                    val expiry = document.getTimestamp("expiresAt")?.toDate()?.let { formatter.format(it) } ?: "Tidak ada batas"
                    "$email • $status • $plan • Berakhir: $expiry"
                }
                adminTotalAccountRows = snapshot.documents.map { document ->
                    val email = document.getString("email").orEmpty().ifBlank { document.id }
                    val rawStatus = document.getString("membershipStatus") ?: "FREE"
                    val expiresAt = document.getTimestamp("expiresAt")?.toDate()?.time ?: 0L
                    val test = document.getBoolean("testMode") == true
                    val status = if (rawStatus == "ACTIVE" && (test || (expiresAt > 0L && expiresAt <= now)))
                        "EXPIRED / INACTIVE" else rawStatus
                    val plan = document.getString("membershipPlan") ?: "Standard"
                    val expiry = document.getTimestamp("expiresAt")?.toDate()?.let { formatter.format(it) } ?: "Tidak ada batas"
                    AdminTotalAccountRow(document.id, "$email • $status • $plan • Berakhir: $expiry", document.id in adminProblemAccountUids)
                }.sortedBy { it.text.lowercase(Locale.ROOT) }
                adminActiveCount = validActiveDocuments.size
                db.collection("vip_members").count()
                    .get(com.google.firebase.firestore.AggregateSource.SERVER)
                db.collection("vip_payment_requests")
                    .whereEqualTo("status", "PENDING_REVIEW").count()
                    .get(com.google.firebase.firestore.AggregateSource.SERVER)
                    .addOnSuccessListener { adminPendingCount = it.count.toInt() }
                db.collection("vip_payment_requests")
                    .orderBy("createdAt", com.google.firebase.firestore.Query.Direction.DESCENDING)
                    .limit(100).get()
                    .addOnSuccessListener { payments ->
                        adminPaymentRows = payments.documents.map { document ->
                            val email = document.getString("email").orEmpty()
                            val plan = document.getString("plan").orEmpty()
                            val amount = document.getLong("amountIdr") ?: 0L
                            val status = document.getString("status") ?: "?"
                            val date = document.getTimestamp("createdAt")?.toDate()?.let { formatter.format(it) } ?: "Waktu tidak tersedia"
                            "${email.ifBlank { document.id }} • $plan • Rp$amount • $status • $date"
                        }
                        adminDashboardLoading = false
                    }
                    .addOnFailureListener { error ->
                        adminDashboardLoading = false
                        adminMessage = "Gagal memuat riwayat pembayaran: ${error.localizedMessage}"
                    }
            }
            .addOnFailureListener { error ->
                adminDashboardLoading = false
                adminMessage = "Gagal memuat data keanggotaan: ${error.localizedMessage}"
            }
    }
    // Fondasi visual VIP: hitam obsidian, emas hangat, dan panel berlapis.
    // Warna premium hanya diterapkan ketika keanggotaan VIP terverifikasi.
    val updateContext = LocalContext.current
    val premiumGold = Color(0xFFFFD36A)
    val premiumBorder = Color(0xFFC69A45)
    val premiumPanel = Color(0xFF17130D)
    val premiumPanelRaised = Color(0xFF211A10)
    val premiumText = Color(0xFFFFF2D2)
    val premiumMuted = Color(0xFFC7B58E)
    // Bayangan tipografi memberi kedalaman 3D tanpa mengubah warna judul.
    val vipTitleStyle = androidx.compose.ui.text.TextStyle(
        shadow = androidx.compose.ui.graphics.Shadow(
            color = Color(0xFF000000),
            blurRadius = 5f,
            offset = androidx.compose.ui.geometry.Offset(2f, 3f)
        )
    )
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(
                if (isVipPlus) {
                    Brush.verticalGradient(
                         listOf(
                             Color(0xFF050403),
                             Color(0xFF100D08),
                             Color(0xFF1B150B),
                             Color(0xFF080705)
                         )
                     )
                } else {
                    Brush.verticalGradient(listOf(Navy, Panel, Navy))
                }
            ),
        contentAlignment = Alignment.TopCenter
    ) {
        val compactWidth = maxWidth < 360.dp
        val pageHorizontalPadding = if (compactWidth) 14.dp else 22.dp
        val pageVerticalPadding = if (maxHeight < 650.dp) 16.dp else 28.dp
        val heroImageSize = (maxWidth * 0.46f).coerceIn(128.dp, 176.dp)
        val contentWidth = maxWidth.coerceAtMost(600.dp)

        // Wallpaper khusus VIP; mode Standard tetap menggunakan latar bawaan.
        if (isVipPlus) {
            Image(
                painter = painterResource(id = R.drawable.vip_wallpaper),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color.Black.copy(alpha = 0.58f),
                                Color.Black.copy(alpha = 0.42f),
                                Color.Black.copy(alpha = 0.62f)
                            )
                        )
                    )
            )
        }

        Column(
            modifier = Modifier
                .width(contentWidth)
                .fillMaxHeight()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = pageHorizontalPadding, vertical = pageVerticalPadding),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 30.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isAdminAccount) {
                    Box(contentAlignment = Alignment.TopEnd) {
                        OutlinedButton(
                            onClick = {
                                showAdminPanel = true
                                adminUnreadEventKeys = emptySet()
                                adminUnreadCount = 0
                                refreshAdminDashboard()
                            },
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 5.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, premiumGold),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = premiumGold,
                                contentColor = Color(0xFF241A08)
                            )
                        ) {
                            Text("ADMIN", fontSize = 10.sp, fontWeight = FontWeight.ExtraBold)
                        }
                        if (adminUnreadCount > 0) {
                            Box(
                                modifier = Modifier
                                    .offset(x = 4.dp, y = (-4).dp)
                                    .size(18.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFFE53935)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(if (adminUnreadCount > 99) "99+" else adminUnreadCount.toString(), color = Color.White, fontSize = 8.sp, fontWeight = FontWeight.Black)
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))

            Box(
                modifier = Modifier.size(heroImageSize),
                contentAlignment = Alignment.Center
            ) {
                Image(
                    painter = painterResource(id = R.drawable.launcher_home),
                    contentDescription = "Ikon resmi M Asisten",
                    modifier = Modifier.fillMaxSize().clip(CircleShape),
                    contentScale = ContentScale.Fit
                )

                // Tulisan VIP transparan dengan efek emas berlapis di bagian bawah logo.
                // Tidak memakai bidang/latar agar gambar utama tetap terlihat utuh.
                if (isVipPlus) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .offset(y = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "VIP",
                            color = Color(0xFF6F470D),
                            fontSize = if (compactWidth) 27.sp else 32.sp,
                            fontWeight = FontWeight.Black,
                            letterSpacing = 3.5.sp,
                            style = androidx.compose.ui.text.TextStyle(
                                shadow = androidx.compose.ui.graphics.Shadow(
                                    color = Color(0xFF000000),
                                    blurRadius = 9f,
                                    offset = androidx.compose.ui.geometry.Offset(3f, 5f)
                                )
                            )
                        )
                        Text(
                            text = "VIP",
                            color = Color(0xFFFFD36A),
                            fontSize = if (compactWidth) 27.sp else 32.sp,
                            fontWeight = FontWeight.Black,
                            letterSpacing = 3.5.sp,
                            style = androidx.compose.ui.text.TextStyle(
                                shadow = androidx.compose.ui.graphics.Shadow(
                                    color = Color(0xFFFFE7A3),
                                    blurRadius = 2f,
                                    offset = androidx.compose.ui.geometry.Offset(-1f, -1f)
                                )
                            )
                        )
                    }
                }
            }

            Text(
                "DIBUAT DI INDONESIA",
                color = if (isVipPlus) premiumMuted else Muted,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.4.sp,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(25.dp))
            Text(
                "Semua jadi lebih mudah.",
                color = if (isVipPlus) premiumText else Color.White,
                fontSize = if (compactWidth) 21.sp else 25.sp,
                fontWeight = FontWeight.ExtraBold,
                textAlign = TextAlign.Center,
                style = if (isVipPlus) vipTitleStyle else androidx.compose.ui.text.TextStyle.Default
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Kendalikan ponselmu cukup dengan suara.",
                color = if (isVipPlus) premiumMuted else Muted,
                fontSize = 14.sp,
                textAlign = TextAlign.Center
            )

            Spacer(Modifier.height(26.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                // Elevasi berlapis memberi kesan panel 3D tanpa mengganti warna asli.
                elevation = CardDefaults.cardElevation(
                    defaultElevation = if (isVipPlus) 10.dp else 0.dp,
                    pressedElevation = if (isVipPlus) 14.dp else 0.dp
                ),
                colors = CardDefaults.cardColors(
                    containerColor = if (isVipPlus) premiumPanel else Panel
                ),
                border = if (isVipPlus) androidx.compose.foundation.BorderStroke(1.dp, premiumBorder) else null
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(mAsistenUiText("MULAI GUNAKAN ASISTEN", isEnglish), color = Muted, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.3.sp)
                    Spacer(Modifier.height(14.dp))
                    if (isVipPlus) {
                        Image(
                            painter = painterResource(id = R.drawable.vip_aktifkan_widget),
                            contentDescription = mAsistenUiText("AKTIFKAN WIDGET", isEnglish),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(64.dp)
                                .clip(RoundedCornerShape(17.dp))
                                .clickable(onClick = onActivate),
                            contentScale = ContentScale.FillBounds
                        )
                    } else {
                        // Mode Standard memakai kembali bentuk tombol sebelum desain gambar VIP.
                        Button(
                            onClick = onActivate,
                            modifier = Modifier.fillMaxWidth().height(56.dp),
                            shape = RoundedCornerShape(17.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Cyan,
                                contentColor = Navy
                            )
                        ) {
                            Text(
                                mAsistenUiText("🎙   AKTIFKAN WIDGET", isEnglish),
                                fontSize = 15.sp,
                                fontWeight = FontWeight.ExtraBold
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(message, color = if (message.contains("diaktifkan")) Cyan else Muted, fontSize = 12.sp, textAlign = TextAlign.Center)
                }
            }

            if (!isPermanentVip) {
            Spacer(Modifier.height(18.dp))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showVipPlus = true },
                shape = RoundedCornerShape(20.dp),
                elevation = CardDefaults.cardElevation(
                    defaultElevation = if (isVipPlus) 10.dp else 0.dp,
                    pressedElevation = if (isVipPlus) 14.dp else 0.dp
                ),
                colors = CardDefaults.cardColors(
                    containerColor = if (isVipPlus) premiumPanelRaised else Color(0xFF123344)
                ),
                border = androidx.compose.foundation.BorderStroke(
                    if (isVipPlus) 1.5.dp else 1.dp,
                    if (isVipPlus) premiumBorder else Cyan
                )
            ) {
                if (isVipPlus) {
                    // Tampilan tombol kedua khusus mode VIP: pertahankan desain terbaru.
                    Column(modifier = Modifier.padding(18.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(mAsistenUiText("TINGKATKAN KE VIP", isEnglish), color = premiumGold, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 1.sp)
                                Spacer(Modifier.height(5.dp))
                                Text(mAsistenUiText("Buka semua aplikasi dengan perintah suara", isEnglish), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                Spacer(Modifier.height(8.dp))
                                Text(mAsistenUiText("VIP PERMANEN", isEnglish), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Rp150.000", color = Muted, fontSize = 10.sp, textDecoration = androidx.compose.ui.text.style.TextDecoration.LineThrough)
                                    Spacer(Modifier.width(8.dp))
                                    Text("DISKON 50%", color = Cyan, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                    Spacer(Modifier.weight(1f))
                                    Text("Rp75.000", color = premiumGold, fontSize = 16.sp, fontWeight = FontWeight.ExtraBold)
                                }
                            }
                            Text(mAsistenUiText("VIP", isEnglish), color = premiumGold, fontSize = 25.sp, fontWeight = FontWeight.ExtraBold)
                        }
                        Spacer(Modifier.height(12.dp))
                        Image(
                            painter = painterResource(id = R.drawable.vip_paket),
                            contentDescription = mAsistenUiText("LIHAT PAKET VIP", isEnglish),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(64.dp)
                                .clip(RoundedCornerShape(13.dp))
                                .clickable {
                                    showVipPlus = true
                                    showVipPaymentDetails = true
                                },
                            contentScale = ContentScale.FillBounds
                        )
                    }
                } else {
                    // Isi kotak Standard disamakan dengan tampilan VIP; tombol Standard tetap dipertahankan.
                    Column(modifier = Modifier.padding(18.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(mAsistenUiText("TINGKATKAN KE VIP", isEnglish), color = premiumGold, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 1.sp)
                                Spacer(Modifier.height(5.dp))
                                Text(mAsistenUiText("Buka semua aplikasi dengan perintah suara", isEnglish), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                Spacer(Modifier.height(8.dp))
                                Text(mAsistenUiText("VIP PERMANEN", isEnglish), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Rp150.000", color = Muted, fontSize = 10.sp, textDecoration = androidx.compose.ui.text.style.TextDecoration.LineThrough)
                                    Spacer(Modifier.width(8.dp))
                                    Text("DISKON 50%", color = Cyan, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                    Spacer(Modifier.weight(1f))
                                    Text("Rp75.000", color = premiumGold, fontSize = 16.sp, fontWeight = FontWeight.ExtraBold)
                                }
                            }
                            Text(mAsistenUiText("VIP", isEnglish), color = premiumGold, fontSize = 25.sp, fontWeight = FontWeight.ExtraBold)
                        }
                        Spacer(Modifier.height(12.dp))
                        Button(
                            onClick = { showVipPlus = true },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Cyan,
                                contentColor = Navy
                            ),
                            shape = RoundedCornerShape(13.dp)
                        ) {
                            Text(mAsistenUiText("LIHAT PAKET VIP", isEnglish), fontWeight = FontWeight.ExtraBold)
                        }
                    }
                }
            }
        }

            var updateStatus by remember { mutableStateOf("Pembaruan aplikasi diperiksa melalui GitHub.") }
            var updateBusy by remember { mutableStateOf(false) }
            var updateProgress by remember { mutableIntStateOf(0) }

            LaunchedEffect(updateBusy) {
                while (updateBusy) {
                    val progress = MAsistenInAppUpdater.getDownloadProgress(updateContext)
                    if (progress != null) {
                        if (progress < 0) {
                            updateBusy = false
                            updateStatus = "Unduhan pembaruan gagal. Silakan coba lagi."
                        } else {
                            updateProgress = progress
                            if (progress >= 100) updateBusy = false
                        }
                    }
                    delay(350)
                }
            }
            var showStandardApps by remember { mutableStateOf(false) }

            // Akses akun dan pembaruan ditempatkan di bagian atas agar selalu mudah ditemukan.
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = if (isVipPlus) premiumPanelRaised else Color(0xFF102238)),
                border = androidx.compose.foundation.BorderStroke(1.dp, if (isVipPlus) premiumBorder else Cyan)
            ) {
                Column(Modifier.fillMaxWidth().padding(14.dp)) {
                    Text(mAsistenUiText("AKUN M ASISTEN", isEnglish), color = if (isVipPlus) premiumGold else Cyan, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold)
                    Spacer(Modifier.height(4.dp))
                    Text(googleAccountEmail.ifBlank { googleAccountName }, color = Color.White, fontSize = 11.sp)
                    Text(vipMembershipStatus.replace("VIP+", "VIP"), color = Muted, fontSize = 10.sp)
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                updateBusy = true
                                MAsistenInAppUpdater.checkAndInstall(updateContext) { status ->
                                    updateStatus = status
                                    if (status.startsWith("Memeriksa")) {
                                        updateBusy = true
                                        updateProgress = 0
                                    } else if (status.startsWith("Mengunduh") || status.startsWith("Unduhan pembaruan masih berlangsung")) {
                                        updateBusy = true
                                    } else {
                                        updateBusy = false
                                        if (status.contains("sudah menggunakan versi terbaru")) updateProgress = 0
                                    }
                                }
                            },
                            enabled = !updateBusy,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = if (isVipPlus) premiumGold else Cyan)
                        ) {
                            Text(if (updateBusy) mAsistenUiText("MEMERIKSA...", isEnglish) else mAsistenUiText("UPDATE", isEnglish), fontSize = 11.sp, fontWeight = FontWeight.ExtraBold)
                        }
                        OutlinedButton(
                            onClick = onLogout,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFF8A8A))
                        ) {
                            Text(mAsistenUiText("LOGOUT", isEnglish), fontSize = 11.sp, fontWeight = FontWeight.ExtraBold)
                        }
                    }
                    if (updateBusy && updateStatus.startsWith("Mengunduh")) {
                        Spacer(Modifier.height(7.dp))
                        LinearProgressIndicator(
                            progress = { updateProgress / 100f },
                            modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(50)),
                            color = Color(0xFF22C55E),
                            trackColor = Color(0xFF294235)
                        )
                    }
                    Text(updateStatus, color = Muted, fontSize = 9.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 5.dp))
                }
            }
            var showPrivacyPolicy by remember { mutableStateOf(false) }
            if (!isAdminAccount) {
            Spacer(Modifier.height(7.dp))
            var showVipApps by remember { mutableStateOf(false) }

            Spacer(Modifier.height(10.dp))
            Card(
                modifier = Modifier.fillMaxWidth().clickable { showStandardApps = !showStandardApps },
                shape = RoundedCornerShape(22.dp),
                // Elevasi berlapis memberi kesan panel 3D tanpa mengganti warna asli.
                elevation = CardDefaults.cardElevation(
                    defaultElevation = if (isVipPlus) 10.dp else 0.dp,
                    pressedElevation = if (isVipPlus) 14.dp else 0.dp
                ),
                colors = CardDefaults.cardColors(
                    containerColor = if (isVipPlus) premiumPanel else Color(0xFF102238)
                ),
                border = if (isVipPlus) androidx.compose.foundation.BorderStroke(1.dp, premiumBorder)
                    else androidx.compose.foundation.BorderStroke(1.dp, Cyan)
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(mAsistenUiText("PAKET APLIKASI STANDAR", isEnglish), color = if (isVipPlus) premiumGold else Cyan, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold, style = if (isVipPlus) vipTitleStyle else androidx.compose.ui.text.TextStyle.Default)
                        Spacer(Modifier.weight(1f))
                        Text(if (showStandardApps) "⌃" else "⌄", color = if (isVipPlus) premiumGold else Cyan, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    }
                    if (showStandardApps) {
                        Spacer(Modifier.height(10.dp))
                        Text(mAsistenUiText("Perintah suara untuk fitur dan aplikasi bawaan ponsel:", isEnglish), color = Color.White, fontSize = 12.sp, lineHeight = 18.sp)
                        Spacer(Modifier.height(10.dp))
                        listOf(
                        "Telepon dan kontak",
                        "Pesan dan SMS",
                        "Kamera dan perekam video",
                        "Galeri dan foto",
                        "Peramban internet",
                        "Peta dan navigasi",
                        "Kalender dan alarm",
                        "Senter dan lampu kilat"
                    ).forEach { app ->
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.Top) {
                            Text(mAsistenUiText("•", isEnglish), color = if (isVipPlus) premiumGold else Cyan, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.width(8.dp))
                            Text(app, color = Color.White, fontSize = 12.sp, lineHeight = 17.sp)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                        Text(mAsistenUiText("Paket Standar berfokus pada aplikasi bawaan dan kendali dasar ponsel.", isEnglish), color = Muted, fontSize = 10.sp, lineHeight = 15.sp)
                    }
                }
            }

            Spacer(Modifier.height(7.dp))
            Card(
                modifier = Modifier.fillMaxWidth().clickable { showVipApps = !showVipApps },
                shape = RoundedCornerShape(22.dp),
                // Elevasi berlapis memberi kesan panel 3D tanpa mengganti warna asli.
                elevation = CardDefaults.cardElevation(
                    defaultElevation = if (isVipPlus) 10.dp else 0.dp,
                    pressedElevation = if (isVipPlus) 14.dp else 0.dp
                ),
                colors = CardDefaults.cardColors(
                    containerColor = if (isVipPlus) premiumPanelRaised else Color(0xFF123344)
                ),
                border = androidx.compose.foundation.BorderStroke(
                    if (isVipPlus) 1.5.dp else 1.dp,
                    if (isVipPlus) premiumBorder else Cyan
                )
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(mAsistenUiText("PAKET APLIKASI VIP", isEnglish), color = if (isVipPlus) premiumGold else Cyan, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold, style = if (isVipPlus) vipTitleStyle else androidx.compose.ui.text.TextStyle.Default)
                        Spacer(Modifier.weight(1f))
                        Text(if (showVipApps) "⌃" else "⌄", color = if (isVipPlus) premiumGold else Cyan, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    }
                    if (showVipApps) {
                        Spacer(Modifier.height(10.dp))

                    Spacer(Modifier.height(8.dp))
                    Text(mAsistenUiText("Dapat membuka semua aplikasi terpasang yang memiliki ikon aplikasi dan dapat dijalankan Android.", isEnglish), color = Color.White, fontSize = 12.sp, lineHeight = 18.sp)
                    Spacer(Modifier.height(10.dp))
                    Text(mAsistenUiText("Contoh aplikasi:", isEnglish), color = Muted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(5.dp))
                    Text(mAsistenUiText("WhatsApp, Instagram, Facebook, YouTube, Chrome, Google Maps, Gmail, TikTok, Telegram, Spotify, dan aplikasi lain yang tersedia di ponsel.", isEnglish), color = Color.White, fontSize = 12.sp, lineHeight = 18.sp)
                    Spacer(Modifier.height(8.dp))
                    }
                }
            }

            Spacer(Modifier.height(7.dp))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showPrivacyPolicy = !showPrivacyPolicy },
                shape = RoundedCornerShape(22.dp),
                elevation = CardDefaults.cardElevation(
                    defaultElevation = if (isVipPlus) 10.dp else 0.dp,
                    pressedElevation = if (isVipPlus) 14.dp else 0.dp
                ),
                colors = CardDefaults.cardColors(
                    containerColor = if (isVipPlus) premiumPanelRaised else Color(0xFF123344)
                ),
                border = androidx.compose.foundation.BorderStroke(
                    if (isVipPlus) 1.5.dp else 1.dp,
                    if (isVipPlus) premiumBorder else Cyan
                )
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            mAsistenUiText("KEBIJAKAN & PRIVASI", isEnglish),
                            modifier = Modifier.weight(1f),
                            color = if (isVipPlus) premiumGold else Cyan,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.ExtraBold,
                            style = if (isVipPlus) vipTitleStyle else androidx.compose.ui.text.TextStyle.Default
                        )
                        Text(
                            if (showPrivacyPolicy) "⌃" else "⌄",
                            color = if (isVipPlus) premiumGold else Cyan,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
            }
            Spacer(Modifier.height(12.dp))

            val privacySections = listOf(
                "1. Tentang M Asisten" to "M Asisten adalah aplikasi asisten suara untuk membantu menjalankan perintah dan membuka fitur atau aplikasi pada perangkat Android. Kebijakan ini berlaku untuk penggunaan aplikasi M Asisten. Dengan menggunakan fitur aplikasi, Anda memahami pemrosesan data sebagaimana dijelaskan di bawah. Fitur tertentu memerlukan izin perangkat dan koneksi internet.",
                "2. Data yang diproses" to "Data yang dapat diproses meliputi: (a) data akun Google seperti ID pengguna Firebase, nama tampilan, dan alamat email; (b) data keanggotaan seperti status VIP, paket, masa berlaku, dan waktu pembaruan; (c) data permintaan pembayaran VIP seperti nama pengirim, paket, nominal, catatan jika diisi, status permintaan, dan waktu pengajuan/verifikasi; (d) nama profil dan preferensi yang disimpan secara lokal; serta (e) informasi teknis yang dapat diproses oleh sistem Android, Firebase, Google Play Services, dan Google Mobile Ads sesuai fungsi masing-masing. M Asisten tidak meminta PIN, kata sandi bank, atau kode OTP.",
                "3. Mikrofon dan pengenalan suara" to "Izin mikrofon digunakan untuk mengenali perintah suara. Pada mode Standar, pengenalan suara dimulai ketika Anda mengaktifkan widget atau fitur suara. Pada mode VIP, ketika layanan standby suara diaktifkan, aplikasi dapat terus menunggu kata pemicu “Hallo M” di latar belakang agar dapat menerima perintah berikutnya. Layanan ini menggunakan pengenalan suara pada perangkat Android melalui layanan pengenalan suara luring yang tersedia di perangkat. Aplikasi M Asisten tidak mengirim rekaman suara mentah ke server M Asisten atau menyimpan rekaman suara sebagai arsip. Ketersediaan pemrosesan sepenuhnya luring bergantung pada versi Android, layanan pengenalan suara, dan paket bahasa yang terpasang. Jika layanan pengenalan suara perangkat tidak sepenuhnya luring, pemrosesan oleh penyedia layanan tersebut mengikuti kebijakan penyedianya. Standby VIP+ memerlukan notifikasi layanan aktif, dapat meningkatkan penggunaan baterai, dan dapat dihentikan oleh sistem Android atau pengaturan baterai perangkat.",
                "4. Aplikasi terpasang dan perintah membuka aplikasi" to "Untuk menampilkan daftar aplikasi dan menemukan aplikasi yang Anda sebutkan melalui perintah suara, M Asisten membaca nama aplikasi dan informasi komponen peluncur yang tersedia pada perangkat. Pencarian ini dilakukan di perangkat untuk menampilkan atau membuka aplikasi yang dipilih. Informasi daftar aplikasi tersebut tidak dikirim sebagai daftar ke Firebase oleh fitur launcher. Aplikasi tujuan dibuka melalui mekanisme Android; setelah dibuka, penggunaan dan pengumpulan data oleh aplikasi tujuan mengikuti kebijakan privasi masing-masing pengembang.",
                "5. Izin perangkat" to "Izin mikrofon digunakan untuk perintah suara dan standby VIP. Izin kamera digunakan untuk mengendalikan lampu kilat sebagai senter, bukan untuk mengambil foto atau video melalui fitur senter. Izin tampil di atas aplikasi lain digunakan untuk menampilkan widget mengambang. Layanan latar depan dan notifikasi digunakan untuk menjaga layanan suara tetap terlihat ketika aktif. Izin Wake Lock membantu perangkat tetap aktif selama standby suara berjalan dan dapat menambah konsumsi baterai. Izin internet dan status jaringan digunakan untuk login, pemeriksaan keanggotaan, pengiriman permintaan VIP+, serta layanan Google yang diperlukan. Izin perubahan pengaturan sistem hanya digunakan ketika Anda meminta fungsi yang memerlukan perubahan pengaturan, seperti kecerahan layar. Izin alarm digunakan untuk fungsi alarm jika tersedia dan diminta. Anda dapat mengelola atau mencabut izin melalui Pengaturan Android; pencabutan izin dapat membuat fitur terkait tidak berfungsi.",
                "6. Akun Google, Firebase, dan keanggotaan VIP" to "Jika Anda memilih masuk dengan Google, M Asisten menggunakan Google Sign-In dan Firebase Authentication untuk mengautentikasi akun. Aplikasi dapat menyimpan ID pengguna, nama tampilan, alamat email, penyedia login, serta waktu login/pembaruan pada layanan Firebase. Data keanggotaan seperti status aktif, paket, masa berlaku, dan informasi pemeriksaan admin diproses melalui Cloud Firestore agar status VIP+ dapat ditampilkan dan diverifikasi. Sebagian status keanggotaan dapat disimpan sementara di perangkat untuk mendukung pemeriksaan akses saat koneksi tidak tersedia. Cache lokal terikat pada akun dan dibatasi oleh masa berlaku atau batas verifikasi yang diterapkan aplikasi.",
                "7. Pembayaran VIP dan pembagian data" to "Pembayaran VIP pada versi ini dilakukan melalui QRIS statis atas nama M Digi Studio dan diperiksa secara manual oleh admin. Saat Anda mengirim konfirmasi, aplikasi mengirim ID akun, nama dan email akun yang tersedia, paket yang dipilih, nominal, metode pembayaran, nama pengirim, catatan jika diisi, serta status dan waktu permintaan ke Cloud Firestore. Admin yang berwenang dapat melihat data yang diperlukan untuk mencocokkan riwayat transaksi merchant dan memutuskan verifikasi atau penolakan. Aplikasi tidak memproses nomor kartu, PIN, kata sandi bank, atau OTP dan saat ini tidak menyediakan unggahan bukti pembayaran QRIS. Jangan mengirim data rahasia perbankan melalui kolom konfirmasi.",
                "8. Iklan dan layanan pihak ketiga" to "Kode aplikasi menyertakan Google Mobile Ads SDK. Versi saat ini menggunakan ID aplikasi dan unit iklan pengujian milik Google untuk pengembangan/pengujian, bukan ID iklan produksi milik M Asisten. SDK atau layanan Google dapat memproses informasi perangkat, diagnostik, interaksi iklan, atau pengenal yang diizinkan sistem untuk menyediakan dan mengukur layanan sesuai konfigurasi serta kebijakan Google. Google Sign-In, Firebase Authentication, dan Cloud Firestore juga memproses data yang diperlukan untuk fungsi akun dan keanggotaan. Data dapat diproses oleh penyedia layanan tersebut sesuai ketentuan privasi mereka. M Asisten tidak menjual data pribadi pengguna.",
                "9. Penyimpanan, keamanan, dan masa retensi" to "Pengaturan tertentu dan cache keanggotaan disimpan secara lokal pada perangkat. Data akun, keanggotaan, dan permintaan pembayaran yang diperlukan untuk layanan disimpan pada layanan Firebase yang digunakan aplikasi. Data dikirim melalui koneksi layanan yang disediakan Google/Firebase; akses ke data dibatasi oleh autentikasi dan aturan keamanan layanan. Tidak ada sistem elektronik yang dapat dijamin 100% bebas risiko, sehingga pengguna tetap perlu menjaga keamanan perangkat dan akun Google. Data disimpan selama diperlukan untuk menyediakan layanan, memeriksa transaksi, menjaga keamanan, dan memenuhi kewajiban yang berlaku. Jangka retensi khusus untuk arsip transaksi dan penghapusan data akan ditetapkan dan diumumkan sebelum layanan dirilis secara publik.",
                "10. Hak pengguna dan penghapusan data" to "Anda dapat berhenti menggunakan fitur suara, menonaktifkan widget, keluar dari akun Google melalui aplikasi, atau mencabut izin perangkat melalui Pengaturan Android. Keluar dari akun tidak sama dengan menghapus data akun di server. Mekanisme permintaan penghapusan akun dan data secara menyeluruh, termasuk jalur dari luar aplikasi, belum tersedia pada versi pengembangan ini dan harus diselesaikan sebelum rilis publik apabila pembuatan akun tetap disediakan. Permintaan penghapusan nantinya akan mencakup data akun dan data terkait pada layanan Firebase, dengan pengecualian terbatas jika penyimpanan diwajibkan untuk keamanan, pencegahan penyalahgunaan, atau kewajiban hukum. Jangan menganggap data server telah terhapus hanya dengan menghapus aplikasi dari perangkat.",
                "11. Anak-anak dan penggunaan yang aman" to "M Asisten bukan aplikasi yang dirancang khusus untuk mengumpulkan data anak. Jika anak menggunakan perangkat, orang tua atau wali perlu mendampingi penggunaan, terutama saat memberikan izin mikrofon, kamera, atau login akun. Jangan memasukkan informasi sensitif, kata sandi, PIN, OTP, atau informasi keuangan rahasia ke dalam perintah suara maupun kolom aplikasi.",
                "12. Perubahan kebijakan" to "Kebijakan ini dapat diperbarui jika fitur, layanan pihak ketiga, atau ketentuan hukum berubah. Versi terbaru akan ditampilkan pada bagian Kebijakan & Privasi di dalam aplikasi beserta tanggal pembaruannya. Pengguna dapat memeriksa dan melakukan pembaruan aplikasi melalui tombol Perbarui Aplikasi yang tersedia di halaman utama M Asisten. Jika perubahan berdampak penting pada cara data diproses, pengguna akan diberi pemberitahuan melalui sarana yang tersedia.",
                "13. Kontak pengelola" to "Nama aplikasi: M Asisten. Email kontak resmi untuk pertanyaan privasi, permintaan akses atau penghapusan data, dan komunikasi terkait layanan: m.suara.pintar@gmail.com."
            )

            // Terjemahan lengkap isi kebijakan untuk perangkat berbahasa Inggris.
            val englishPrivacySections = listOf(
                "1. About M Asisten" to "M Asisten is a voice assistant application that helps users execute commands and open features or apps on Android devices. This policy applies to the use of the M Asisten application. By using the app features, you acknowledge the data processing described below. Certain features require device permissions and an internet connection.",
                "2. Data We Process" to "The data that may be processed includes: (a) Google account data such as Firebase user ID, display name, and email address; (b) membership data such as VIP status, plan, expiration date, and update time; (c) VIP payment request data such as sender name, selected plan, amount, transfer reference if provided, request status, and submission or verification time; (d) profile names and preferences stored locally; and (e) technical information that may be processed by Android, Firebase, Google Play Services, and Google Mobile Ads according to their respective functions. M Asisten does not ask for your bank PIN, password, or one-time password (OTP).",
                "3. Microphone and Voice Recognition" to "Microphone permission is used to recognize voice commands. In Standard mode, voice recognition starts when you activate the floating widget or voice feature. In VIP mode, when voice standby is enabled, the app may continuously wait for the wake phrase “Hallo M” in the background so it can receive the next command. This feature uses Android device voice recognition through the offline speech recognition service available on the device. M Asisten does not send raw voice recordings to M Asisten servers or store voice recordings as an archive. Fully offline processing depends on the Android version, speech recognition service, and language packs installed on the device. If the device speech recognition service is not fully offline, processing by that service provider is governed by its own policy. VIP+ standby requires an active service notification, may increase battery usage, and may be stopped by Android or the device battery settings.",
                "4. Installed Apps and App Launch Commands" to "To display the app list and find an app mentioned in a voice command, M Asisten reads app names and launcher component information available on the device. This search takes place on the device to display or open the selected app. The launcher feature does not send the app list to Firebase. Target apps are opened through Android mechanisms; after an app is opened, its use and data collection are governed by that app developer’s own privacy policy.",
                "5. Device Permissions" to "Microphone permission is used for voice commands and VIP standby. Location permission is used only when you ask M Asisten to find the device's current position; the app reads the device location and reports coordinates, and may open the coordinates in a map app when requested. Camera permission is used to control the flash as a flashlight, not to take photos or videos through the flashlight feature. Display-over-other-apps permission is used to show the floating widget. Foreground service and notification permissions are used to keep the voice service visible while active. Wake Lock permission helps keep the device awake while voice standby is running and may increase battery consumption. Internet and network-state permissions are used for sign-in, membership checks, VIP+ requests, and required Google services. Permission to modify system settings is used only when you request a function that requires a settings change, such as screen brightness. Alarm permission is used for alarm functions when available and requested. You can manage or revoke permissions in Android Settings; revoking a permission may cause the related feature to stop working.",
                "6. Google Account, Firebase, and VIP Membership" to "If you choose to sign in with Google, M Asisten uses Google Sign-In and Firebase Authentication to authenticate your account. The app may store your user ID, display name, email address, sign-in provider, and sign-in or update time through Firebase services. Membership data such as active status, plan, expiration date, and administrator verification information is processed through Cloud Firestore so VIP+ status can be displayed and verified. Some membership status information may be temporarily stored on the device to support access checks when a connection is unavailable. The local cache is tied to your account and limited by the expiration date or verification limits enforced by the app.",
                "7. VIP Payments and Data Sharing" to "In this version, VIP payments are made using a static QRIS code under the name M Digi Studio and reviewed manually by an administrator. When you submit a payment confirmation, the app sends your account ID, available account name and email, selected plan, amount, payment method, payer name, QRIS transaction ID if provided, and request status and time to Cloud Firestore. Authorized administrators can view the information needed to match the QRIS payment with M Digi Studio merchant transaction records and decide whether to approve or reject the request. The app does not process card numbers, bank PINs, bank passwords, or OTPs, and it currently does not provide an in-app payment receipt upload feature. Do not submit confidential banking information in the confirmation fields.",
                "8. Advertising and Third-Party Services" to "The application code includes the Google Mobile Ads SDK. The current version uses Google test app and ad unit IDs for development and testing, not M Asisten production advertising IDs. The SDK or Google services may process device information, diagnostics, ad interactions, or identifiers permitted by the system to provide and measure services in accordance with their configuration and Google policies. Google Sign-In, Firebase Authentication, and Cloud Firestore also process data required for account and membership features. Data may be processed by these service providers under their respective privacy terms. M Asisten does not sell users’ personal data.",
                "9. Storage, Security, and Retention" to "Certain settings and membership cache data are stored locally on your device. Account, membership, and payment request data required to provide the service are stored in the Firebase services used by the app. Data is transmitted through connections provided by Google and Firebase; access is restricted through authentication and service security rules. No electronic system can be guaranteed to be 100% risk-free, so users should protect their devices and Google accounts. Data is retained for as long as necessary to provide the service, review transactions, maintain security, and meet applicable obligations. Specific retention periods for transaction records and data deletion procedures will be established and announced before public release.",
                "10. User Rights and Data Deletion" to "You can stop using voice features, disable the floating widget, sign out of your Google account through the app, or revoke device permissions in Android Settings. Signing out is not the same as deleting account data from the server. A complete account and data deletion request process, including a method available outside the app, is not yet available in this development version and must be completed before public release if account creation remains available. Future deletion requests will cover account data and related data in Firebase services, subject to limited exceptions where retention is required for security, abuse prevention, or legal obligations. Do not assume server data has been deleted simply by uninstalling the app.",
                "11. Children and Safe Use" to "M Asisten is not an app specifically designed to collect children’s data. If a child uses the device, a parent or guardian should supervise use, especially when granting microphone or camera permissions or signing in to an account. Do not enter sensitive information, passwords, PINs, OTPs, or confidential financial information into voice commands or app fields.",
                "12. Policy Changes" to "This policy may be updated if app features, third-party services, or legal requirements change. The latest version will be displayed in the Policy & Privacy section of the app together with its update date. Users can check for and install app updates using the Update App button on the M Asisten home page. If a change materially affects how data is processed, users will be notified through available communication channels.",
                "13. Administrator Contact" to "App name: M Asisten. Official contact email for privacy questions, data access or deletion requests, and service-related communications: m.suara.pintar@gmail.com."
            );

            if (showPrivacyPolicy) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                        Text(
                            mAsistenUiText("Terakhir diperbarui: 27 November 2026", isEnglish),
                            color = Muted,
                            fontSize = 10.sp
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Ketuk setiap bagian untuk membaca penjelasan lengkap mengenai data, izin, akun, dan layanan yang digunakan M Asisten.",
                            color = Color.White,
                            fontSize = 11.sp,
                            lineHeight = 17.sp
                        )
                        Spacer(Modifier.height(10.dp))
                        privacySections.forEachIndexed { sectionIndex, (heading, description) ->
                            val (displayHeading, displayDescription) = if (isEnglish) englishPrivacySections[sectionIndex] else heading to description
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        expandedPrivacySection =
                                            if (expandedPrivacySection == heading) null else heading
                                    }
                                    .padding(vertical = 11.dp, horizontal = 7.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        displayHeading,
                                        modifier = Modifier.weight(1f),
                                        color = if (isVipPlus) premiumText else Color.White,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        lineHeight = 16.sp
                                    )
                                    Text(
                                        if (expandedPrivacySection == heading) "−" else "+",
                                        color = if (isVipPlus) premiumGold else Cyan,
                                        fontSize = 18.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                if (expandedPrivacySection == heading) {
                                    Spacer(Modifier.height(8.dp))
                                    Text(
                                        displayDescription,
                                        color = if (isVipPlus) premiumMuted else Muted,
                                        fontSize = 10.sp,
                                        lineHeight = 16.sp
                                    )
                                }
                            }
                            Divider(color = if (isVipPlus) premiumBorder.copy(alpha = 0.35f) else Color.White.copy(alpha = 0.10f))
                        }
                    }
            }

            Spacer(Modifier.height(8.dp))
            Text(
                "M Asisten",
                color = if (isVipPlus) premiumGold else Cyan,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(1.dp))
            Text(
                installedVersionLabel(LocalContext.current),
                color = Muted,
                fontSize = 10.sp,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(12.dp))
        }
        if (showAdminPanel && isAdminAccount) {
            AlertDialog(
                onDismissRequest = { showAdminPanel = false },
                containerColor = Color(0xFF0D2932),
                title = {
                    Column {
                        Text("PANEL ADMINISTRATOR", color = Cyan, fontWeight = FontWeight.ExtraBold, style = vipTitleStyle)
                        Text("Audit keanggotaan dan aktivitas administrasi", color = Muted, fontSize = 10.sp)
                    }
                },
                text = {
                    Column(
                        modifier = Modifier
                            .heightIn(max = maxHeight * 0.72f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        var showAdminPaymentHistory by remember { mutableStateOf(false) }
                        var showActiveAccountsDialog by remember { mutableStateOf(false) }
                        var showAllAccountsDialog by remember { mutableStateOf(false) }
                        var showVerifiedAccountsDialog by remember { mutableStateOf(false) }
                        var showStandardAccountsDialog by remember { mutableStateOf(false) }
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center
                            ) {
                            Card(
                                modifier = Modifier.wrapContentSize().clickable { showAllAccountsDialog = true },
                                colors = CardDefaults.cardColors(containerColor = Color(0xFF172B42)),
                                shape = RoundedCornerShape(50)
                            ) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("TOTAL AKUN", color = Muted, fontSize = 7.sp, fontWeight = FontWeight.Normal)
                                    Text(adminTotalCount.toString(), color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Normal)
                                }
                            }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center
                            ) {
                            Card(
                                modifier = Modifier.wrapContentSize().clickable { showActiveAccountsDialog = true },
                                colors = CardDefaults.cardColors(containerColor = Color(0xFF0D2932)),
                                shape = RoundedCornerShape(50)
                            ) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("VIP AKTIF", color = Muted, fontSize = 7.sp, fontWeight = FontWeight.Normal)
                                    Text(adminActiveCount.toString(), color = Cyan, fontSize = 15.sp, fontWeight = FontWeight.Normal)
                                }
                            }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center
                            ) {
                            Card(
                                modifier = Modifier.wrapContentSize().clickable { showVerifiedAccountsDialog = true },
                                colors = CardDefaults.cardColors(containerColor = Color(0xFF193A2C)),
                                shape = RoundedCornerShape(50)
                            ) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("VIP TERVERIFIKASI", color = Muted, fontSize = 7.sp, fontWeight = FontWeight.Normal)
                                    Text(adminVerifiedCount.toString(), color = Color(0xFF7BE0A3), fontSize = 15.sp, fontWeight = FontWeight.Normal)
                                }
                            }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center
                            ) {
                            Card(
                                modifier = Modifier.wrapContentSize().clickable { showStandardAccountsDialog = true },
                                colors = CardDefaults.cardColors(containerColor = Color(0xFF172B42)),
                                shape = RoundedCornerShape(50)
                            ) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("PENGGUNA STANDAR", color = Muted, fontSize = 7.sp, fontWeight = FontWeight.Normal)
                                    Text(adminStandardCount.toString(), color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Normal)
                                }
                            }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center
                            ) {
                            Card(
                                modifier = Modifier.wrapContentSize(),
                                colors = CardDefaults.cardColors(containerColor = Color(0xFF3A2515)),
                                shape = RoundedCornerShape(50)
                            ) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("MENUNGGU", color = Muted, fontSize = 7.sp, fontWeight = FontWeight.Normal)
                                    Text(adminPendingCount.toString(), color = Color(0xFFFFC66D), fontSize = 15.sp, fontWeight = FontWeight.Normal)
                                }
                            }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center
                            ) {
                            Card(
                                modifier = Modifier.wrapContentSize(),
                                colors = CardDefaults.cardColors(
                                    containerColor = if (adminIntegrityStatus == "AMAN") Color(0xFF176B36) else Color(0xFF9E1B32)
                                ),
                                shape = RoundedCornerShape(50)
                            ) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("STATUS SISTEM", color = Muted, fontSize = 7.sp, fontWeight = FontWeight.Normal)
                                    Text(adminIntegrityStatus, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Normal)
                                }
                            }
                            }
                        }
                        if (showStandardAccountsDialog) {
                            AlertDialog(
                                onDismissRequest = { showStandardAccountsDialog = false },
                                title = { Text("DAFTAR PENGGUNA STANDAR", color = Cyan, fontWeight = FontWeight.Bold) },
                                text = {
                                    Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                        if (adminStandardRows.isEmpty()) Text("Belum ada pengguna Standar yang dimuat.", color = Muted, fontSize = 11.sp)
                                        else adminStandardRows.forEach { item ->
                                            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color(0xFF172B42))) {
                                                Text(item, modifier = Modifier.padding(10.dp), color = Color.White, fontSize = 10.sp, lineHeight = 15.sp)
                                            }
                                        }
                                    }
                                },
                                confirmButton = { OutlinedButton(onClick = { showStandardAccountsDialog = false }, modifier = Modifier.fillMaxWidth()) { Text("TUTUP") } },
                                containerColor = Panel
                            )
                        }
                        if (showActiveAccountsDialog) {
                            AlertDialog(
                                onDismissRequest = { showActiveAccountsDialog = false },
                                title = { Text("DAFTAR VIP AKTIF", color = Cyan, fontWeight = FontWeight.Bold) },
                                text = {
                                    Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                        val activeRows = adminActiveVipRows
                                        if (activeRows.isEmpty()) Text("Belum ada akun VIP aktif yang dimuat.", color = Muted, fontSize = 11.sp)
                                        else activeRows.forEach { item ->
                                            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color(0xFF172B42))) {
                                                Text(
                                                    item,
                                                    modifier = Modifier.padding(10.dp),
                                                    color = if (adminActiveMismatchNames.contains(item.substringBefore(" • "))) Color(0xFFFF6666) else Color.White,
                                                    fontSize = 10.sp,
                                                    lineHeight = 15.sp
                                                )
                                            }
                                        }
                                    }
                                },
                                confirmButton = { OutlinedButton(onClick = { showActiveAccountsDialog = false }, modifier = Modifier.fillMaxWidth()) { Text("TUTUP") } },
                                containerColor = Panel
                            )
                        }
                        if (showVerifiedAccountsDialog) {
                            AlertDialog(
                                onDismissRequest = { showVerifiedAccountsDialog = false },
                                title = { Text("DAFTAR VIP TERVERIFIKASI", color = Color(0xFF7BE0A3), fontWeight = FontWeight.Bold) },
                                text = {
                                    Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                        if (adminVerifiedVipRows.isEmpty()) Text("Belum ada akun VIP berbayar yang lolos verifikasi dan masih aktif.", color = Muted, fontSize = 11.sp)
                                        else adminVerifiedVipRows.forEach { item ->
                                            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color(0xFF172B42))) {
                                                Text(
                                                    item,
                                                    modifier = Modifier.padding(10.dp),
                                                    color = if (adminVerifiedMismatchNames.contains(item.substringBefore(" • "))) Color(0xFFFF6666) else Color.White,
                                                    fontSize = 10.sp,
                                                    lineHeight = 15.sp
                                                )
                                            }
                                        }
                                    }
                                },
                                confirmButton = { OutlinedButton(onClick = { showVerifiedAccountsDialog = false }, modifier = Modifier.fillMaxWidth()) { Text("TUTUP") } },
                                containerColor = Panel
                            )
                        }
                        if (showAllAccountsDialog) {
                            AlertDialog(
                                onDismissRequest = { if (!accountDeletionBusy) showAllAccountsDialog = false },
                                title = { Text("DAFTAR TOTAL AKUN", color = Cyan, fontWeight = FontWeight.Bold) },
                                text = {
                                    Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                        if (adminTotalAccountRows.isEmpty()) Text("Belum ada data akun yang dimuat.", color = Muted, fontSize = 11.sp)
                                        else adminTotalAccountRows.forEach { item ->
                                            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = if (item.hasProblem) Color(0xFF4A171D) else Color(0xFF172B42))) {
                                                Column(Modifier.fillMaxWidth().padding(9.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                                    Text(item.text, color = if (item.hasProblem) Color(0xFFFF7777) else Color.White, fontSize = 10.sp, lineHeight = 15.sp)
                                                    if (item.hasProblem) {
                                                        Text("PERLU DIPERIKSA", color = Color(0xFFFF7777), fontSize = 9.sp, fontWeight = FontWeight.Bold)
                                                    }
                                                    OutlinedButton(
                                                        onClick = { accountUidPendingDeletion = item.uid },
                                                        enabled = !accountDeletionBusy,
                                                        modifier = Modifier.fillMaxWidth(),
                                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFF7777))
                                                    ) { Text("HAPUS AKUN") }
                                                }
                                            }
                                        }
                                        if (accountDeletionMessage.isNotBlank()) Text(accountDeletionMessage, color = Cyan, fontSize = 10.sp)
                                    }
                                },
                                confirmButton = { OutlinedButton(onClick = { showAllAccountsDialog = false }, enabled = !accountDeletionBusy, modifier = Modifier.fillMaxWidth()) { Text("TUTUP") } },
                                containerColor = Panel
                            )
                        }
                        if (accountUidPendingDeletion != null) {
                            AlertDialog(
                                onDismissRequest = { if (!accountDeletionBusy) accountUidPendingDeletion = null },
                                title = { Text("KONFIRMASI HAPUS AKUN", color = Color(0xFFFF7777), fontWeight = FontWeight.Bold) },
                                text = { Text("Akun ini akan dihapus dari login M Asisten dan profil keanggotaannya. Identitas pada riwayat pembayaran akan dianonimkan, sedangkan catatan transaksi tetap dipertahankan. Tindakan tidak dapat dibatalkan.", color = Color.White, fontSize = 12.sp) },
                                confirmButton = {
                                    Button(
                                        onClick = {
                                            val targetUid = accountUidPendingDeletion ?: return@Button
                                            val current = FirebaseAuth.getInstance().currentUser
                                            if (current == null || targetUid == current.uid) {
                                                accountDeletionMessage = "Akun admin yang sedang digunakan tidak dapat dihapus."
                                                accountUidPendingDeletion = null
                                                return@Button
                                            }
                                            accountDeletionBusy = true
                                            current.getIdToken(true).addOnSuccessListener { token ->
                                                if (token.claims["admin"] != true || !current.email.equals("m.suara.pintar@gmail.com", true)) {
                                                    accountDeletionBusy = false
                                                    accountDeletionMessage = "Akses ditolak. Masuk kembali dengan akun admin utama."
                                                    accountUidPendingDeletion = null
                                                    return@addOnSuccessListener
                                                }
                                                val request = hashMapOf(
                                                    "targetUid" to targetUid,
                                                    "requestedByUid" to current.uid,
                                                    "requestedByEmail" to "m.suara.pintar@gmail.com",
                                                    "status" to "PENDING",
                                                    "createdAt" to FieldValue.serverTimestamp()
                                                )
                                                FirebaseFirestore.getInstance().collection("admin_account_deletion_requests")
                                                    .add(request)
                                                    .addOnSuccessListener {
                                                        accountDeletionBusy = false
                                                        accountDeletionMessage = "Permintaan penghapusan diterima. Proses server akan menjalankannya."
                                                        accountUidPendingDeletion = null
                                                    }
                                                    .addOnFailureListener { error ->
                                                        accountDeletionBusy = false
                                                        accountDeletionMessage = "Gagal mengirim permintaan: ${error.localizedMessage ?: "periksa koneksi"}"
                                                    }
                                            }.addOnFailureListener { error ->
                                                accountDeletionBusy = false
                                                accountDeletionMessage = "Verifikasi admin gagal: ${error.localizedMessage ?: "coba lagi"}"
                                            }
                                        },
                                        enabled = !accountDeletionBusy,
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF9E2632))
                                    ) { Text(if (accountDeletionBusy) "MEMPROSES..." else "YA, HAPUS") }
                                },
                                dismissButton = { TextButton(onClick = { accountUidPendingDeletion = null }, enabled = !accountDeletionBusy) { Text("BATAL") } },
                                containerColor = Panel
                            )
                        }
                        if (isAdminAccount) {
                            Card(Modifier.fillMaxWidth().padding(bottom = 12.dp),
                                // Elevasi berlapis memberi kesan panel 3D tanpa mengganti warna asli.
                elevation = CardDefaults.cardElevation(
                    defaultElevation = if (isVipPlus) 10.dp else 0.dp,
                    pressedElevation = if (isVipPlus) 14.dp else 0.dp
                ),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0D2932)),
                                border = androidx.compose.foundation.BorderStroke(1.dp, Cyan)) {
                                Column(Modifier.padding(12.dp)) {
                                    Text(mAsistenUiText("PANEL ADMIN VIP", isEnglish), color = Cyan, fontWeight = FontWeight.ExtraBold)
                                    Text(mAsistenUiText("Cocokkan pembayaran QRIS M Digi Studio dengan riwayat transaksi merchant secara manual sebelum verifikasi.", isEnglish), color = Muted, fontSize = 10.sp)
                        OutlinedButton(
                            onClick = { refreshAdminDashboard() },
                            enabled = !adminDashboardLoading,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (adminDashboardLoading) "MEMUAT DATA..." else "PERBARUI SEMUA DATA")
                        }
                                    OutlinedButton(onClick = {
                                        if (!adminBusy) {
                                            adminBusy = true
                                            FirebaseFirestore.getInstance().collection("vip_payment_requests")
                                                .whereEqualTo("status", "PENDING_REVIEW").get()
                                                .addOnSuccessListener { snap ->
                                                    adminItems = snap.documents.map { d ->
                                                        val plan = (d.getString("plan") ?: "Paket?").replace("VIP+", "VIP")
                                                        val payer = d.getString("payerName") ?: "?"
                                                        val email = d.getString("email") ?: "?"
                                                        val amount = d.getLong("amountIdr") ?: 0L
                                                        val reference = d.getString("transferReference").orEmpty().ifBlank { "Tidak dicantumkan" }
                                                        val created = d.getTimestamp("createdAt")?.toDate()?.let {
                                                            java.text.SimpleDateFormat("dd MMM yyyy, HH:mm", java.util.Locale("id", "ID")).format(it)
                                                        } ?: "Waktu tidak tersedia"
                                                        d.id to "$plan • Rp$amount\nPengirim: $payer\nAkun: $email\nCatatan: $reference\nDikirim: $created"
                                                    }
                                                    adminBusy = false
                                                    adminMessage = if (adminItems.isEmpty()) "Tidak ada permintaan tertunda." else "Periksa riwayat transaksi merchant QRIS M Digi Studio sebelum memproses."
                                                }.addOnFailureListener { e -> adminBusy = false; adminMessage = "Gagal memuat: ${e.localizedMessage}" }
                                        }
                                    }, enabled = !adminBusy, modifier = Modifier.fillMaxWidth()) {
                                        Text(if (adminBusy) "MEMUAT..." else "MUAT PERMINTAAN VIP")
                                    }
                                    Text(adminMessage, color = Muted, fontSize = 10.sp)
                                    adminItems.forEach { (id, info) ->
                                        Card(Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                            // Elevasi berlapis memberi kesan panel 3D tanpa mengganti warna asli.
                elevation = CardDefaults.cardElevation(
                    defaultElevation = if (isVipPlus) 10.dp else 0.dp,
                    pressedElevation = if (isVipPlus) 14.dp else 0.dp
                ),
                colors = CardDefaults.cardColors(containerColor = Panel)) {
                                            Column(Modifier.padding(8.dp)) {
                                                Text(info.replace("VIP+", "VIP"), color = Color.White, fontSize = 10.sp)
                                                Text(mAsistenUiText("ID: $id", isEnglish), color = Muted, fontSize = 8.sp)
                                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                    Button(onClick = {
                                                        val operator = FirebaseAuth.getInstance().currentUser
                                                        if (operator == null || adminBusy) { adminMessage = "Sesi admin tidak tersedia."; return@Button }
                                                        adminBusy = true
                                                        val db = FirebaseFirestore.getInstance()
                                                        val reqRef = db.collection("vip_payment_requests").document(id)
                                                        db.runTransaction { tx ->
                                                            val req = tx.get(reqRef)
                                                            check(req.exists() && req.getString("status") == "PENDING_REVIEW") { "Permintaan sudah diproses." }
                                                            val uid = req.getString("uid") ?: error("UID pelanggan tidak valid.")
                                                            val plan = req.getString("plan") ?: error("Paket tidak valid.")
                                                            val transferReference = req.getString("transferReference").orEmpty().trim()
                                                            check(!Regex("(^|[-_\\s])TEST($|[-_\\s])", RegexOption.IGNORE_CASE).containsMatchIn(transferReference)) { "Referensi TEST tidak boleh diverifikasi sebagai pembayaran asli." }
                                                            val amount = req.getLong("amountIdr") ?: 0L
                                                            val days = when (plan) {
                                                                "VIP+ Permanen" -> if (amount == 75000L) -1 else 0
                                                                else -> 0
                                                            }
                                                            check(days != 0) { "Paket dan nominal tidak cocok." }
                                                            val memberRef = db.collection("vip_members").document(uid)
                                                            val member = tx.get(memberRef)
                                                            check(member.exists()) { "Profil pelanggan belum ada." }
                                                            val now = com.google.firebase.Timestamp.now()
                                                            val existingExpiry = member.getTimestamp("expiresAt")
                                                            val existingIsPaidActive = member.getString("membershipStatus") == "ACTIVE" &&
                                                                member.getBoolean("testMode") != true
                                                            val existingIsPermanent = existingIsPaidActive && existingExpiry == null
                                                            val expires = when {
                                                                days < 0 || existingIsPermanent -> null
                                                                else -> {
                                                                    val baseMillis = if (existingIsPaidActive && existingExpiry != null &&
                                                                        existingExpiry.toDate().time > now.toDate().time
                                                                    ) existingExpiry.toDate().time else now.toDate().time
                                                                    com.google.firebase.Timestamp(java.util.Date(baseMillis + days.toLong() * 86400000L))
                                                                }
                                                            }
                                                            tx.update(memberRef, mapOf(
                                                                "membershipStatus" to "ACTIVE",
                                                                "membershipPlan" to if (existingIsPermanent) "VIP+ Permanen" else plan,
                                                                "startedAt" to if (existingIsPaidActive && existingExpiry != null &&
                                                                    existingExpiry.toDate().time > now.toDate().time
                                                                ) member.getTimestamp("startedAt") ?: now else now,
                                                                "expiresAt" to expires,
                                                                "verifiedPaymentRequestId" to id,
                                                                "testMode" to com.google.firebase.firestore.FieldValue.delete(),
                                                                "testPaymentRequestId" to com.google.firebase.firestore.FieldValue.delete(),
                                                                "updatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                                                            ))
                                                            tx.delete(db.collection("vip_payment_pending").document(uid))
                                                            tx.update(reqRef, mapOf("status" to "VERIFIED", "adminUid" to operator.uid, "reviewedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp(), "adminNote" to "Pembayaran diverifikasi oleh admin."))
                                                            null
                                                        }.addOnSuccessListener { adminBusy = false; adminItems = adminItems.filterNot { it.first == id }; adminMessage = "VIP berhasil diaktifkan." }
                                                            .addOnFailureListener { e -> adminBusy = false; adminMessage = "Gagal verifikasi: ${e.localizedMessage}" }
                                                    }, enabled = !adminBusy, modifier = Modifier.weight(1f)) { Text(mAsistenUiText("VERIFIKASI", isEnglish), fontSize = 9.sp) }
                                                    OutlinedButton(onClick = {
                                                        val operator = FirebaseAuth.getInstance().currentUser
                                                        if (operator == null || adminBusy) { adminMessage = "Sesi admin tidak tersedia."; return@OutlinedButton }
                                                        adminBusy = true
                                                        val ref = FirebaseFirestore.getInstance().collection("vip_payment_requests").document(id)
                                                        FirebaseFirestore.getInstance().runTransaction { tx ->
                                                            val req = tx.get(ref)
                                                            check(req.exists() && req.getString("status") == "PENDING_REVIEW") { "Permintaan sudah diproses." }
                                                            val paymentUid = req.getString("uid") ?: error("UID pelanggan tidak valid.")
                                                            tx.delete(FirebaseFirestore.getInstance().collection("vip_payment_pending").document(paymentUid))
                                                            tx.update(ref, mapOf("status" to "REJECTED", "adminUid" to operator.uid, "reviewedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp(), "adminNote" to "Pembayaran ditolak oleh admin."))
                                                            null
                                                        }.addOnSuccessListener { adminBusy = false; adminItems = adminItems.filterNot { it.first == id }; adminMessage = "Permintaan ditolak." }
                                                            .addOnFailureListener { e -> adminBusy = false; adminMessage = "Gagal menolak: ${e.localizedMessage}" }
                                                    }, enabled = !adminBusy, modifier = Modifier.weight(1f)) { Text(mAsistenUiText("TOLAK", isEnglish), fontSize = 9.sp) }
                                                }
                                                if (info.contains("Referensi: test", ignoreCase = true)) {
                                                    Text(
                                                        "PERMINTAAN SIMULASI: tidak dapat mengaktifkan VIP. Gunakan transaksi asli yang sudah dibayar dan cocokkan riwayat transaksi QRIS sebelum verifikasi.",
                                                        color = Color(0xFFFFC66D),
                                                        fontSize = 9.sp,
                                                        lineHeight = 13.sp,
                                                        modifier = Modifier.padding(top = 6.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        OutlinedButton(
                            onClick = { showAdminPaymentHistory = !showAdminPaymentHistory },
                            modifier = Modifier.wrapContentWidth(),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Cyan)
                        ) {
                            Text(if (showAdminPaymentHistory) "▲  RIWAYAT PEMBAYARAN" else "▼  RIWAYAT PEMBAYARAN", fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                        if (showAdminPaymentHistory) {
                            if (adminPaymentRows.isEmpty()) {
                                Text("Belum ada riwayat pembayaran.", color = Muted, fontSize = 10.sp)
                            } else {
                                adminPaymentRows.forEach { item ->
                                    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color(0xFF172B42))) {
                                        Text(item, modifier = Modifier.padding(9.dp), color = Color.White, fontSize = 9.sp, lineHeight = 14.sp)
                                    }
                                }
                            }
                        }
                        Text("NOTIFIKASI & JEJAK PERUBAHAN", color = Cyan, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                        if (adminAuditEvents.isEmpty()) {
                            Text("Belum ada perubahan administrasi baru sejak panel admin dibuka.", color = Muted, fontSize = 10.sp)
                        } else {
                            adminAuditEvents.forEach { event ->
                                Row(verticalAlignment = Alignment.Top) {
                                    Text("•", color = Color(0xFFFFC66D), fontSize = 12.sp)
                                    Spacer(Modifier.width(6.dp))
                                    Text(event, color = Color.White, fontSize = 10.sp, lineHeight = 14.sp)
                                }
                            }
                        }
                        if (adminMessage.isNotBlank()) {
                            Text(adminMessage, color = Muted, fontSize = 9.sp)
                        }
                        Text(
                            "Notifikasi dipantau saat akun admin sedang membuka aplikasi. Angka ringkasan dihitung melalui agregasi Firestore.",
                            color = Muted,
                            fontSize = 9.sp,
                            lineHeight = 13.sp
                        )
                    }
                },
                confirmButton = {
                    OutlinedButton(
                        onClick = { showAdminPanel = false },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Cyan)
                    ) {
                        Text("TUTUP PANEL ADMIN", fontWeight = FontWeight.Bold)
                    }
                }
            )
        }
        if (showVipPlus && !isPermanentVip) {
            AlertDialog(
                onDismissRequest = { showVipPlus = false },
                containerColor = Panel,
                title = {
                    Text(
                        "KEANGGOTAAN VIP",
                        color = Cyan,
                        fontWeight = FontWeight.ExtraBold,
                        style = if (isVipPlus) vipTitleStyle else androidx.compose.ui.text.TextStyle.Default
                    )
                },
                text = {
                    Column(
                        modifier = Modifier
                            .heightIn(max = maxHeight * 0.72f)
                            .verticalScroll(rememberScrollState())
                    ) {
                        
                        Text(
                            "Dukungan Anda membantu pengembang terus berinovasi serta mengembangkan fitur dan aplikasi baru.",
                            color = Muted,
                            fontSize = 10.sp,
                            lineHeight = 15.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)
                        )
                        Spacer(Modifier.height(14.dp))
                        if (googleAccountEmail.isBlank()) {
                            Button(onClick = onGoogleSignIn, modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color(0xFF202124))) {
                                Text(mAsistenUiText("G   LANJUTKAN DENGAN GOOGLE", isEnglish), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        if (!showVipPaymentDetails) {
                            Spacer(Modifier.height(15.dp))
                            Spacer(Modifier.height(12.dp))
                            Button(
                                onClick = { showVipPaymentDetails = true },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Navy),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text(
                                    if (isEnglish) "BUY VIP NOW" else "BELI VIP SEKARANG",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                            }
                        }
                        if (showVipPaymentDetails) {
                        Text(mAsistenUiText("PEMBAYARAN QRIS", isEnglish), color = Cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(7.dp))
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            // Elevasi berlapis memberi kesan panel 3D tanpa mengganti warna asli.
                elevation = CardDefaults.cardElevation(
                    defaultElevation = if (isVipPlus) 10.dp else 0.dp,
                    pressedElevation = if (isVipPlus) 14.dp else 0.dp
                ),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF172B42)),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                                Text(mAsistenUiText("QRIS STATIS", isEnglish), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(8.dp))
                                Image(
                                    painter = painterResource(id = R.drawable.qris_m_asisten),
                                    contentDescription = "QRIS M Digi Studio",
                                    modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp).padding(vertical = 4.dp),
                                    contentScale = ContentScale.Fit
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(mAsistenUiText("Nama merchant", isEnglish), color = Muted, fontSize = 10.sp)
                                Text("M Digi Studio", color = Cyan, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold)
                                Spacer(Modifier.height(5.dp))
                                Text(mAsistenUiText("Pindai QRIS dan masukkan nominal tepat Rp75.000.", isEnglish), color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            // Elevasi berlapis memberi kesan panel 3D tanpa mengganti warna asli.
                elevation = CardDefaults.cardElevation(
                    defaultElevation = if (isVipPlus) 10.dp else 0.dp,
                    pressedElevation = if (isVipPlus) 14.dp else 0.dp
                ),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF172B42)),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                Text(mAsistenUiText("BUKTI PEMBAYARAN", isEnglish), color = Cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(4.dp))
                                Text(mAsistenUiText("Setelah mengirim konfirmasi di aplikasi, kirim tangkapan layar atau PDF bukti pembayaran ke m.suara.pintar@gmail.com.", isEnglish), color = Color.White, fontSize = 10.sp, lineHeight = 15.sp)
                            }
                        }
                        Card(
                            Modifier.fillMaxWidth().padding(top = 8.dp),
                            colors = CardDefaults.cardColors(containerColor = Color(0xFF102B3B)),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                Text(mAsistenUiText("INFORMASI AKTIVASI VIP", isEnglish), color = Cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(5.dp))
                                Text(
                                    mAsistenUiText(
                                        "Admin akan memeriksa pembayaran. Jika valid, VIP diaktifkan maksimal 1 x 24 jam setelah verifikasi.",
                                        isEnglish
                                    ),
                                    color = Color.White,
                                    fontSize = 10.sp,
                                    lineHeight = 15.sp
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(
                            value = payerName,
                            onValueChange = { payerName = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(mAsistenUiText("Nama pengirim", isEnglish)) },
                            singleLine = true,
                            enabled = !paymentSubmitting,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Cyan,
                                focusedLabelColor = Cyan,
                                unfocusedBorderColor = Muted,
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White
                            )
                        )
                        Spacer(Modifier.height(7.dp))
                        OutlinedTextField(
                            value = transferReference,
                            onValueChange = { transferReference = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(mAsistenUiText("Catatan (opsional)", isEnglish)) },
                            singleLine = true,
                            enabled = !paymentSubmitting,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Cyan,
                                focusedLabelColor = Cyan,
                                unfocusedBorderColor = Muted,
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White
                            )
                        )
                        Spacer(Modifier.height(10.dp))
                        Button(
                            onClick = {
                                val user = FirebaseAuth.getInstance().currentUser
                                if (user == null) {
                                    paymentSubmitMessage = "Hubungkan akun Google terlebih dahulu."
                                } else if (payerName.trim().length < 2) {
                                    paymentSubmitMessage = "Isi nama pengirim sebelum mengirim konfirmasi."
                                } else if (paymentSubmitting) {
                                    // Abaikan ketukan berulang saat permintaan sedang dikirim.
                                } else {
                                    val amount = 75000
                                    paymentSubmitting = true
                                    paymentSubmitMessage = "Mengirim konfirmasi..."
                                    val request = hashMapOf<String, Any>(
                                        "uid" to user.uid,
                                        "email" to (user.email ?: ""),
                                        "displayName" to (user.displayName ?: ""),
                                        "plan" to selectedVipPlan,
                                        "amountIdr" to amount,
                                        "paymentMethod" to "QRIS_STATIC",
                                        "paymentProvider" to "QRIS",
                                        "merchantName" to "M Digi Studio",
                                        "qrisType" to "STATIC",

                                        
                                        "payerName" to payerName.trim(),
                                        "transferReference" to transferReference.trim(),
                                        "status" to "PENDING_REVIEW",
                                        "createdAt" to FieldValue.serverTimestamp()
                                    )
                                    val db = FirebaseFirestore.getInstance()
                                    val requestRef = db.collection("vip_payment_requests").document()
                                    val pendingRef = db.collection("vip_payment_pending").document(user.uid)
                                    val batch = db.batch()
                                    batch.set(requestRef, request)
                                    batch.set(pendingRef, mapOf(
                                        "uid" to user.uid,
                                        "requestId" to requestRef.id,
                                        "createdAt" to FieldValue.serverTimestamp()
                                    ))
                                    batch.commit()
                                        .addOnSuccessListener {
                                            paymentSubmitting = false
                                            paymentSubmitMessage = "Konfirmasi berhasil dikirim. Status: MENUNGGU VERIFIKASI ADMIN. VIP belum aktif."
                                            MAsistenNotifications.post(
                                                notificationContext,
                                                4400,
                                                "Konfirmasi pembayaran terkirim",
                                                "Konfirmasi pembayaran QRIS Anda sudah diterima dan menunggu pemeriksaan admin. VIP belum aktif."
                                            )
                                            payerName = ""
                                            transferReference = ""
                                        }
                                        .addOnFailureListener { error ->
                                            paymentSubmitting = false
                                            paymentSubmitMessage = "Gagal mengirim konfirmasi: " + (error.localizedMessage ?: "Periksa koneksi dan aturan keamanan peladen.")
                                        }
                                }
                            },
                            enabled = !paymentSubmitting && googleAccountEmail.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Cyan,
                                contentColor = Navy,
                                disabledContainerColor = Color(0xFF26384A),
                                disabledContentColor = Muted
                            )
                        ) {
                            if (paymentSubmitting) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Navy)
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(mAsistenUiText("KIRIM KONFIRMASI PEMBAYARAN", isEnglish), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                        if (paymentSubmitMessage.isNotBlank()) {
                            Spacer(Modifier.height(7.dp))
                            Text(paymentSubmitMessage, color = if (paymentSubmitMessage.contains("berhasil")) Cyan else Muted, fontSize = 10.sp, lineHeight = 15.sp)
                        }
                        }
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = {
                                val user = FirebaseAuth.getInstance().currentUser
                                if (user == null) {
                                    paymentSubmitMessage = "Hubungkan akun Google untuk melihat riwayat."
                                } else if (!historyLoading) {
                                    historyLoading = true
                                    FirebaseFirestore.getInstance()
                                        .collection("vip_payment_requests")
                                        .whereEqualTo("uid", user.uid)
                                        .get()
                                        .addOnSuccessListener { snapshot ->
                                            paymentHistory = snapshot.documents
                                                .sortedByDescending { it.getTimestamp("createdAt")?.seconds ?: 0L }
                                                .map { doc ->
                                                    val plan = doc.getString("plan") ?: "Paket VIP"
                                                    val status = when (doc.getString("status")) {
                                                        "PENDING_REVIEW" -> "MENUNGGU VERIFIKASI"
                                                        "VERIFIED" -> "TERVERIFIKASI"
                                                        "REJECTED" -> "DITOLAK"
                                                        else -> "STATUS TIDAK DIKENAL"
                                                    }
                                                    "${plan.replace("VIP+", "VIP")} • $status"
                                                }
                                            historyLoading = false
                                        }
                                        .addOnFailureListener { error ->
                                            historyLoading = false
                                            paymentSubmitMessage = "Riwayat belum dapat dimuat: " + (error.localizedMessage ?: "Periksa koneksi.")
                                        }
                                }
                            },
                            enabled = !historyLoading && googleAccountEmail.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Cyan)
                        ) {
                            Text(if (historyLoading) "MEMUAT RIWAYAT..." else "RIWAYAT TRANSAKSI", fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                        paymentHistory.forEach { item ->
                            Text(mAsistenUiText("• $item", isEnglish), color = Color.White, fontSize = 10.sp, lineHeight = 15.sp, modifier = Modifier.padding(vertical = 3.dp))
                        }
                        Text(
                            "Pilih paket, bayar Rp75.000 melalui QRIS, isi nama pengirim dan catatan, lalu kirim konfirmasi. VIP aktif setelah pembayaran diverifikasi admin. Jangan masukkan PIN atau OTP.",
                            color = Muted,
                            fontSize = 10.sp,
                            lineHeight = 16.sp
                        )
                    }
                },
                confirmButton = {
                    OutlinedButton(
                        onClick = { showVipPlus = false },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Cyan),
                        border = androidx.compose.foundation.BorderStroke(1.dp, Cyan),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(mAsistenUiText("TUTUP", isEnglish), color = Cyan, fontWeight = FontWeight.Bold)
                    }
                }
            )
        }
    }
}

