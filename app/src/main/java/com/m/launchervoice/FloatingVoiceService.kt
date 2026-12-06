package com.m.launchervoice

import android.app.*
import android.Manifest
import android.content.Context
import android.net.Uri
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.ImageView
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import java.util.Locale
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore

class FloatingVoiceService : Service() {

    companion object {
        const val EXTRA_MODE = "com.m.launchervoice.EXTRA_WIDGET_MODE"
        const val MODE_STANDARD = "standard"
        const val MODE_VIP = "vip"
        const val ACTION_WIDGET_ACTIVE = "com.m.launchervoice.WIDGET_ACTIVE"
    }

    private enum class AppOpenResult {
        OPENED,
        AMBIGUOUS,
        NOT_FOUND,
        VIP_ONLY
    }

    private var vipMode = false
    private var serviceInitialized = false
    private var modeVerificationRequest = 0
    private var membershipListener: com.google.firebase.firestore.ListenerRegistration? = null
    private lateinit var windowManager: WindowManager
    private lateinit var container: FrameLayout
    private lateinit var micButton: View
    private var speechRecognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null
    private var textToSpeechReady = false
    private var vipGreetingPending = false
    private var pendingSpeechResponse: String? = null
    private val handler = Handler(Looper.getMainLooper())
    private var listening = false
    // Maksimal satu sambung ulang otomatis untuk setiap ketukan Mode Standar.
    private var standardServerDisconnectRetries = 0
    private var lastStandardTapAt = 0L
    private var vipWakeLock: android.os.PowerManager.WakeLock? = null
    private var callAudioMonitorRunnable: Runnable? = null
    private var callAudioSuspended = false
    private var vipIdleTimeoutRunnable: Runnable? = null
    private var vipStandbyExpired = false
    private val vipIdleTimeoutMs = 10 * 60 * 1000L
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var audioRouteRestartRunnable: Runnable? = null
    private var recognitionBeepRestoreRunnable: Runnable? = null
    private var systemVolumeBeforeRecognition: Int? = null
    private var deviceMonitorReceiver: BroadcastReceiver? = null
    private var deviceNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var devicePopup: TextView? = null
    private var devicePopupDismiss: Runnable? = null
    private var wasNetworkConnected: Boolean? = null
    private var wasHotBattery = false
    private var lastBatteryWarningLevel = 101
    private var cacheCheckRunnable: Runnable? = null

    private lateinit var layoutParams: WindowManager.LayoutParams

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        registerAudioDeviceMonitoring()
    }

    // Android sendiri memilih mikrofon dan keluaran headset yang aktif.
    // Saat perangkat kabel/Bluetooth/USB berubah, sesi pengenalan suara
    // dibuka ulang agar SpeechRecognizer mengambil rute audio terbaru.
    private fun registerAudioDeviceMonitoring() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || audioDeviceCallback != null) return
        try {
            val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
            val callback = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                    scheduleAudioRouteRefresh()
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                    scheduleAudioRouteRefresh()
                }
            }
            audioDeviceCallback = callback
            audioManager.registerAudioDeviceCallback(callback, handler)
        } catch (_: Exception) {
            audioDeviceCallback = null
        }
    }

    private fun scheduleAudioRouteRefresh() {
        if (!serviceInitialized) return
        audioRouteRestartRunnable?.let { handler.removeCallbacks(it) }
        val refresh = Runnable {
            if (!serviceInitialized || !listening) return@Runnable
            // Simpan status wake-word/perintah yang sedang ditunggu.
            // Jangan mengubah mode Standard/VIP atau status keanggotaan.
            listening = false
            try { speechRecognizer?.cancel() } catch (_: Exception) {}
            try { speechRecognizer?.destroy() } catch (_: Exception) {}
            speechRecognizer = null
            startVoiceRecognition()
        }
        audioRouteRestartRunnable = refresh
        handler.postDelayed(refresh, 900L)
    }

    // Jeda mikrofon hanya ketika sistem masuk mode panggilan telepon atau komunikasi.
    // Mode pemutaran media biasa tidak menghentikan siaga VIP.
    private fun isCallAudioActive(): Boolean {
        return try {
            val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
            when (audioManager.mode) {
                AudioManager.MODE_IN_CALL,
                AudioManager.MODE_IN_COMMUNICATION,
                AudioManager.MODE_RINGTONE -> true
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun cancelVipIdleTimeout() {
        vipIdleTimeoutRunnable?.let { handler.removeCallbacks(it) }
        vipIdleTimeoutRunnable = null
    }

    private fun resetVipIdleTimeout() {
        if (!vipMode || !serviceInitialized) return
        cancelVipIdleTimeout()
        vipStandbyExpired = false
        val timeout = Runnable {
            if (!vipMode || !serviceInitialized) return@Runnable
            if (callAudioSuspended || isCallAudioActive()) {
                resetVipIdleTimeout()
                return@Runnable
            }
            try { speechRecognizer?.cancel() } catch (_: Exception) {}
            try { speechRecognizer?.destroy() } catch (_: Exception) {}
            speechRecognizer = null
            listening = false
            vipStandbyExpired = true
            releaseVipWakeLock()
            showMessage(
                "Mode siaga VIP berhenti otomatis setelah 10 menit tanpa perintah. Ketuk widget untuk mengaktifkan kembali.",
                speak = false
            )
        }
        vipIdleTimeoutRunnable = timeout
        handler.postDelayed(timeout, vipIdleTimeoutMs)
    }

    private fun startCallAudioMonitoring() {
        if (callAudioMonitorRunnable != null) return
        val monitor = object : Runnable {
            override fun run() {
                if (!serviceInitialized || !vipMode) {
                    callAudioMonitorRunnable = null
                    return
                }
                val callActive = isCallAudioActive()
                if (callActive && !callAudioSuspended) {
                    callAudioSuspended = true
                    cancelVipIdleTimeout()
                    try { speechRecognizer?.cancel() } catch (_: Exception) {}
                    try { speechRecognizer?.destroy() } catch (_: Exception) {}
                    speechRecognizer = null
                    listening = false
                    vipGreetingPending = false
                    try { textToSpeech?.stop() } catch (_: Exception) {}
                    showMessage("Siaga suara dijeda selama panggilan.", speak = false)
                } else if (!callActive && callAudioSuspended) {
                    callAudioSuspended = false
                    showMessage("Panggilan berakhir. Ketuk widget VIP untuk memberi perintah.", speak = false)
                }
                handler.postDelayed(this, 1000L)
            }
        }
        callAudioMonitorRunnable = monitor
        handler.post(monitor)
    }

    private fun stopCallAudioMonitoring() {
        callAudioMonitorRunnable?.let { handler.removeCallbacks(it) }
        callAudioMonitorRunnable = null
        callAudioSuspended = false
    }

    private fun unregisterAudioDeviceMonitoring() {
        audioRouteRestartRunnable?.let { handler.removeCallbacks(it) }
        audioRouteRestartRunnable = null
        val callback = audioDeviceCallback ?: return
        try {
            val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
            audioManager.unregisterAudioDeviceCallback(callback)
        } catch (_: Exception) {}
        audioDeviceCallback = null
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        val preferences = getSharedPreferences("m_widget_mode", MODE_PRIVATE)
        val requestedMode = intent?.getStringExtra(EXTRA_MODE)
            ?: preferences.getString("active_mode", MODE_STANDARD)
            ?: MODE_STANDARD

        // Jangan pulihkan mode VIP+ hanya dari preferensi lokal.
        // Setiap aktivasi dan pemulihan service wajib diverifikasi ke Firestore server.
        val verificationId = ++modeVerificationRequest
        if (requestedMode != MODE_VIP) {
            configureMode(false)
            return START_STICKY
        }

        val user = FirebaseAuth.getInstance().currentUser
        if (user == null) {
            configureMode(false)
            return START_STICKY
        }

        // Service memverifikasi klaim admin langsung ke Firebase sebelum mengaktifkan mode VIP+.
        user.getIdToken(true)
            .addOnSuccessListener { token ->
                if (verificationId != modeVerificationRequest) return@addOnSuccessListener
                if (token.claims["admin"] == true) {
                    configureMode(true)
                } else {
                    verifyRegularVip(user.uid, verificationId)
                }
            }
            .addOnFailureListener {
                if (verificationId == modeVerificationRequest) {
                    if (VipEntitlementCache.isAdmin(this, user.uid)) {
                        configureMode(true)
                    } else {
                        verifyRegularVip(user.uid, verificationId)
                    }
                }
            }
        return START_STICKY
    }

    private fun verifyRegularVip(uid: String, verificationId: Int) {
        FirebaseFirestore.getInstance()
            .collection("vip_members")
            .document(uid)
            .get(com.google.firebase.firestore.Source.SERVER)
            .addOnSuccessListener { member ->
                if (verificationId != modeVerificationRequest) return@addOnSuccessListener
                val expiresAt = member.getTimestamp("expiresAt")?.toDate()?.time ?: 0L
                val vipActive = member.getString("membershipStatus") == "ACTIVE" &&
                    (expiresAt == 0L || expiresAt > System.currentTimeMillis())
                VipEntitlementCache.save(this, uid, vipActive, expiresAt, false)
                configureMode(vipActive)
            }
            .addOnFailureListener {
                if (verificationId == modeVerificationRequest) {
                    val cached = VipEntitlementCache.isActive(this, uid)
                    configureMode(cached)
                }
            }
    }

    // Mode Standar dan VIP+ memakai siklus hidup terpisah.
    // Saat paket berubah, seluruh komponen mode lama dihentikan dahulu.
    private fun configureMode(enableVip: Boolean) {
        if (serviceInitialized && vipMode == enableVip) {
            if (::container.isInitialized && container.isAttachedToWindow) {
                notifyWidgetActive()
            }
            return
        }

        if (serviceInitialized) {
            stopCurrentMode()
        }

        vipMode = enableVip
        serviceInitialized = true
        registerAudioDeviceMonitoring()
        getSharedPreferences("m_widget_mode", MODE_PRIVATE)
            .edit().putString("active_mode", if (vipMode) MODE_VIP else MODE_STANDARD).apply()

        // Foreground service menjaga sesi mikrofon tetap berjalan.
        createNotification()
        if (vipMode) {
            acquireVipWakeLock()
            resetVipIdleTimeout()
            startCallAudioMonitoring()
        } else {
            stopCallAudioMonitoring()
            releaseVipWakeLock()
        }
        // Mesin suara dan respons TTS tersedia pada kedua mode.
        initializeVoiceAssistant()
        if (vipMode) {
            watchVipMembership()
            startDeviceMonitoring()
        } else {
            stopDeviceMonitoring()
            membershipListener?.remove()
            membershipListener = null
        }

        createOverlay()
        // VIP kini memakai pola satu ketukan untuk satu perintah seperti Standard.
        // Tidak ada pengenalan suara otomatis saat widget baru diaktifkan.
    }

    // Pemantauan perangkat hanya aktif pada mode VIP. Semua laporan memakai panel overlay sementara.
    private fun showDevicePopup(message: String) {
        if (!vipMode || !Settings.canDrawOverlays(this)) return
        handler.post {
            try {
                val wm = getSystemService(WINDOW_SERVICE) as WindowManager
                devicePopupDismiss?.let { handler.removeCallbacks(it) }
                devicePopup?.let { try { wm.removeView(it) } catch (_: Exception) {} }
                val density = resources.displayMetrics.density
                val panel = TextView(this).apply {
                    text = message
                    textSize = 13f
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    setPadding((18 * density).toInt(), (13 * density).toInt(), (18 * density).toInt(), (13 * density).toInt())
                    background = GradientDrawable().apply {
                        setColor(0xEE173247.toInt())
                        cornerRadius = 16f * density
                        setStroke((1.5f * density).toInt(), 0xFF55CBE5.toInt())
                    }
                    elevation = 18f * density
                }
                val params = WindowManager.LayoutParams(
                    (resources.displayMetrics.widthPixels * 0.88f).toInt(),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = (90 * density).toInt()
                }
                wm.addView(panel, params)
                devicePopup = panel
                val dismiss = Runnable {
                    try { wm.removeView(panel) } catch (_: Exception) {}
                    if (devicePopup === panel) devicePopup = null
                    devicePopupDismiss = null
                }
                devicePopupDismiss = dismiss
                handler.postDelayed(dismiss, 5000L)
            } catch (_: Exception) {}
        }
    }

    private fun startDeviceMonitoring() {
        if (!vipMode) return
        stopDeviceMonitoring()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_BATTERY_CHANGED) {
                    val level = intent.getIntExtra("level", -1)
                    val scale = intent.getIntExtra("scale", 100).coerceAtLeast(1)
                    val percent = if (level >= 0) level * 100 / scale else -1
                    val temperature = intent.getIntExtra("temperature", -1) / 10f
                    if (percent >= 100) {
                        if (lastBatteryWarningLevel != 100) showDevicePopup("Baterai sudah penuh 100%.")
                        lastBatteryWarningLevel = 100
                    } else if (percent in 0..10) {
                        if (lastBatteryWarningLevel > 10) showDevicePopup("Baterai sangat rendah: $percent%. Silakan isi daya.")
                        lastBatteryWarningLevel = 10
                    } else if (percent in 11..20) {
                        if (lastBatteryWarningLevel > 20) showDevicePopup("Baterai mulai sedikit: $percent%. Pertimbangkan mengisi daya.")
                        lastBatteryWarningLevel = 20
                    } else if (percent > 20) {
                        lastBatteryWarningLevel = 101
                    }
                    if (temperature >= 42f && !wasHotBattery) {
                        wasHotBattery = true
                        showDevicePopup("Peringatan: suhu baterai tinggi (" + String.format(Locale.US, "%.1f", temperature) + "°C). Dinginkan HP.")
                    } else if (temperature in 0f..39f && wasHotBattery) {
                        wasHotBattery = false
                        showDevicePopup("Suhu baterai kembali normal (" + String.format(Locale.US, "%.1f", temperature) + "°C).")
                    }
                } else if (intent?.action == Intent.ACTION_BATTERY_LOW) {
                    showDevicePopup("Baterai HP lemah. Silakan isi daya.")
                }
            }
        }
        deviceMonitorReceiver = receiver
        try {
            registerReceiver(receiver, IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_CHANGED)
                addAction(Intent.ACTION_BATTERY_LOW)
            })
        } catch (_: Exception) { deviceMonitorReceiver = null }

        val connectivity = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        try {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val disconnectedBefore = wasNetworkConnected == false
                    wasNetworkConnected = true
                    if (disconnectedBefore) showDevicePopup("Jaringan internet tersambung kembali.")
                }
                override fun onLost(network: Network) {
                    val active = connectivity.activeNetwork
                    val connected = active != null &&
                        connectivity.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
                    val connectedBefore = wasNetworkConnected != false
                    wasNetworkConnected = connected
                    if (connectedBefore && !connected) showDevicePopup("Jaringan internet terputus.")
                }
                override fun onUnavailable() {
                    if (wasNetworkConnected != false) showDevicePopup("Jaringan internet tidak tersedia.")
                    wasNetworkConnected = false
                }
            }
            deviceNetworkCallback = callback
            connectivity.registerDefaultNetworkCallback(callback)
            val active = connectivity.activeNetwork
            wasNetworkConnected = active != null &&
                connectivity.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        } catch (_: Exception) { deviceNetworkCallback = null }

        val cacheCheck = object : Runnable {
            override fun run() {
                if (!vipMode || !serviceInitialized) return
                val bytes = cacheDirectoryBytes(cacheDir) + (externalCacheDir?.let { cacheDirectoryBytes(it) } ?: 0L)
                val megabytes = bytes / (1024L * 1024L)
                val prefs = getSharedPreferences("m_device_monitor", MODE_PRIVATE)
                val lastNotice = prefs.getLong("last_cache_notice", 0L)
                if (megabytes >= 100 && System.currentTimeMillis() - lastNotice >= 24L * 60L * 60L * 1000L) {
                    showDevicePopup("Cache sementara M Asisten menumpuk (" + megabytes + " MB). Periksa penyimpanan HP.")
                    prefs.edit().putLong("last_cache_notice", System.currentTimeMillis()).apply()
                }
                handler.postDelayed(this, 6L * 60L * 60L * 1000L)
            }
        }
        cacheCheckRunnable = cacheCheck
        handler.post(cacheCheck)
    }

    private fun cacheDirectoryBytes(directory: java.io.File): Long {
        return try {
            if (!directory.exists()) return 0L
            directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        } catch (_: Exception) { 0L }
    }

    private fun stopDeviceMonitoring() {
        deviceMonitorReceiver?.let { try { unregisterReceiver(it) } catch (_: Exception) {} }
        deviceMonitorReceiver = null
        deviceNetworkCallback?.let {
            try { (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it) } catch (_: Exception) {}
        }
        deviceNetworkCallback = null
        cacheCheckRunnable?.let { handler.removeCallbacks(it) }
        cacheCheckRunnable = null
        devicePopupDismiss?.let { handler.removeCallbacks(it) }
        devicePopupDismiss = null
        devicePopup?.let {
            try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } catch (_: Exception) {}
        }
        devicePopup = null
        wasNetworkConnected = null
        wasHotBattery = false
        lastBatteryWarningLevel = 101
    }

    private fun acquireVipWakeLock() {
        try {
            val powerManager = getSystemService(POWER_SERVICE) as android.os.PowerManager
            val lock = vipWakeLock ?: powerManager.newWakeLock(
                android.os.PowerManager.PARTIAL_WAKE_LOCK,
                "MAsisten:VipVoiceStandby"
            ).also { vipWakeLock = it }
            if (!lock.isHeld) lock.acquire()
        } catch (_: Exception) {
            showMessage("Mode siaga VIP aktif, tetapi penghemat daya perangkat dapat membatasi mikrofon.")
        }
    }

    private fun releaseVipWakeLock() {
        try {
            vipWakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {}
        vipWakeLock = null
    }

    private fun stopCurrentMode() {
        stopDeviceMonitoring()
        cancelVipIdleTimeout()
        vipStandbyExpired = false
        unregisterAudioDeviceMonitoring()
        stopCallAudioMonitoring()
        releaseVipWakeLock()
        membershipListener?.remove()
        membershipListener = null
        try { speechRecognizer?.cancel() } catch (_: Exception) {}
        try { speechRecognizer?.destroy() } catch (_: Exception) {}
        speechRecognizer = null
        listening = false
        try { textToSpeech?.stop() } catch (_: Exception) {}
        try { textToSpeech?.shutdown() } catch (_: Exception) {}
        textToSpeech = null
        textToSpeechReady = false
        vipGreetingPending = false
        restoreRecognitionStartBeep()
        handler.removeCallbacksAndMessages(null)

        try {
            if (::container.isInitialized && container.isAttachedToWindow) {
                windowManager.removeView(container)
            }
        } catch (_: Exception) {}

        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun watchVipMembership() {
        val user = FirebaseAuth.getInstance().currentUser
        if (user == null) {
            handler.post { configureMode(false) }
            return
        }

        membershipListener?.remove()
        membershipListener = null

        // Admin tidak memerlukan dokumen VIP atau tanggal kedaluwarsa.
        user.getIdToken(true)
            .addOnSuccessListener { token ->
                if (token.claims["admin"] == true) return@addOnSuccessListener
                watchRegularVipMembership(user.uid)
            }
            .addOnFailureListener {
                // Klaim admin yang pernah diverifikasi tetap berlaku dalam masa cache offline.
                if (!VipEntitlementCache.isAdmin(this, user.uid)) {
                    watchRegularVipMembership(user.uid)
                }
            }
    }

    private fun watchRegularVipMembership(uid: String) {
        membershipListener?.remove()
        membershipListener = FirebaseFirestore.getInstance()
            .collection("vip_members")
            .document(uid)
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null) {
                    // Gangguan jaringan bukan bukti bahwa keanggotaan VIP telah berakhir.
                    return@addSnapshotListener
                }

                val expiresAt = snapshot.getTimestamp("expiresAt")?.toDate()?.time ?: 0L
                val vipStillActive = snapshot.getString("membershipStatus") == "ACTIVE" &&
                    (expiresAt == 0L || expiresAt > System.currentTimeMillis())
                if (vipStillActive) {
                    VipEntitlementCache.save(this, uid, true, expiresAt, false)
                } else if (!snapshot.metadata.isFromCache) {
                    // VIP berakhir: hapus hak VIP dan kembali ke mode Standar.
                    VipEntitlementCache.clear(this, uid)
                    handler.post {
                        if (vipMode) configureMode(false)
                    }
                }
            }
    }

    private fun createNotification() {
        MAsistenNotifications.createChannels(this)
        val notification = Notification.Builder(this, MAsistenNotifications.SERVICE_CHANNEL)
            .setContentTitle(if (vipMode) "M Asisten VIP aktif" else "M Asisten aktif")
            .setContentText(if (vipMode) "Mode siaga suara VIP sedang berjalan" else "Widget mikrofon sedang berjalan")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                10,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(10, notification)
        }
    }

    private fun createOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        // Widget Standar tetap memakai mikrofon biru.
        // Widget VIP memakai tulisan VIP+ dengan bingkai emas khusus.
        container = FrameLayout(this).apply {
            setPadding(0, 0, 0, 0)
            background = null
        }

        micButton = TextView(this).apply {
            text = if (vipMode) "VIP" else "🎤"
            textSize = if (vipMode) 13f else 25f
            typeface = if (vipMode) Typeface.create("sans-serif-black", Typeface.BOLD)
                else Typeface.DEFAULT
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            includeFontPadding = false
            setTextColor(if (vipMode) 0xFFFFE6A0.toInt() else Color.WHITE)
            if (vipMode) {
                setShadowLayer(3.5f, 1.5f, 2.5f, 0xFF6B3900.toInt())
            }
            background = if (vipMode) vipWidgetBackground()
                else roundedBackground(0xFF087F9C.toInt(), 100)
            elevation = if (vipMode) 16f else 8f
            setPadding(0, 0, 0, 0)
            setOnClickListener { handleWidgetTap() }
        }

        container.addView(
            micButton,
            FrameLayout.LayoutParams(62, 62, Gravity.CENTER)
        )

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 20
            y = 250
        }

        try {
            windowManager.addView(container, layoutParams)
            enableDragging()
            notifyWidgetActive()
        } catch (e: Exception) {
            stopSelf()
        }
    }

    private fun notifyWidgetActive() {
        sendBroadcast(Intent(ACTION_WIDGET_ACTIVE).setPackage(packageName))
    }

    private fun roundedBackground(color: Int, radius: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius.toFloat()
        }
    }

    private fun vipWidgetFrameBackground(): GradientDrawable {
        return GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFFFFE9A6.toInt(), 0xFFB87916.toInt(), 0xFFFFD76A.toInt())
        ).apply {
            shape = GradientDrawable.OVAL
            setStroke(2, 0xFFFFF4CF.toInt())
        }
    }

    private fun vipBadgeBackground(): GradientDrawable {
        return GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(0xFFFFF1B8.toInt(), 0xFFFFC94A.toInt(), 0xFFB87916.toInt())
        ).apply {
            cornerRadius = 22f
            setStroke(1, 0xFFFFF8DE.toInt())
        }
    }

    private fun vipWidgetBackground(): GradientDrawable {
        return GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFFFFF1BC.toInt(), 0xFFD39A32.toInt(), 0xFF8A5410.toInt())
        ).apply {
            shape = GradientDrawable.OVAL
            setStroke(3, 0xFFFFE8A1.toInt())
        }
    }

    private fun enableDragging() {
    val density = resources.displayMetrics.density
    val closeSizePx = (56f * density).toInt()
    val dismissRadiusPx = 58f * density

    val closeTarget = TextView(this).apply {
    text = "✕"
    textSize = 28f
    gravity = Gravity.CENTER
    setTextColor(Color.WHITE)
    background = roundedBackground(0xFFE53935.toInt(), 100)
    elevation = 20f
    }

    val closeParams = WindowManager.LayoutParams(
    closeSizePx,
    closeSizePx,
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    else
    WindowManager.LayoutParams.TYPE_PHONE,
    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
    PixelFormat.TRANSLUCENT
    ).apply {
    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
    y = 36
    }

    var startX = 0
    var startY = 0
    var touchX = 0f
    var touchY = 0f
    var moved = false
    var targetVisible = false

    fun showTarget() {
    if (targetVisible) return
    try {
    windowManager.addView(closeTarget, closeParams)
    targetVisible = true
    } catch (_: Exception) {}
    }

    fun hideTarget() {
    if (!targetVisible) return
    try {
    windowManager.removeView(closeTarget)
    } catch (_: Exception) {}
    targetVisible = false
    }

    fun handleDrag(event: MotionEvent): Boolean {
    when (event.action) {
  MotionEvent.ACTION_DOWN -> {
      startX = layoutParams.x
      startY = layoutParams.y
      touchX = event.rawX
      touchY = event.rawY
      moved = false
      showTarget()
      return true
  }

  MotionEvent.ACTION_MOVE -> {
      val dx = (event.rawX - touchX).toInt()
      val dy = (event.rawY - touchY).toInt()

      if (kotlin.math.abs(dx) > 8 ||
          kotlin.math.abs(dy) > 8
      ) {
          moved = true
      }

      if (moved) {
          layoutParams.x = (startX + dx).coerceAtLeast(0)
          layoutParams.y = (startY + dy).coerceAtLeast(0)

          try {
              windowManager.updateViewLayout(
                  container,
                  layoutParams
              )
          } catch (_: Exception) {}
      }
      return true
  }

  MotionEvent.ACTION_UP -> {
      val metrics = resources.displayMetrics
      val widgetX = layoutParams.x + container.width / 2
      val widgetY = layoutParams.y + container.height / 2
      val targetX = metrics.widthPixels / 2
      val targetY = metrics.heightPixels - closeParams.y - closeSizePx / 2
      val distanceToCloseTarget = kotlin.math.hypot(
          (widgetX - targetX).toDouble(),
          (widgetY - targetY).toDouble()
      )

      // Area hapus berbentuk lingkaran, lebih luas daripada tombol X.
      // Widget tidak perlu tepat berada di tengah tanda X.
      val dismiss = moved && distanceToCloseTarget <= dismissRadiusPx

      hideTarget()

      if (dismiss) {
          stopSelf()
      } else if (!moved) {
          handleWidgetTap()
      }
      return true
  }

  MotionEvent.ACTION_CANCEL -> {
      hideTarget()
      return true
  }
  }
  return true
  }

  container.setOnTouchListener { _, event ->
  handleDrag(event)
  }

  micButton.setOnTouchListener { _, event ->
  handleDrag(event)
  }
  }

    private fun initializeVoiceAssistant() {
        textToSpeech = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                textToSpeech?.let { engine ->
                    // Ikuti bahasa utama perangkat; gunakan English (US) bila bahasa itu tidak didukung.
                    val preferredLocale = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        resources.configuration.locales[0] ?: Locale.getDefault()
                    } else {
                        @Suppress("DEPRECATION")
                        resources.configuration.locale ?: Locale.getDefault()
                    }
                    engine.setAudioAttributes(
                        android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    val preferredResult = engine.setLanguage(preferredLocale)
                    textToSpeechReady = preferredResult >= TextToSpeech.LANG_AVAILABLE
                    if (!textToSpeechReady) {
                        val fallbackResult = engine.setLanguage(Locale.US)
                        textToSpeechReady = fallbackResult >= TextToSpeech.LANG_AVAILABLE
                    }
                    engine.setPitch(1.08f)
                    engine.setSpeechRate(1.06f)
                    // Hanya satu respons yang boleh diputar saat mesin suara siap.
                    // Respons perintah tertunda diprioritaskan agar tidak bertumpuk
                    // dengan sapaan awal VIP.
                    val pending = pendingSpeechResponse
                    if (pending != null) {
                        pendingSpeechResponse = null
                        vipGreetingPending = false
                        if (textToSpeechReady) {
                            handler.post { speakResponse(pending) }
                        } else {
                            handler.post {
                                showMessage("Text-to-speech tidak tersedia. Silakan periksa paket suara perangkat.")
                                startVoiceRecognition()
                            }
                        }
                    } else if (vipGreetingPending && vipMode) {
                        handler.post {
                            if (vipGreetingPending && vipMode) {
                                vipGreetingPending = false
                                if (textToSpeechReady) {
                                    speakTextThenListen("Hallo kakak, apakah perlu bantuan?")
                                } else {
                                    showMessage("Text-to-speech tidak tersedia. Ketuk widget untuk mencoba lagi.")
                                }
                            }
                        }
                    }
                }
            } else if (vipGreetingPending && vipMode) {
                handler.post {
                    vipGreetingPending = false
                    showMessage("Text-to-speech tidak tersedia. Silakan ucapkan perintah.")
                    startVoiceRecognition()
                }
            }
        }
    }

    private fun handleWidgetTap() {
        if (vipMode) {
            beginVipManualListening()
        } else {
            // Standar: langsung dengarkan satu perintah tanpa sapaan suara.
            beginManualListening()
        }
    }

    private fun beginVipManualListening() {
        // VIP: satu ketukan = satu sapaan dan satu sesi perintah.
        if (listening || !serviceInitialized || !vipMode || callAudioSuspended) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastStandardTapAt < 650L) return
        lastStandardTapAt = now

        resetVipIdleTimeout()
        acquireVipWakeLock()
        try { speechRecognizer?.cancel() } catch (_: Exception) {}
        try { speechRecognizer?.destroy() } catch (_: Exception) {}
        speechRecognizer = null
        listening = false
        vipGreetingPending = false
        textToSpeech?.stop()

        if (textToSpeechReady && textToSpeech != null) {
            speakTextThenListen("Hallo kakak, apakah perlu bantuan?")
        } else {
            vipGreetingPending = true
            showMessage("Menyiapkan sapaan suara...", speak = false)
        }
    }

    private fun beginManualListening() {
        // Satu ketukan hanya boleh membuka satu sesi Standard.
        // Abaikan ketukan berulang saat sesi sedang berjalan atau ketukan ganda
        // yang masuk sangat berdekatan ketika animasi/overlay masih merespons.
        if (listening) return

        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastStandardTapAt < 650L) return
        lastStandardTapAt = now
        standardServerDisconnectRetries = 0
        textToSpeech?.stop()

        // startVoiceRecognition() sendiri membersihkan recognizer lama sebelum
        // membuat sesi baru. Jangan reset listening atau menghancurkannya dua kali.
        startVoiceRecognition()
    }

    private fun speakTextThenListen(message: String) {
        val engine = textToSpeech
        if (textToSpeechReady && engine != null) {
            try {
                showMessage(message, speak = false)
                val utteranceId = "m_voice_prompt_" + System.currentTimeMillis()
                engine.setOnUtteranceProgressListener(
                    object : android.speech.tts.UtteranceProgressListener() {
                        override fun onStart(id: String?) {}
                        override fun onDone(id: String?) {
                            if (id == utteranceId) handler.postAtFrontOfQueue {
                                if (vipMode && serviceInitialized) {
                                    // Mulai sesi mikrofon segera setelah audio sapaan benar-benar selesai.
                                    // Prioritas antrean depan mengurangi jeda akibat antrean UI lain.
                                    startVoiceRecognition()
                                }
                            }
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onError(id: String?) {
                            if (id == utteranceId) handler.postAtFrontOfQueue {
                                if (vipMode && serviceInitialized) {
                                    startVoiceRecognition()
                                }
                            }
                        }
                    }
                )
                val result = engine.speak(
                    message,
                    TextToSpeech.QUEUE_FLUSH,
                    null,
                    utteranceId
                )
                if (result == TextToSpeech.ERROR) startVoiceRecognition()
            } catch (_: Exception) {
                startVoiceRecognition()
            }
        } else {
            showMessage(message)
            startVoiceRecognition()
        }
    }

    // Tahan STREAM_SYSTEM tetap senyap selama SpeechRecognizer aktif.
    // Bunyi awal dan akhir dapat muncul pada waktu berbeda; timer 350 ms sebelumnya terlalu singkat.
    // Hanya STREAM_SYSTEM yang disentuh. Volume media dan dering tidak diubah.
    private fun suppressRecognitionStartBeep() {
        try {
            val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
            if (systemVolumeBeforeRecognition == null) {
                systemVolumeBeforeRecognition =
                    audioManager.getStreamVolume(AudioManager.STREAM_SYSTEM)
            }
            recognitionBeepRestoreRunnable?.let { handler.removeCallbacks(it) }
            recognitionBeepRestoreRunnable = null
            audioManager.setStreamVolume(AudioManager.STREAM_SYSTEM, 0, 0)
        } catch (_: Exception) {
            // Pengenalan suara tetap berjalan jika perangkat menolak perubahan volume sistem.
        }
    }

    // Pulihkan setelah callback terminal, beri jeda singkat agar bunyi penutup ikut teredam.
    private fun scheduleRecognitionBeepRestore(delayMs: Long = 900L) {
        recognitionBeepRestoreRunnable?.let { handler.removeCallbacks(it) }
        val restore = Runnable {
            restoreRecognitionStartBeep()
        }
        recognitionBeepRestoreRunnable = restore
        handler.postDelayed(restore, delayMs)
    }

    private fun restoreRecognitionStartBeep() {
        recognitionBeepRestoreRunnable?.let { handler.removeCallbacks(it) }
        recognitionBeepRestoreRunnable = null
        val previous = systemVolumeBeforeRecognition
        systemVolumeBeforeRecognition = null
        if (previous != null) {
            try {
                val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
                // Jangan menimpa perubahan volume yang dilakukan pengguna selama sesi.
                if (audioManager.getStreamVolume(AudioManager.STREAM_SYSTEM) == 0) {
                    audioManager.setStreamVolume(AudioManager.STREAM_SYSTEM, previous, 0)
                }
            } catch (_: Exception) {}
        }
    }

    private fun startVoiceRecognition() {
        if (listening || !serviceInitialized) return
        if (vipMode && vipStandbyExpired) return
        if (vipMode && (callAudioSuspended || isCallAudioActive())) {
            callAudioSuspended = true
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showMessage("Izin mikrofon diperlukan. Izinkan akses mikrofon untuk M Asisten.")
            return
        }

        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()

            // Gunakan layanan pengenalan suara Android standar. Ini memungkinkan
            // Google Speech Services memakai paket offline bila tersedia dan jaringan
            // bila diperlukan, sehingga tidak gagal hanya karena model offline belum terpasang.
            val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer = recognizer
            recognizer.setRecognitionListener(
                object : RecognitionListener {
                    override fun onReadyForSpeech(params: android.os.Bundle?) {
                        showMessage("Mendengarkan perintah...", speak = false)
                    }

                    override fun onBeginningOfSpeech() {
                        showMessage("Mendengarkan...")
                    }

                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        showMessage("Memproses suara...", speak = false)
                    }

                    override fun onError(error: Int) {
                        // Abaikan callback recognizer lama yang datang terlambat setelah sesi baru dimulai.
                        if (speechRecognizer !== recognizer) return
                        listening = false
                        scheduleRecognitionBeepRestore()
                        // Satu sesi selesai saat terjadi error; ketukan berikutnya memulai sesi baru.
                        // ERROR_SERVER_DISCONNECTED berarti layanan pengenal suara Android
                        // terputus. Lepaskan recognizer yang putus agar ketukan berikutnya
                        // membuat instance baru melalui startVoiceRecognition().
                        if (error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED) {
                            try {
                                recognizer.destroy()
                            } catch (_: Exception) {}
                            if (speechRecognizer === recognizer) {
                                speechRecognizer = null
                            }
                            // Mode Standar mencoba menyambungkan ulang sekali secara otomatis
                            // pada ketukan yang sama, agar pengguna tidak perlu mengetuk dua kali.
                            if (!vipMode && standardServerDisconnectRetries < 1) {
                                standardServerDisconnectRetries++
                                showMessage("Menyambungkan ulang layanan perintah suara...", speak = false)
                                handler.postDelayed({
                                    if (serviceInitialized && !vipMode &&
                                        !listening && speechRecognizer == null
                                    ) {
                                        startVoiceRecognition()
                                    }
                                }, 700L)
                                return
                            }
                        }
                        val detail = when (error) {
                            SpeechRecognizer.ERROR_SERVER_DISCONNECTED ->
                                "Layanan pengenalan suara Android terputus. Ketuk widget lagi untuk menyambungkan ulang."
                            SpeechRecognizer.ERROR_AUDIO -> "Masalah pada input mikrofon. Coba tutup aplikasi lain yang memakai mikrofon."
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Izin mikrofon belum diberikan."
                            SpeechRecognizer.ERROR_NETWORK,
                            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Layanan pengenalan suara tidak terhubung. Periksa internet atau paket suara offline."
                            SpeechRecognizer.ERROR_NO_MATCH,
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Suara tidak tertangkap. Ketuk widget lalu ucapkan perintah dengan jelas."
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Mesin pengenal suara sedang sibuk. Ketuk widget beberapa saat lagi."
                            else -> "Pengenalan suara gagal (kode $error). Ketuk widget untuk mencoba lagi."
                        }
                        showMessage(detail)
                    }

                    override fun onResults(results: android.os.Bundle?) {
                        // Hasil dari sesi lama tidak boleh mengubah tahap sesi yang lebih baru.
                        if (speechRecognizer !== recognizer) return
                        listening = false
                        scheduleRecognitionBeepRestore()
                        val words = results?.getStringArrayList(
                            SpeechRecognizer.RESULTS_RECOGNITION
                        )?.firstOrNull { it.isNotBlank() }

                        // Standard dan VIP sama-sama hanya memproses satu perintah per ketukan.
                        if (!words.isNullOrBlank()) {
                            if (vipMode) resetVipIdleTimeout()
                            showMessage("Perintah: $words", speak = false)
                            executeCommand(words)
                        } else {
                            showMessage("Perintah tidak dikenali. Ketuk widget untuk mencoba lagi.")
                        }
                    }

                    override fun onPartialResults(partialResults: android.os.Bundle?) {
                        val words = partialResults?.getStringArrayList(
                            SpeechRecognizer.RESULTS_RECOGNITION
                        )?.firstOrNull()
                        if (!words.isNullOrBlank()) {
                            showMessage(words, speak = false)
                        }
                    }

                    override fun onEvent(eventType: Int, params: android.os.Bundle?) {}
                }
            )

            val deviceLocale = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                resources.configuration.locales[0] ?: Locale.getDefault()
            } else {
                @Suppress("DEPRECATION")
                resources.configuration.locale ?: Locale.getDefault()
            }
            val deviceLanguageTag = if (deviceLocale.language.equals("id", ignoreCase = true)) {
                "id-ID"
            } else {
                deviceLocale.toLanguageTag().takeIf { it.isNotBlank() } ?: "en-US"
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, deviceLanguageTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, deviceLanguageTag)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                // Beri ruang hening lebih panjang agar akhir ucapan tidak cepat terpotong.
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2200L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1400L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1000L)
                // Ambil beberapa kandidat supaya variasi transkripsi wake word tidak terlewat.
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            }

            listening = true
            suppressRecognitionStartBeep()
            recognizer.startListening(intent)
        } catch (error: Exception) {
            listening = false
            restoreRecognitionStartBeep()
            showMessage("Mesin pengenal suara tidak dapat dimulai: ${error.localizedMessage ?: "periksa layanan Google Speech Services"}.")
        }
    }
    private fun localizeVoiceMessage(message: String): String {
        val language = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            resources.configuration.locales[0]?.language
        } else {
            @Suppress("DEPRECATION")
            resources.configuration.locale?.language
        }
        if (!language.equals("en", ignoreCase = true)) return message

        val exact = mapOf(
            "Silakan berikan perintah." to "Please give a command.",
            "Menyiapkan sapaan suara..." to "Preparing voice greeting...",
            "Menunggu panggilan Hallo M..." to "Waiting for the Hallo M wake word...",
            "Mendengarkan perintah..." to "Listening for a command...",
            "Mendengarkan..." to "Listening...",
            "Memproses suara..." to "Processing speech...",
            "Hallo M terdeteksi. Mode perintah suara aktif." to "Hallo M detected. Voice command mode is active.",
            "Perintah tidak dikenali. Menunggu panggilan Hallo M..." to "Command not recognized. Waiting for the Hallo M wake word...",
            "Mode siaga VIP berhenti otomatis setelah 10 menit tanpa perintah. Ketuk widget untuk mengaktifkan kembali." to "VIP standby stops automatically after 10 minutes without a command. Tap the widget to reactivate it.",
            "Izin mikrofon diperlukan agar mode siaga VIP dapat berjalan." to "Microphone permission is required for VIP standby mode.",
            "Pengenalan suara offline memerlukan Android 12 atau lebih baru pada versi aplikasi ini." to "Offline speech recognition requires Android 12 or later in this app version.",
            "Pengenalan suara offline tidak tersedia. Periksa dukungan layanan suara offline dan paket Bahasa Indonesia di perangkat." to "Offline speech recognition is unavailable. Check offline speech support and the language pack on your device.",
            "Mikrofon atau mesin pengenalan suara offline tidak dapat diaktifkan." to "The microphone or offline speech recognition engine could not be started.",
            "Izin mikrofon belum diberikan" to "Microphone permission has not been granted",
            "Masalah pada input mikrofon" to "Microphone input problem",
            "Suara tidak dikenali. Ketuk widget untuk mencoba lagi." to "Speech was not recognized. Tap the widget to try again.",
            "Membuka pengaturan keyboard perangkat..." to "Opening device keyboard settings...",
            "Membuka pengaturan aksesibilitas perangkat..." to "Opening device accessibility settings...",
            "Saat ini perangkat tidak terhubung ke jaringan." to "The device is currently not connected to a network.",
            "Status koneksi internet tidak dapat dibaca." to "The internet connection status could not be read.",
            "Lama waktu perangkat aktif tidak dapat dibaca." to "The device uptime could not be read.",
            "Informasi perangkat belum dapat dibaca." to "Device information is not available.",
            "Informasi RAM perangkat tidak dapat dibaca." to "Device RAM information could not be read.",
            "Informasi penyimpanan internal tidak dapat dibaca." to "Internal storage information could not be read.",
            "Mode hemat daya sedang aktif." to "Power saving mode is on.",
            "Mode hemat daya sedang tidak aktif." to "Power saving mode is off.",
            "Status mode hemat daya tidak dapat dibaca." to "Power saving mode status could not be read.",
            "Informasi baterai belum tersedia." to "Battery information is not available.",
            "Informasi suhu dan kesehatan baterai tidak dapat dibaca." to "Battery temperature and health information could not be read.",
            "Informasi kelistrikan baterai belum tersedia." to "Battery electrical information is not available.",
            "Tegangan dan arus baterai tidak dapat dibaca." to "Battery voltage and current could not be read.",
            "Sumber pengisian baterai belum dapat dibaca." to "The battery charging source could not be read.",
            "Maaf, sumber pengisian baterai tidak dapat diperiksa." to "Sorry, the battery charging source could not be checked.",
            "Maaf, data kapasitas atau muatan baterai tidak dapat dibaca." to "Sorry, battery capacity or charge data could not be read.",
            "Perangkat tidak menyediakan penghitung energi baterai yang dapat dibaca." to "The device does not provide a readable battery energy counter.",
            "Maaf, informasi energi baterai tidak dapat dibaca." to "Sorry, battery energy information could not be read.",
            "Perangkat tidak menyediakan data jumlah siklus baterai." to "The device does not provide battery cycle count data.",
            "Pembacaan status termal memerlukan Android 10 atau lebih baru." to "Reading thermal status requires Android 10 or later.",
            "Maaf, status termal perangkat tidak dapat dibaca." to "Sorry, the device thermal status could not be read.",
            "Maaf, informasi versi M Asisten tidak dapat dibaca." to "Sorry, the M Asisten app version could not be read.",
            "Android tidak melaporkan keyboard utama yang sedang dipilih." to "Android did not report the currently selected default keyboard.",
            "Maaf, nama keyboard utama tidak dapat dibaca pada perangkat ini." to "Sorry, the default keyboard name could not be read on this device.",
            "Maaf, status keamanan kunci layar tidak dapat dibaca." to "Sorry, screen lock security status could not be read.",
            "Maaf, status sinkronisasi waktu otomatis tidak dapat dibaca." to "Sorry, automatic time synchronization status could not be read.",
            "Maaf, preferensi format jam dan tanggal tidak dapat dibaca." to "Sorry, time and date format preferences could not be read.",
            "Maaf, pengaturan skala animasi tidak dapat dibaca pada perangkat ini." to "Sorry, animation scale settings could not be read on this device.",
            "Maaf, ukuran teks sistem tidak dapat dibaca pada perangkat ini." to "Sorry, system text size could not be read on this device.",
            "Maaf, status opsi pengembang dan USB debugging tidak dapat dibaca." to "Sorry, developer options and USB debugging status could not be read.",
            "Maaf, informasi arsitektur CPU perangkat tidak dapat dibaca." to "Sorry, device CPU architecture information could not be read.",
            "Informasi nomor build tidak tersedia pada perangkat ini." to "Build number information is not available on this device.",
            "Maaf, informasi nomor build Android tidak dapat dibaca." to "Sorry, Android build number information could not be read.",
            "Maaf, informasi bahasa atau zona waktu perangkat tidak dapat dibaca." to "Sorry, device language or time zone information could not be read.",
            "Informasi patch keamanan tidak tersedia pada perangkat ini." to "Security patch information is not available on this device.",
            "Maaf, tanggal patch keamanan Android tidak dapat dibaca." to "Sorry, the Android security patch date could not be read.",
            "Informasi jumlah restart tidak tersedia pada perangkat ini." to "Restart count information is not available on this device.",
            "Jumlah restart memerlukan Android 7.0 atau lebih baru." to "Restart count requires Android 7.0 or later.",
            "Maaf, jumlah restart perangkat tidak dapat dibaca pada perangkat ini." to "Sorry, the device restart count could not be read.",
            "Maaf, lama waktu perangkat menyala tidak dapat dibaca." to "Sorry, device uptime could not be read.",
            "Informasi teknologi atau jenis baterai tidak disediakan oleh perangkat." to "The device does not provide battery technology or type information.",
            "Maaf, informasi jenis baterai tidak dapat dibaca." to "Sorry, battery type information could not be read.",
            "Persentase baterai belum dapat dibaca." to "The battery percentage could not be read.",
            "Maaf, informasi baterai tidak dapat dibaca." to "Sorry, battery information could not be read.",
            "Pemeriksaan status senter memerlukan Android 6 atau lebih baru." to "Checking flashlight status requires Android 6 or later.",
            "Izin kamera diperlukan Android untuk memeriksa status senter." to "Android requires camera permission to check flashlight status.",
            "Senter tidak tersedia pada perangkat ini." to "The flashlight is not available on this device.",
            "Status senter sedang tidak tersedia, mungkin sedang digunakan kamera." to "Flashlight status is currently unavailable; the camera may be using it.",
            "Status senter tidak berhasil dibaca." to "Flashlight status could not be read.",
            "Status senter tidak dapat dibaca pada perangkat ini." to "Flashlight status cannot be read on this device.",
            "Status Bluetooth tidak dapat dibaca pada perangkat ini." to "Bluetooth status cannot be read on this device.",
            "Ucapkan nyalakan senter atau matikan senter" to "Say turn on flashlight or turn off flashlight.",
            "Ucapkan naikkan volume, turunkan volume, atau matikan suara" to "Say increase volume, decrease volume, or mute sound.",
            "Widget mikrofon sedang berjalan" to "The microphone widget is running",
            "Mode siaga VIP aktif, tetapi penghemat daya perangkat dapat membatasi mikrofon." to "VIP standby is active, but the device battery saver may restrict the microphone.",
            "VIP berakhir. Kembali ke sistem Standar." to "VIP has expired. Returning to Standard mode.",
            "Mode Standar hanya menerima satu perintah setiap ketukan widget. Ketuk kembali untuk perintah berikutnya." to "Standard mode accepts one command per widget tap. Tap again for the next command.",
            "Maksimal tiga perintah dalam satu ucapan. Silakan bagi menjadi beberapa ucapan." to "You can give up to three commands in one utterance. Please split them into separate utterances.",
            "Durasi pengingat maksimal tujuh hari." to "The reminder duration cannot exceed seven days.",
            "Waktu pengingat tidak valid. Gunakan format jam 07:30." to "The reminder time is invalid. Use a time such as 07:30.",
            "Sebutkan waktunya, misalnya ingatkan saya 10 menit lagi untuk minum, atau ingatkan saya jam 07:30 untuk rapat." to "Please specify a time, for example: remind me to drink water in 10 minutes, or remind me about a meeting at 07:30.",
            "Durasi timer maksimal tujuh hari." to "The timer duration cannot exceed seven days.",
            "Waktu alarm tidak valid. Gunakan format jam 06:30." to "The alarm time is invalid. Use a time such as 06:30.",
            "Angka perhitungan tidak terbaca." to "The calculation numbers could not be read.",
            "Tidak bisa membagi dengan nol." to "Cannot divide by zero.",
            "Hasil perhitungan terlalu besar." to "The calculation result is too large.",
            "Aplikasi kalkulator tidak ditemukan" to "Calculator app not found.",
            "Aplikasi YouTube tidak ditemukan" to "YouTube app not found.",
            "Membuka aplikasi pesan dengan draf SMS. Periksa nomor dan isi pesan sebelum mengirim." to "Opening the messaging app with an SMS draft. Check the number and message before sending.",
            "Nomor atau isi SMS belum lengkap. Ucapkan: kirim SMS ke nomor, isi pesan." to "The phone number or SMS message is incomplete. Say: send SMS to number, message.",
            "Halaman informasi aplikasi tidak dapat dibuka." to "The app information page could not be opened.",
            "Pengaturan notifikasi aplikasi tidak dapat dibuka." to "The app notification settings could not be opened.",
            "Izin mikrofon untuk M Asisten sudah diberikan." to "Microphone permission has been granted to M Asisten.",
            "Izin mikrofon untuk M Asisten belum diberikan. Fitur perintah suara memerlukan izin ini." to "Microphone permission has not been granted to M Asisten. Voice commands require this permission.",
            "Maaf, status izin mikrofon tidak dapat diperiksa." to "Sorry, microphone permission status could not be checked.",
            "Izin tampil di atas aplikasi untuk M Asisten sudah diberikan. Tombol mengambang dapat ditampilkan." to "Display-over-other-apps permission has been granted to M Asisten. The floating button can be shown.",
            "Izin tampil di atas aplikasi untuk M Asisten belum diberikan. Tombol mengambang memerlukan izin ini." to "Display-over-other-apps permission has not been granted to M Asisten. The floating button requires this permission.",
            "Maaf, status izin tampilan di atas aplikasi tidak dapat diperiksa." to "Sorry, display-over-other-apps permission status could not be checked.",
            "Izin mengubah pengaturan sistem untuk M Asisten sudah diberikan. Pengaturan seperti kecerahan layar dapat diubah." to "Permission to modify system settings has been granted to M Asisten. Settings such as screen brightness can be changed.",
            "Izin mengubah pengaturan sistem untuk M Asisten belum diberikan. Fitur pengaturan seperti kecerahan layar memerlukan izin ini." to "Permission to modify system settings has not been granted to M Asisten. Features such as screen brightness require this permission.",
            "Maaf, status izin mengubah pengaturan sistem tidak dapat diperiksa." to "Sorry, system settings permission status could not be checked.",
            "M Asisten dikecualikan dari optimasi baterai. Sistem tidak menerapkan pembatasan optimasi baterai pada aplikasi ini." to "M Asisten is exempt from battery optimization. The system will not apply battery optimization restrictions to this app.",
            "M Asisten masih mengikuti optimasi baterai Android. Sistem dapat membatasi aktivitas latar belakang aplikasi." to "M Asisten is still subject to Android battery optimization. The system may restrict background activity.",
            "Maaf, status optimasi baterai tidak dapat diperiksa." to "Sorry, battery optimization status could not be checked.",
            "Maaf, status notifikasi aplikasi tidak dapat dibaca." to "Sorry, app notification status could not be read.",
            "Kartu SD eksternal tidak terdeteksi pada perangkat ini." to "No external SD card was detected on this device.",
            "Maaf, status kartu SD tidak dapat diperiksa." to "Sorry, SD card status could not be checked.",
            "Tidak ditemukan sensor utama yang didukung pada perangkat ini." to "No supported primary sensors were found on this device.",
            "Maaf, daftar sensor perangkat tidak dapat dibaca." to "Sorry, the device sensor list could not be read.",
            "Maaf, informasi resolusi layar tidak dapat dibaca." to "Sorry, screen resolution information could not be read.",
            "Maaf, pengaturan waktu layar mati tidak dapat dibaca." to "Sorry, screen timeout settings could not be read.",
            "Maaf, status suara dan getaran tidak dapat dibaca." to "Sorry, sound and vibration status could not be read.",
            "Informasi refresh rate layar tidak tersedia." to "Screen refresh rate information is unavailable.",
            "Maaf, refresh rate layar tidak dapat dibaca." to "Sorry, screen refresh rate could not be read.",
            "Maaf, status rotasi otomatis layar tidak dapat dibaca." to "Sorry, automatic screen rotation status could not be read.",
            "Layanan lokasi perangkat sedang aktif." to "Device location services are on.",
            "Layanan lokasi perangkat sedang nonaktif." to "Device location services are off.",
            "Status layanan lokasi tidak dapat dibaca pada perangkat ini." to "Location services status cannot be read on this device.",
            "Mode pesawat sedang aktif." to "Airplane mode is on.",
            "Mode pesawat sedang nonaktif." to "Airplane mode is off.",
            "Status mode pesawat tidak dapat dibaca pada perangkat ini." to "Airplane mode status cannot be read on this device.",
            "Perangkat ini tidak memiliki fitur NFC." to "This device does not have NFC.",
            "NFC tersedia dan sedang aktif." to "NFC is available and turned on.",
            "NFC tersedia, tetapi sedang nonaktif." to "NFC is available but turned off.",
            "Status NFC tidak dapat dibaca pada perangkat ini." to "NFC status cannot be read on this device.",
            "Belum ada aplikasi yang dapat ditampilkan" to "There are no apps to display yet.",
            "Daftar aplikasi tidak dapat dibaca oleh Android" to "Android could not read the app list.",
            "Aplikasi kamera tidak dapat dibuka" to "The camera app could not be opened.",
            "Aplikasi pesan/SMS tidak dapat dibuka" to "The messaging/SMS app could not be opened.",
            "Pengaturan hotspot tidak dapat dibuka" to "Hotspot settings could not be opened.",
            "Izin perubahan kecerahan tidak dapat dibuka" to "Brightness permission settings could not be opened.",
            "Kecerahan tidak berhasil diubah" to "Brightness could not be changed.",
            "Kecerahan tidak dapat diubah. Periksa izin aplikasi." to "Brightness cannot be changed. Check the app permissions.",
            "Pengaturan tidak dapat dibuka" to "Settings could not be opened.",
            "Aplikasi ini khusus VIP. Hubungkan akun Google dan aktifkan VIP." to "This app is for VIP members only. Connect a Google account and activate VIP.",
            "Aplikasi ini khusus VIP. Aktifkan VIP untuk membukanya." to "This app is for VIP members only. Activate VIP to open it.",
            "Fitur ini khusus VIP. Aktifkan VIP untuk menggunakan kendali Wi-Fi, Bluetooth, hotspot, volume, kecerahan, dan pengaturan ponsel." to "This feature is for VIP members only. Activate VIP to control Wi-Fi, Bluetooth, hotspot, volume, brightness, and phone settings.",
            "Akses VIP belum dapat diverifikasi. Periksa koneksi internet atau status keanggotaan." to "VIP access could not be verified. Check your internet connection or membership status.",
            "Memeriksa akses VIP..." to "Checking VIP access...",
            "Aplikasi tidak dapat dibuka" to "The app could not be opened.",
            "Aplikasi tidak ditemukan" to "App not found.",
            "Izin kamera belum diberikan" to "Camera permission has not been granted.",
            "Senter tidak tersedia" to "Flashlight is unavailable.",
            "Senter tidak dapat digunakan" to "The flashlight cannot be used."
        )

        Regex("^Volume diatur ke (\\d+) persen$").matchEntire(message)?.let {
            return "Volume is set to ${it.groupValues[1]} percent."
        }
        Regex("^Baterai tersisa (\\d+) persen, (.+)\\.$").matchEntire(message)?.let {
            val state = it.groupValues[2]
                .replace("sedang diisi", "charging")
                .replace("tidak sedang diisi", "not charging")
            return "Battery is at ${it.groupValues[1]} percent, $state."
        }
        Regex("^Perangkat sudah aktif selama (.+)\\.$").matchEntire(message)?.let {
            return "The device has been active for ${it.groupValues[1]}."
        }
        Regex("^Perangkat sudah menyala selama (.+) sejak terakhir dinyalakan atau dimulai ulang\\.$").matchEntire(message)?.let {
            return "The device has been powered on for ${it.groupValues[1]} since it was last started or restarted."
        }
        Regex("^Keyboard utama perangkat saat ini adalah (.+)\\.$").matchEntire(message)?.let {
            return "The current default keyboard on this device is ${it.groupValues[1]}."
        }
        Regex("^Status keamanan: (.+)\\. Status saat ini: (.+)\\.$").matchEntire(message)?.let {
            return "Security status: ${it.groupValues[1]}. Current status: ${it.groupValues[2]}."
        }
        Regex("^Format jam perangkat: (.+)\\. Format tanggal: (.+)\\.$").matchEntire(message)?.let {
            return "Device time format: ${it.groupValues[1]}. Date format: ${it.groupValues[2]}."
        }
        Regex("^Patch keamanan Android perangkat ini: (.+)\\.$").matchEntire(message)?.let {
            return "This device's Android security patch: ${it.groupValues[1]}."
        }
        Regex("^Teknologi baterai yang dilaporkan perangkat adalah (.+)\\.$").matchEntire(message)?.let {
            return "The battery technology reported by the device is ${it.groupValues[1]}."
        }
        Regex("^Bluetooth sedang (aktif|nonaktif)\\.$").matchEntire(message)?.let {
            return if (it.groupValues[1] == "aktif") "Bluetooth is on." else "Bluetooth is off."
        }
        Regex("^Jumlah siklus pengisian baterai yang dilaporkan perangkat adalah (\\d+) kali\\.$").matchEntire(message)?.let {
            return "The device reports ${it.groupValues[1]} battery charge cycles."
        }
        Regex("^Android mencatat perangkat sudah melakukan boot atau restart sebanyak (\\d+) kali sejak reset pabrik\\.$").matchEntire(message)?.let {
            return "Android reports that this device has booted or restarted ${it.groupValues[1]} times since the factory reset."
        }
        Regex("^Ukuran teks sistem saat ini (\\d+) persen, (.+)\\.$").matchEntire(message)?.let {
            return "The current system text size is ${it.groupValues[1]} percent, ${it.groupValues[2]}."
        }
        Regex("^Informasi (.+) tidak dapat dibaca\\.$").matchEntire(message)?.let {
            return "The ${it.groupValues[1]} information could not be read."
        }

        Regex("^Membuka pencarian peta untuk (.+)\\.$").matchEntire(message)?.let {
            return "Opening map search for ${it.groupValues[1]}."
        }
        exact[message]?.let { return it }
        if (message.startsWith("Perintah: ")) return "Command: " + message.removePrefix("Perintah: ")
        if (message.startsWith("Pengenalan suara gagal (kode ")) {
            return message.replace("Pengenalan suara gagal (kode ", "Speech recognition failed (code ")
                .replace("). Ketuk widget untuk mencoba lagi.", "). Tap the widget to try again.")
        }
        if (message.startsWith("Menjalankan ") && message.endsWith(" perintah secara berurutan.")) {
            return message.replace("Menjalankan ", "Running ")
                .replace(" perintah secara berurutan.", " commands in sequence.")
        }
        return message
    }

    private fun showMessage(message: String, speak: Boolean = true) {
        handler.post {
            val localizedMessage = localizeVoiceMessage(message)
            // Simpan pesan terakhir agar tetap terlihat saat layar utama dibuka kembali.
            getSharedPreferences("m_voice_status", MODE_PRIVATE)
                .edit()
                .putString("latest_message", localizedMessage)
                .apply()
            // Widget tidak menampilkan teks; pesan dikirim ke layar utama aplikasi.
            sendBroadcast(
                Intent("com.m.launchervoice.VOICE_MESSAGE")
                    .setPackage(packageName)
                    .putExtra("message", localizedMessage)
            )
            if (speak && shouldSpeakResponse(localizedMessage)) {
                speakResponse(localizedMessage)
            }
        }
    }

    private fun shouldSpeakResponse(message: String): Boolean {
        val value = message.trim()
        if (value.isBlank()) return false
        val lower = value.lowercase(Locale("id", "ID"))
        return !lower.startsWith("perintah:") &&
            lower != "mendengarkan..." &&
            lower != "memproses suara..." &&
            !lower.startsWith("memeriksa akses vip+") &&
            !lower.startsWith("menyiapkan sapaan suara") &&
            !lower.startsWith("aplikasi vip+ sedang diperiksa")
    }

    private fun speakResponse(message: String) {
        val engine = textToSpeech
        if (!textToSpeechReady || engine == null) {
            pendingSpeechResponse = message
            return
        }
        try {
            val utteranceId = "m_voice_response_" + System.currentTimeMillis()
            val result = engine.speak(
                message,
                TextToSpeech.QUEUE_FLUSH,
                null,
                utteranceId
            )
            if (result == TextToSpeech.ERROR) {
                pendingSpeechResponse = message
                showMessage(
                    "Balasan suara tidak dapat diputar. Periksa mesin Text-to-Speech dan volume media perangkat.",
                    speak = false
                )
            }
        } catch (_: Exception) {
            pendingSpeechResponse = message
        }
    }

    private fun normalizeEnglishCommand(command: String): String {
        val value = command.lowercase(Locale.US)
            .replace(Regex("[^\\p{L}\\p{N}+ ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val rules = listOf(
            Regex("^(please )?(show|list)( me)? (all )?(installed )?(apps|applications)( please)?$") to "daftar aplikasi",
            Regex("^(what time is it|tell me the time|current time|time now)$") to "jam berapa",
            Regex("^(what is the date|what is today s date|today s date|what day is it|what date is it)$") to "tanggal hari ini",
            Regex("^(turn on|switch on|enable) (the )?(flashlight|torch)$") to "nyalakan senter",
            Regex("^(turn off|switch off|disable) (the )?(flashlight|torch)$") to "matikan senter",
            Regex("^(increase|raise|turn up) (the )?volume$") to "naikkan volume",
            Regex("^(decrease|lower|turn down) (the )?volume$") to "turunkan volume",
            Regex("^(mute|silence) (the )?(phone|sound|volume)$") to "matikan suara",
            Regex("^(increase|raise|brighten) (the )?screen brightness$") to "naikkan kecerahan layar",
            Regex("^(decrease|lower|dim) (the )?screen brightness$") to "turunkan kecerahan layar",
            Regex("^(battery status|battery level|how much battery is left|how much battery do i have)$") to "status baterai",
            Regex("^(internet status|network status|is the internet connected)$") to "status jaringan",
            Regex("^(show|list) (my )?(apps|applications)$") to "daftar aplikasi",
            Regex("^(open|launch|start) (the )?(settings|setting)$") to "pengaturan",
            Regex("^(open|launch|start) (the )?camera$") to "kamera",
            Regex("^(open|launch|start) (the )?(gallery|photos)$") to "galeri",
            Regex("^(open|launch|start) (the )?calculator$") to "kalkulator",
            Regex("^(open|launch|start) (the )?contacts$") to "kontak",
            Regex("^(open|launch|start) (the )?(messages|messaging|sms)$") to "pesan",
            Regex("^(open|launch|start) (the )?(phone|dialer)$") to "telepon",
            Regex("^(open|launch|start) (the )?calendar$") to "kalender",
            Regex("^(open|launch|start) (the )?alarm$") to "alarm",
            Regex("^(open|launch|start) (the )?timer$") to "timer",
            Regex("^(open|launch|start) (the )?(wi fi|wifi) settings$") to "wifi",
            Regex("^(open|launch|start) (the )?bluetooth settings$") to "bluetooth",
            Regex("^(open|launch|start) (the )?location settings$") to "pengaturan lokasi",
            Regex("^(open|launch|start) (the )?accessibility settings$") to "pengaturan aksesibilitas",
            Regex("^(open|launch|start) (the )?keyboard settings$") to "pengaturan keyboard",
            Regex("^(open|launch|start) (the )?accounts settings$") to "pengaturan akun",
            Regex("^(open|launch|start) (the )?sound settings$") to "buka pengaturan suara",
            Regex("^(open|launch|start) (the )?(display|screen) settings$") to "buka pengaturan tampilan",
            Regex("^(open|launch|start) (the )?(app management|manage apps|installed apps settings)$") to "buka kelola aplikasi",
            Regex("^(open|launch|start) (the )?security settings$") to "buka pengaturan keamanan",
            Regex("^(open|launch|start) (the )?usage access settings$") to "buka akses penggunaan aplikasi",
            Regex("^(open|launch|start) (the )?data usage settings$") to "buka penggunaan data",
            Regex("^(open|launch|start) (the )?privacy settings$") to "buka pengaturan privasi",
            Regex("^(open|launch|start) (the )?date and time settings$") to "buka pengaturan tanggal dan waktu",
            Regex("^(open|launch|start) (the )?storage settings$") to "buka pengaturan penyimpanan",
            Regex("^(open|launch|start) (the )?nfc settings$") to "buka pengaturan nfc",
            Regex("^(open|launch|start) (the )?(developer options|developer settings)$") to "buka opsi pengembang",
            Regex("^(open|launch|start) (the )?about phone$") to "buka tentang ponsel",
            Regex("^(open|launch|start) (the )?notification settings$") to "buka pengaturan notifikasi aplikasi m",
            Regex("^(open|launch|start) (the )?app info$") to "buka info aplikasi m",
            Regex("^(open|launch|start) (the )?hotspot settings$") to "hotspot",
            Regex("^(open|launch|start) (the )?airplane mode settings$") to "mode pesawat",
            Regex("^(phone information|device information|phone model|what is my phone model)$") to "info hp",
            Regex("^(what language is my phone|phone language|device language|system language)$") to "bahasa perangkat"
        )
        val navigationCommand = Regex("^(navigate to|directions to|route to|take me to) (.+)$").matchEntire(value)
        if (navigationCommand != null) return "navigasi ke " + navigationCommand.groupValues[2]
        val appCommand = Regex("^(open|launch|start) (the )?(whatsapp|instagram|facebook|youtube|chrome|gmail|tiktok|telegram|spotify)$").matchEntire(value)
        if (appCommand != null) return "buka " + appCommand.groupValues[3]
        for ((pattern, replacement) in rules) {
            if (pattern.matches(value)) return replacement
        }
        return command
    }

    private fun executeCommand(command: String) {
        // Pisahkan perintah berantai hanya pada penghubung urutan yang jelas.
        val sequenceParts = command
            .split(Regex("\\s+(?:lalu|kemudian|setelah itu|then|and then)\\s+", RegexOption.IGNORE_CASE))
            .map { it.trim() }
            .filter { it.isNotBlank() }

        if (sequenceParts.size > 1) {
            showMessage("Satu ketukan widget hanya menerima satu perintah. Silakan ketuk kembali untuk perintah berikutnya.")
            return
        }

        var text = normalizeEnglishCommand(command).lowercase(Locale("id", "ID"))
            .replace(Regex("[^\\p{L}\\p{N}+ ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        // Terima pembuka kalimat sopan/formal maupun percakapan sehari-hari.
        // Pengulangan prefix ditangani agar "tolong bisa bukakan..." tetap dikenali.
        val politePrefixes = listOf(
            "tolong ", "mohon ", "silakan ", "silahkan ", "please ",
            "coba ", "bisa ", "boleh ", "permisi ", "mas ", "pak "
        )
        while (true) {
            val prefix = politePrefixes.firstOrNull { text.startsWith(it) } ?: break
            text = text.removePrefix(prefix).trim()
        }
        // Partikel percakapan di akhir kalimat tidak mengubah maksud perintah.
        val casualEndings = setOf("dong", "ya", "deh", "nih", "sih", "lah", "please")
        while (true) {
            val lastWord = text.substringAfterLast(' ', text)
            if (lastWord !in casualEndings || text == lastWord) break
            text = text.substringBeforeLast(' ').trim()
        }

        // Padanan bahasa gaul/sehari-hari dan bentuk formal ke kata kerja inti.
        // Berlaku sebelum dispatcher agar konsisten pada seluruh kelompok fitur.
        text = text
            .replace(Regex("\\b(nyalain|hidupin|idupin|nyalakanlah)\\b"), "nyalakan")
            .replace(Regex("\\b(matiin|matikanlah|padamin|padamkanlah)\\b"), "matikan")
            .replace(Regex("\\b(nonaktifin|nonaktifkanlah)\\b"), "nonaktifkan")
            .replace(Regex("\\b(aktifin|aktifkanlah)\\b"), "aktifkan")
            .replace(Regex("\\b(bukain|bukakan|bukakanlah)\\b"), "buka")
            .replace(Regex("\\b(naikin|besarin|gedein|kerasin|tinggiin)\\b"), "naikkan")
            .replace(Regex("\\b(turunin|kecilin|pelanin|rendahin)\\b"), "turunkan")
            .replace(Regex("\\b(terangin|cerahkan)\\b"), "terang")
            .replace(Regex("\\b(gelapin|redupkan)\\b"), "redup")
            .replace(Regex("\\b(liatin|lihatkanlah)\\b"), "lihat")
            .replace(Regex("\\b(tampilin|tampilkanlah)\\b"), "tampilkan")
            .replace(Regex("\\b(tunjukin|tunjukkanlah)\\b"), "tunjukkan")
            .replace(Regex("\\b(cariin|carikanlah)\\b"), "cari")
            .replace(Regex("\\b(periksain|periksalah)\\b"), "periksa")
            .replace(Regex("\\b(batre|batere|batrei)\\b"), "baterai")
            .replace(Regex("\\b(hape|handphone)\\b"), "hp")
            .replace(Regex("\\s+"), " ")
            .trim()

        // Mode Standar dibatasi hanya untuk membuka aplikasi bawaan HP.
        // Semua perintah isi aplikasi, navigasi, pencarian, kontrol perangkat,
        // pembacaan informasi, dan tindakan lanjutan hanya diproses pada mode VIP.
        if (!vipMode) {
            val simpleOpen = Regex(
                "^(?:buka|bukakan|jalankan|open|launch|start)\\s+(?:aplikasi\\s+)?(.+)$"
            ).matchEntire(text)?.groupValues?.get(1)?.trim()

            if (simpleOpen.isNullOrBlank()) {
                showMessage("Aktifkan VIP untuk membukanya.")
                return
            }

            // Perintah pengaturan dan kendali perangkat merupakan fitur VIP,
            // bukan nama aplikasi bawaan yang perlu dicari.
            val vipOnlyOpenTargets = setOf(
                "pengaturan", "settings", "wifi", "wi fi", "pengaturan wifi",
                "pengaturan wi fi", "bluetooth", "pengaturan bluetooth",
                "hotspot", "hotspot seluler", "mode pesawat", "pengaturan lokasi",
                "pengaturan suara", "pengaturan tampilan", "pengaturan keyboard",
                "pengaturan akun", "pengaturan aksesibilitas", "pengaturan keamanan",
                "pengaturan privasi", "pengaturan notifikasi", "pengaturan penyimpanan",
                "pengaturan tanggal dan waktu", "pengaturan nfc", "opsi pengembang",
                "tentang ponsel", "info hp", "kelola aplikasi", "penggunaan data",
                "akses penggunaan aplikasi", "timer",
                "wa", "w a", "whatsapp", "whats app"
            )
            if (simpleOpen in vipOnlyOpenTargets) {
                showMessage("Aktifkan VIP untuk membukanya.")
                return
            }

            val builtInAliases = mapOf(
                "telepon" to arrayOf("Telepon", "Phone", "Dialer"),
                "panggilan" to arrayOf("Telepon", "Phone", "Dialer"),
                "kamera" to arrayOf("Kamera", "Camera"),
                "galeri" to arrayOf("Galeri", "Gallery", "Photos", "Foto"),
                "foto" to arrayOf("Galeri", "Gallery", "Photos"),
                "kalkulator" to arrayOf("Kalkulator", "Calculator"),
                "kontak" to arrayOf("Kontak", "Contacts"),
                "pesan" to arrayOf("Pesan", "Messages", "Messaging", "SMS"),
                "sms" to arrayOf("Pesan", "Messages", "Messaging", "SMS"),
                "kalender" to arrayOf("Kalender", "Calendar"),
                "alarm" to arrayOf("Jam", "Clock"),
                "jam" to arrayOf("Jam", "Clock"),
                "browser" to arrayOf("Browser", "Peramban"),
                "peramban" to arrayOf("Browser", "Peramban"),
                "google maps" to arrayOf("Google Maps", "Maps"),
                "maps" to arrayOf("Google Maps", "Maps"),
                "youtube" to arrayOf("YouTube")
            )
            val names = builtInAliases[simpleOpen] ?: arrayOf(simpleOpen)
            when (openAppByName(*names)) {
                AppOpenResult.OPENED -> showMessage("Membuka aplikasi bawaan $simpleOpen.")
                AppOpenResult.AMBIGUOUS -> Unit
                AppOpenResult.NOT_FOUND -> showMessage("Aplikasi bawaan $simpleOpen tidak ditemukan atau tidak tersedia pada perangkat ini.")
                AppOpenResult.VIP_ONLY -> showMessage("Aktifkan VIP untuk membukanya.")
            }
            return
        }

        // Pertanyaan bantuan VIP: jelaskan kalimat suara yang benar untuk membuka aplikasi
        // atau fitur yang didukung. Jangan mengeksekusi pembukaan aplikasi saat pengguna bertanya.
        val commandHelpTarget = Regex(
            "^(?:apa )?(?:perintah|ucapan|kalimat)(?: yang harus saya ucapkan)?(?: untuk)? (?:membuka|buka) (.+)$"
        ).matchEntire(text)?.groupValues?.get(1)?.trim()
            ?: Regex(
                "^(?:bagaimana|gimana) (?:cara )?(?:membuka|buka) (.+)$"
            ).matchEntire(text)?.groupValues?.get(1)?.trim()

        if (!commandHelpTarget.isNullOrBlank()) {
            val featureInApp = Regex(
                "^(?:fitur )?(.+?) di (?:dalam )?aplikasi (.+)$"
            ).matchEntire(commandHelpTarget)

            if (featureInApp != null) {
                val feature = featureInApp.groupValues[1].trim()
                val app = featureInApp.groupValues[2].trim()
                val normalizedApp = normalizeAppName(app)
                if ((normalizedApp == "whatsapp" || normalizedApp == "wa") &&
                    (feature.contains("chat") || feature.contains("pesan") ||
                     feature.contains("percakapan") || feature.contains("kontak"))
                ) {
                    showMessage(
                        "Untuk membuka chat WhatsApp dengan seseorang, ucapkan: Buka WhatsApp diikuti nama kontak. Contoh: Buka WhatsApp Haryanto."
                    )
                } else {
                    showMessage(
                        "Untuk membuka aplikasi $app, ucapkan: Buka $app. Membuka fitur $feature secara langsung di dalam aplikasi tersebut belum didukung. Setelah aplikasinya terbuka, pilih fiturnya secara manual."
                    )
                }
            } else {
                val target = commandHelpTarget
                    .removePrefix("aplikasi ")
                    .removePrefix("fitur ")
                    .trim()
                val normalizedTarget = normalizeAppName(target)
                when {
                    normalizedTarget == "wa" || normalizedTarget == "w a" ||
                        normalizedTarget == "whatsapp" || normalizedTarget == "whats app" ->
                        showMessage(
                            "Untuk membuka WhatsApp, ucapkan: Buka WhatsApp. Untuk membuka chat, ucapkan: Buka WhatsApp diikuti nama kontak. Contoh: Buka WhatsApp Haryanto."
                        )
                    normalizedTarget.contains("google maps") ||
                        normalizedTarget == "maps" || normalizedTarget == "peta" ->
                        showMessage(
                            "Untuk membuka Google Maps, ucapkan: Buka Google Maps. Untuk meminta rute, ucapkan: Navigasi ke diikuti nama tujuan, lalu pilih jenis kendaraan."
                        )
                    else ->
                        showMessage(
                            "Untuk membuka $target, ucapkan: Buka $target."
                        )
                }
            }
            return
        }

        // Alur navigasi resmi Google Maps: tujuan ditetapkan dahulu, lalu pengguna memilih moda.
        val navigationPrefs = getSharedPreferences("m_google_maps_navigation", MODE_PRIVATE)
        val pendingNavigationDestination = navigationPrefs.getString("pending_destination", null)
        if (!pendingNavigationDestination.isNullOrBlank()) {
            val vehicleMode = when {
                Regex("\\b(mobil|roda empat|kendaraan roda empat)\\b").containsMatchIn(text) -> "driving"
                Regex("\\b(sepeda motor|motor|roda dua|kendaraan roda dua)\\b").containsMatchIn(text) -> "two-wheeler"
                Regex("\\b(jalan kaki|berjalan kaki|jalan saja|jalan aja|berjalan|jalan)\\b").containsMatchIn(text) -> "walking"
                Regex("\\b(sepeda|bersepeda)\\b").containsMatchIn(text) -> "bicycling"
                Regex("\\b(batal|batalkan|batalin|tidak jadi|gak jadi|enggak jadi|nggak jadi|ga jadi)\\b").containsMatchIn(text) -> "cancel"
                else -> null
            }
            if (vehicleMode == "cancel") {
                navigationPrefs.edit().remove("pending_destination").apply()
                showMessage("Navigasi dibatalkan.")
                return
            }
            if (vehicleMode == null) {
                showMessage("Silakan jawab kendaraan yang digunakan: mobil, sepeda motor, jalan kaki, atau sepeda. Ucapkan batal jika ingin membatalkan.")
                return
            }
            navigationPrefs.edit().remove("pending_destination").apply()
            val directionsUri = Uri.parse(
                "https://www.google.com/maps/dir/?api=1&destination=${Uri.encode(pendingNavigationDestination)}&travelmode=$vehicleMode"
            )
            val directionsIntent = Intent(Intent.ACTION_VIEW, directionsUri).apply {
                setPackage("com.google.android.apps.maps")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                if (directionsIntent.resolveActivity(packageManager) == null) {
                    showMessage("Aplikasi Google Maps tidak ditemukan. Navigasi tidak dialihkan ke aplikasi peta lain.")
                } else {
                    startActivity(directionsIntent)
                    showMessage("Membuka rute Google Maps menuju $pendingNavigationDestination. Ikuti informasi jarak, waktu, dan petunjuk perjalanan yang ditampilkan Google Maps.")
                }
            } catch (_: Exception) {
                showMessage("Google Maps tidak dapat dibuka. Tidak ada layanan peta lain yang digunakan.")
            }
            return
        }

        // Perintah navigasi tujuan tertentu. Google Maps menjadi satu-satunya penyedia rute.
        val navigationDestination = Regex(
            "^(?:navigasi ke|navigasikan ke|rute ke|cari rute ke|carikan rute ke|arah ke|arahkan saya ke|arahkan saya menuju|antar saya ke|antarkan saya ke|bawa saya ke|bawa aku ke|tolong antar saya ke|tunjukkan rute ke|tunjukkan jalan ke|buka rute ke|pergi ke|mau ke|saya mau ke|aku mau ke)\\s+(.+)$"
        ).matchEntire(text)?.groupValues?.get(1)?.trim()
        if (!navigationDestination.isNullOrBlank()) {
            navigationPrefs.edit().putString("pending_destination", navigationDestination).apply()
            showMessage("Tujuan $navigationDestination. Anda menggunakan kendaraan apa: mobil, sepeda motor, jalan kaki, atau sepeda?")
            return
        }

        // Perintah chat aplikasi lain: akses dibatasi VIP melalui launchVipApp().
        val otherMessagingCommand = Regex(
            "^(?:(?:buka|bukakan|jalankan)\\s+)?(?:aplikasi\\s+)?(telegram|messenger|facebook messenger|signal|line|viber)(?:\\s*(?:chat|percakapan|pesan))?\\s*(?:(?:dengan|ke|kontak)\\s*)?(.+)$"
        ).matchEntire(text)
        if (otherMessagingCommand != null) {
            val appName = otherMessagingCommand.groupValues[1].trim()
            val contactName = otherMessagingCommand.groupValues[2].trim()
            if (contactName.isNotBlank()) {
                val contactIntent = Intent(this, MessagingContactActivity::class.java).apply {
                    putExtra(MessagingContactActivity.EXTRA_CONTACT_NAME, contactName)
                    putExtra(MessagingContactActivity.EXTRA_APP_NAME, appName)
                }
                launchVipApp(contactIntent)
                return
            }
        }

        // Tangani WhatsApp sebelum pencarian aplikasi umum.
        // Toleransi variasi ucapan: "buka wa Haryanto", "buka whatsapp Haryanto",
        // "buka WA dengan Haryanto", serta hasil ASR yang merapatkan kata.
        val explicitWhatsAppContact = Regex(
            "^(?:(?:buka|bukakan|jalankan)\\s+)?(?:aplikasi\\s+)?(?:whatsapp|whats\\s*app|w\\s*a|wa)(?:\\s*(?:chat|percakapan|pesan))?\\s*(?:(?:dengan|ke|kontak)\\s*)?(.+)$"
        ).matchEntire(text)?.groupValues?.get(1)

        // Beberapa mesin dikte mengubah ucapan "buka WA, Bang Haryanto"
        // menjadi "buka aplikasi Bang Haryanto". Kenali bentuk sapaan ini
        // sebagai nama kontak WhatsApp, bukan nama aplikasi Android.
        val dictatedHonorificContact = Regex(
            "^(?:buka|bukakan)\\s+aplikasi\\s+(?:bang|pak|mas)\\s+(.+)$"
        ).matchEntire(text)?.groupValues?.get(1)

        val whatsappContact = (explicitWhatsAppContact ?: dictatedHonorificContact)
            ?.trim()
            ?.replace(Regex("^(?:(?:bernama|atas nama)\\s+|(?:bang|pak|mas)\\s+)"), "")
            ?.trim()

        if (!whatsappContact.isNullOrBlank()) {
            val contactIntent = Intent(this, WhatsAppContactActivity::class.java).apply {
                putExtra(WhatsAppContactActivity.EXTRA_CONTACT_NAME, whatsappContact)
            }
            launchVipApp(contactIntent)
            return
        }

        val requestsWhatsApp = text == "wa" || text == "w a" || text == "whatsapp" ||
            text == "buka wa" || text == "buka w a" || text == "buka whatsapp" ||
            text == "buka whats app" || text == "buka aplikasi wa" ||
            text == "buka aplikasi whatsapp" || text == "bukakan wa" ||
            text == "bukakan whatsapp" || text == "jalankan whatsapp"
        if (requestsWhatsApp) {
            if (!vipMode) {
                showMessage("Aktifkan VIP untuk membukanya.")
                return
            }
            when (openAppByName("WhatsApp")) {
                AppOpenResult.OPENED -> showMessage("WhatsApp dibuka.")
                AppOpenResult.NOT_FOUND -> showMessage("WhatsApp tidak ditemukan. Pastikan aplikasinya terpasang.")
                AppOpenResult.AMBIGUOUS -> Unit
                AppOpenResult.VIP_ONLY -> showMessage("Aktifkan VIP untuk membukanya.")
            }
            return
        }

        // Fasilitas kendali perangkat tertentu hanya tersedia untuk anggota VIP.
        // Pemeriksaan dilakukan sebelum seluruh dispatcher agar semua variasi ucapan
        // dan jalur perintah mendapat pembatasan yang sama.
        val asksVolumeControl = text.contains("volume") ||
            (text.contains("suara") && (
                text.contains("naik") || text.contains("turun") ||
                text.contains("besar") || text.contains("kecil") ||
                text.contains("keras") || text.contains("tambah") ||
                text.contains("kurangi") || text.contains("diam") ||
                text.contains("mute") || text.contains("silence") ||
                text.contains("matikan") || text.contains("persen") ||
                text.contains("pengaturan") || text.contains("audio") ||
                text.contains("nada dering")
            ))
        val asksPhoneSettings =
            text.contains("pengaturan") || text.contains("setelan") ||
            text.contains("settings") || text.contains("phone settings") ||
            text.contains("aksesibilitas") ||
            (text.contains("keyboard") && !(
                text.contains("nama keyboard") || text.contains("keyboard utama") ||
                text.contains("keyboard default") || text.contains("keyboard yang digunakan") ||
                text.contains("cek keyboard") || text == "default keyboard"
            )) ||
            (text.contains("papan ketik") && !text.contains("papan ketik hp")) ||
            text == "akun" || text == "atur akun" || text == "buka akun" ||
            text == "lokasi" || text == "atur lokasi" || text == "buka lokasi" ||
            text == "gps" || text == "buka gps" || text == "location" ||
            text == "buka opsi pengembang" || text == "opsi pengembang" ||
            text == "buka mode developer" || text == "mode developer" ||
            text == "developer options hp" ||
            text == "buka tentang ponsel" || text == "tentang ponsel" ||
            text == "tentang hp" || text == "about phone" ||
            text == "buka info perangkat" ||
            text == "buka kelola aplikasi" || text == "kelola aplikasi" ||
            text == "atur aplikasi terpasang" || text == "pengelolaan aplikasi hp" ||
            text == "manajemen aplikasi hp" || text == "atur tampilan hp" ||
            text == "buka daftar aplikasi terpasang" ||
            text.contains("penggunaan data") || text.contains("pemakaian data") ||
            text.contains("penggunaan kuota") || text.contains("pemakaian kuota") ||
            text.contains("akses penggunaan") || text.contains("usage access") ||
            text == "atur keamanan perangkat" || text == "buka keamanan android" ||
            text == "atur privasi perangkat" || text == "buka privasi android" ||
            text == "atur tanggal dan jam" || text == "ubah jam dan tanggal hp" ||
            text.contains("kelola penyimpanan") || text.contains("buka storage") ||
            text == "atur ruang penyimpanan" ||
            text == "atur penghemat baterai" ||
            text == "buka pengaturan hemat daya" ||
            text == "buka pengaturan penghemat baterai" ||
            text == "atur nada dering hp" ||
            text == "ubah keyboard hp" || text == "ganti keyboard hp" ||
            text == "atur keyboard hp" ||
            text.contains("airplane") || text.contains("flight mode") ||
            text.contains("location") ||
            text == "buka info aplikasi m" ||
            text == "info aplikasi m launcher voice" ||
            text == "izin aplikasi m launcher voice" ||
            text == "kelola izin aplikasi ini" ||
            text == "buka detail aplikasi ini" ||
            text == "buka pengaturan notifikasi aplikasi m" ||
            text == "atur notifikasi aplikasi ini" ||
            text == "izin notifikasi aplikasi m" ||
            text == "buka pengaturan nfc" || text == "atur nfc perangkat" ||
            (text.contains("pesawat") && !(
                text.contains("status") || text.contains("cek") ||
                text.contains("aktif") || text.contains("mati")
            ))
        val vipOnlyDeviceControl =
            text.contains("wifi") || text.contains("wi fi") || text.contains("wi-fi") ||
            text.contains("bluetooth") ||
            text.contains("hotspot") || text.contains("hot spot") || text.contains("tethering") ||
            asksVolumeControl ||
            text.contains("kecerahan") || text.contains("brightness") ||
            (text.contains("layar") && (
                text.contains("terang") || text.contains("redup") ||
                text.contains("naik") || text.contains("turun")
            )) ||
            asksPhoneSettings
        if (!vipMode && vipOnlyDeviceControl) {
            showMessage("Fitur ini khusus VIP. Aktifkan VIP untuk menggunakan kendali Wi-Fi, Bluetooth, hotspot, volume, kecerahan, dan pengaturan ponsel.")
            return
        }

        if ((text.contains("daftar aplikasi") ||
            text.contains("aplikasi terpasang") ||
            text.contains("lihat aplikasi") ||
            text.contains("aplikasi apa saja") ||
            text.contains("tampilkan aplikasi")) &&
            !(text.contains("buka daftar aplikasi terpasang") ||
              text.contains("buka kelola aplikasi") ||
              text.contains("pengaturan aplikasi terpasang") ||
              text == "atur aplikasi terpasang" ||
              text == "pengelolaan aplikasi hp" ||
              text == "manajemen aplikasi hp")
        ) {
            showAvailableApps()
            return
        }

        // Menjawab tanggal, hari, dan waktu lokal dari jam perangkat.
        val asksDate = text.contains("tanggal berapa") ||
            text.contains("tanggal hari ini") ||
            text.contains("hari apa") ||
            text == "tanggal sekarang" ||
            text == "tanggal"
        val asksTime = text.contains("jam berapa") ||
            text.contains("pukul berapa") ||
            text == "waktu sekarang" ||
            text == "jam sekarang"
        if ((asksDate || asksTime) &&
            (text.contains("sekarang") || text.contains("hari ini") ||
             text.contains("berapa") || text == "tanggal" ||
             text == "jam sekarang" || text == "waktu sekarang")
        ) {
            val now = java.util.Date()
            val dateFormat = java.text.SimpleDateFormat(
                "EEEE, d MMMM yyyy", Locale("id", "ID")
            )
            val timeFormat = java.text.SimpleDateFormat(
                "HH:mm", Locale("id", "ID")
            )
            val answer = when {
                asksDate && asksTime -> "Sekarang ${dateFormat.format(now)}, pukul ${timeFormat.format(now)}."
                asksDate -> "Hari ini ${dateFormat.format(now)}."
                else -> "Sekarang pukul ${timeFormat.format(now)}."
            }
            showMessage(answer)
            return
        }

        // Status koneksi internet dan jenis jaringan aktif.
        if (text.contains("status internet") ||
            text.contains("cek internet") ||
            text.contains("koneksi internet") ||
            text.contains("koneksi jaringan") ||
            text.contains("status jaringan")
        ) {
            try {
                val connectivityManager = getSystemService(
                    android.content.Context.CONNECTIVITY_SERVICE
                ) as android.net.ConnectivityManager
                val activeNetwork = connectivityManager.activeNetwork
                val capabilities = activeNetwork?.let {
                    connectivityManager.getNetworkCapabilities(it)
                }
                if (capabilities == null) {
                    showMessage("Saat ini perangkat tidak terhubung ke jaringan.")
                } else {
                    val networkType = when {
                        capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                        capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "data seluler"
                        capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                        capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                        else -> "jaringan lain"
                    }
                    val hasInternet = capabilities.hasCapability(
                        android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
                    )
                    val validated = capabilities.hasCapability(
                        android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
                    )
                    val answer = when {
                        !hasInternet -> "Terhubung ke $networkType, tetapi jaringan tidak menyediakan akses internet."
                        validated -> "Internet terhubung melalui $networkType dan akses internet terdeteksi aktif."
                        else -> "Terhubung ke $networkType, tetapi akses internet belum dapat dipastikan."
                    }
                    showMessage(answer)
                }
            } catch (_: Exception) {
                showMessage("Status koneksi internet tidak dapat dibaca.")
            }
            return
        }

        // Lama waktu perangkat aktif sejak terakhir dinyalakan.
        if (text.contains("uptime") ||
            text.contains("waktu aktif hp") ||
            text.contains("lama hp menyala") ||
            text.contains("lama ponsel menyala") ||
            text.contains("sudah menyala berapa lama") ||
            text.contains("hp menyala berapa lama") ||
            text.contains("sejak kapan hp menyala") ||
            text.contains("waktu sejak restart") ||
            text.contains("waktu sejak dinyalakan") ||
            text.contains("uptime perangkat") ||
            text.contains("berapa lama hp hidup") ||
            text.contains("sudah berapa lama hp")
        ) {
            try {
                var remainingMillis = android.os.SystemClock.elapsedRealtime()
                    .coerceAtLeast(0L)
                val days = remainingMillis / 86_400_000L
                remainingMillis %= 86_400_000L
                val hours = remainingMillis / 3_600_000L
                remainingMillis %= 3_600_000L
                val minutes = remainingMillis / 60_000L
                val parts = mutableListOf<String>()
                if (days > 0) parts.add("$days hari")
                if (hours > 0) parts.add("$hours jam")
                if (minutes > 0 || parts.isEmpty()) parts.add("$minutes menit")
                showMessage("Perangkat sudah aktif selama " + parts.joinToString(" ") + ".")
            } catch (_: Exception) {
                showMessage("Lama waktu perangkat aktif tidak dapat dibaca.")
            }
            return
        }

        // Informasi identitas dasar perangkat dan versi Android.
        if (!text.contains("buka info perangkat") &&
            !text.contains("informasi perangkat di pengaturan") &&
            text != "tentang hp" && text != "about phone" &&
            (text.contains("informasi hp") ||
            text.contains("info hp") ||
            text.contains("informasi perangkat") ||
            text.contains("info perangkat") ||
            text.contains("tipe hp") ||
            text.contains("model hp") ||
            text.contains("versi android"))
        ) {
            try {
                val manufacturer = android.os.Build.MANUFACTURER
                    .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale("id", "ID")) else it.toString() }
                val model = android.os.Build.MODEL
                val androidVersion = android.os.Build.VERSION.RELEASE
                val sdkVersion = android.os.Build.VERSION.SDK_INT
                showMessage(
                    "Informasi perangkat: $manufacturer $model. " +
                        "Versi Android $androidVersion, API level $sdkVersion."
                )
            } catch (_: Exception) {
                showMessage("Informasi perangkat belum dapat dibaca.")
            }
            return
        }

        // Informasi penggunaan RAM perangkat, dibaca melalui ActivityManager.
        if (text.contains("ram") ||
            text.contains("memori ram") ||
            text.contains("memory ram")
        ) {
            try {
                val activityManager = getSystemService(
                    android.content.Context.ACTIVITY_SERVICE
                ) as android.app.ActivityManager
                val memoryInfo = android.app.ActivityManager.MemoryInfo()
                activityManager.getMemoryInfo(memoryInfo)
                val totalBytes = memoryInfo.totalMem.coerceAtLeast(0L)
                val freeBytes = memoryInfo.availMem.coerceIn(0L, totalBytes)
                val usedBytes = (totalBytes - freeBytes).coerceAtLeast(0L)
                val divisor = 1024.0 * 1024.0 * 1024.0
                val numberFormat = java.text.DecimalFormat(
                    "0.0",
                    java.text.DecimalFormatSymbols(Locale("id", "ID"))
                )
                val totalGb = numberFormat.format(totalBytes / divisor)
                val freeGb = numberFormat.format(freeBytes / divisor)
                val usedGb = numberFormat.format(usedBytes / divisor)
                val pressureText = if (memoryInfo.lowMemory) {
                    "Sistem sedang menandai kondisi memori rendah."
                } else {
                    "Kondisi memori masih normal."
                }
                showMessage(
                    "RAM perangkat: total $totalGb GB, digunakan sekitar $usedGb GB, " +
                        "tersedia $freeGb GB. $pressureText"
                )
            } catch (_: Exception) {
                showMessage("Informasi RAM perangkat tidak dapat dibaca.")
            }
            return
        }

        // Informasi ruang penyimpanan internal perangkat.
        val asksStorageSettings = text.contains("pengaturan penyimpanan") ||
            text.contains("kelola penyimpanan") || text.contains("buka storage") ||
            text.contains("atur ruang penyimpanan")
        if (!asksStorageSettings && (
            text.contains("penyimpanan") ||
            text.contains("storage internal") ||
            text.contains("ruang internal")
        )) {
            try {
                val storage = android.os.StatFs(
                    android.os.Environment.getDataDirectory().path
                )
                val freeBytes = storage.availableBytes
                val totalBytes = storage.totalBytes
                val usedBytes = (totalBytes - freeBytes).coerceAtLeast(0L)
                val divisor = 1024.0 * 1024.0 * 1024.0
                val numberFormat = java.text.DecimalFormat(
                    "0.0",
                    java.text.DecimalFormatSymbols(Locale("id", "ID"))
                )
                val freeGb = numberFormat.format(freeBytes / divisor)
                val totalGb = numberFormat.format(totalBytes / divisor)
                val usedGb = numberFormat.format(usedBytes / divisor)
                showMessage(
                    "Penyimpanan internal: tersisa $freeGb GB dari $totalGb GB. " +
                        "Yang sudah digunakan sekitar $usedGb GB."
                )
            } catch (_: Exception) {
                showMessage("Informasi penyimpanan internal tidak dapat dibaca.")
            }
            return
        }

        // Membuka halaman pengaturan mode hemat daya Android.
        if (
            text == "buka pengaturan hemat daya" ||
            text == "pengaturan hemat daya hp" ||
            text == "atur penghemat baterai" ||
            text == "pengaturan battery saver" ||
            text == "buka pengaturan penghemat baterai"
        ) {
            openSettings(Settings.ACTION_BATTERY_SAVER_SETTINGS)
            return
        }

        // Status mode hemat daya Android, dibaca secara lokal tanpa izin tambahan.
        if (text.contains("hemat daya") ||
            text.contains("penghemat baterai") ||
            text.contains("battery saver") ||
            text.contains("mode hemat baterai")
        ) {
            try {
                val powerManager = getSystemService(
                    android.content.Context.POWER_SERVICE
                ) as android.os.PowerManager
                val saverActive = powerManager.isPowerSaveMode
                if (saverActive) {
                    showMessage("Mode hemat daya sedang aktif.")
                } else {
                    showMessage("Mode hemat daya sedang tidak aktif.")
                }
            } catch (_: Exception) {
                showMessage("Status mode hemat daya tidak dapat dibaca.")
            }
            return
        }

        // Suhu dan kondisi kesehatan baterai dari siaran status baterai Android.
        if (text.contains("suhu baterai") ||
            text.contains("temperatur baterai") ||
            text.contains("kesehatan baterai") ||
            text.contains("kondisi baterai")
        ) {
            try {
                val batteryIntent = registerReceiver(
                    null,
                    android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED)
                )
                if (batteryIntent == null) {
                    showMessage("Informasi baterai belum tersedia.")
                } else {
                    val temperatureTenths = batteryIntent.getIntExtra(
                        android.os.BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE
                    )
                    val health = batteryIntent.getIntExtra(
                        android.os.BatteryManager.EXTRA_HEALTH,
                        android.os.BatteryManager.BATTERY_HEALTH_UNKNOWN
                    )
                    val healthText = when (health) {
                        android.os.BatteryManager.BATTERY_HEALTH_GOOD -> "kondisi terdeteksi baik"
                        android.os.BatteryManager.BATTERY_HEALTH_OVERHEAT -> "baterai terdeteksi terlalu panas"
                        android.os.BatteryManager.BATTERY_HEALTH_DEAD -> "baterai dilaporkan sudah rusak"
                        android.os.BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "terdeteksi tegangan berlebih"
                        android.os.BatteryManager.BATTERY_HEALTH_COLD -> "baterai terdeteksi terlalu dingin"
                        else -> "kondisi kesehatan tidak dilaporkan oleh perangkat"
                    }
                    val temperatureText = if (temperatureTenths != Int.MIN_VALUE) {
                        val celsius = temperatureTenths / 10.0
                        val format = java.text.DecimalFormat(
                            "0.0",
                            java.text.DecimalFormatSymbols(Locale("id", "ID"))
                        )
                        "Suhu baterai sekitar ${format.format(celsius)} derajat Celsius. "
                    } else {
                        "Suhu baterai tidak tersedia. "
                    }
                    showMessage(temperatureText + "Status kesehatan: " + healthText + ".")
                }
            } catch (_: Exception) {
                showMessage("Informasi suhu dan kesehatan baterai tidak dapat dibaca.")
            }
            return
        }

        // Tegangan dan arus baterai, dibaca lokal melalui Android BatteryManager.
        if (text.contains("tegangan baterai") ||
            text.contains("voltase baterai") ||
            text.contains("arus baterai") ||
            text.contains("arus pengisian baterai")
        ) {
            try {
                val batteryIntent = registerReceiver(
                    null,
                    android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED)
                )
                if (batteryIntent == null) {
                    showMessage("Informasi kelistrikan baterai belum tersedia.")
                } else {
                    val voltageMv = batteryIntent.getIntExtra(
                        android.os.BatteryManager.EXTRA_VOLTAGE, -1
                    )
                    val batteryManager = getSystemService(
                        android.content.Context.BATTERY_SERVICE
                    ) as android.os.BatteryManager
                    val currentMicroAmps = batteryManager.getIntProperty(
                        android.os.BatteryManager.BATTERY_PROPERTY_CURRENT_NOW
                    )
                    val voltageText = if (voltageMv > 0) {
                        "Tegangan baterai sekitar " +
                            String.format(Locale.US, "%.2f", voltageMv / 1000.0) +
                            " volt. "
                    } else {
                        "Tegangan baterai tidak tersedia. "
                    }
                    val currentText = if (currentMicroAmps != Int.MIN_VALUE) {
                        val currentMa = currentMicroAmps / 1000
                        val direction = when {
                            currentMa > 0 -> "arus masuk atau pengisian"
                            currentMa < 0 -> "arus keluar atau pemakaian"
                            else -> "arus saat ini mendekati nol"
                        }
                        "Arus baterai sekitar " +
                            String.format(Locale("id", "ID"), "%,d", kotlin.math.abs(currentMa)) +
                            " miliampere, $direction."
                    } else {
                        "Data arus baterai tidak didukung oleh perangkat."
                    }
                    showMessage(voltageText + currentText)
                }
            } catch (_: Exception) {
                showMessage("Tegangan dan arus baterai tidak dapat dibaca.")
            }
            return
        }

        // Jenis sumber daya yang sedang terhubung ke perangkat.
        if (
            text.contains("sumber pengisian baterai") ||
            text.contains("sumber daya baterai") ||
            text.contains("jenis charger") ||
            text.contains("jenis pengisi daya") ||
            text.contains("pakai charger apa") ||
            text.contains("baterai diisi pakai apa") ||
            text.contains("pengisian lewat apa") ||
            text.contains("charging source")
        ) {
            try {
                val batteryIntent = registerReceiver(
                    null,
                    android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)
                )
                if (batteryIntent == null) {
                    showMessage("Sumber pengisian baterai belum dapat dibaca.")
                } else {
                    val plugged = batteryIntent.getIntExtra(
                        android.os.BatteryManager.EXTRA_PLUGGED, 0
                    )
                    val sourceText = when {
                        plugged == 0 -> "Perangkat tidak sedang terhubung ke sumber pengisian daya."
                        (plugged and android.os.BatteryManager.BATTERY_PLUGGED_AC) != 0 ->
                            "Baterai terhubung ke pengisi daya listrik atau adaptor AC."
                        (plugged and android.os.BatteryManager.BATTERY_PLUGGED_USB) != 0 ->
                            "Baterai terhubung melalui USB, seperti port komputer atau adaptor USB."
                        (plugged and android.os.BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0 ->
                            "Baterai sedang menggunakan pengisian daya nirkabel."
                        (plugged and android.os.BatteryManager.BATTERY_PLUGGED_DOCK) != 0 ->
                            "Baterai terhubung ke dock pengisian daya."
                        else -> "Baterai terhubung ke sumber daya, tetapi jenis pengisi dayanya tidak dikenali."
                    }
                    showMessage(sourceText)
                }
            } catch (_: Exception) {
                showMessage("Maaf, sumber pengisian baterai tidak dapat diperiksa.")
            }
            return
        }

        // Estimasi kapasitas baterai dalam mAh jika disediakan oleh perangkat.
        if (
            text.contains("kapasitas baterai") ||
            text.contains("kapasitas m ah") ||
            text.contains("kapasitas mah") ||
            text.contains("kapasitas milliampere") ||
            text.contains("battery capacity")
        ) {
            try {
                val batteryManager = getSystemService(
                    android.content.Context.BATTERY_SERVICE
                ) as android.os.BatteryManager
                val chargeCounter = batteryManager.getIntProperty(
                    android.os.BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER
                )
                val capacityNowMah = if (chargeCounter > 0) {
                    chargeCounter / 1000
                } else {
                    -1
                }
                val capacityText = if (capacityNowMah > 0) {
                    "Sisa muatan baterai yang terukur sekitar " +
                        String.format(Locale("id", "ID"), "%,d", capacityNowMah) +
                        " miliampere jam. Ini adalah perkiraan muatan saat ini, bukan kapasitas maksimum baterai."
                } else {
                    "Perangkat tidak menyediakan data penghitung muatan baterai yang dapat dibaca."
                }
                showMessage(capacityText)
            } catch (_: Exception) {
                showMessage("Maaf, data kapasitas atau muatan baterai tidak dapat dibaca.")
            }
            return
        }

        // Energi baterai tersisa jika perangkat menyediakan penghitung energi.
        // Android melaporkan nilai dalam nanowatt-jam (nWh).
        if (
            text.contains("energi baterai") ||
            text.contains("sisa energi baterai") ||
            text.contains("battery energy") ||
            text.contains("energy counter") ||
            text.contains("berapa energi baterai")
        ) {
            try {
                val batteryManager = getSystemService(
                    android.content.Context.BATTERY_SERVICE
                ) as android.os.BatteryManager
                val energyNowNwh = batteryManager.getLongProperty(
                    android.os.BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER
                )
                if (energyNowNwh > 0L && energyNowNwh != Long.MAX_VALUE) {
                    val energyNowMwh = energyNowNwh / 1_000_000.0
                    val formattedEnergy = String.format(
                        Locale("id", "ID"), "%,.1f", energyNowMwh
                    )
                    showMessage(
                        "Energi baterai yang terukur saat ini sekitar $formattedEnergy miliwatt-jam. Nilai ini adalah perkiraan energi tersisa, bukan kapasitas maksimum baterai."
                    )
                } else {
                    showMessage("Perangkat tidak menyediakan penghitung energi baterai yang dapat dibaca.")
                }
            } catch (_: Exception) {
                showMessage("Maaf, informasi energi baterai tidak dapat dibaca.")
            }
            return
        }

        // Membaca jumlah siklus pengisian baterai jika Android dan perangkat menyediakannya.
        if (
            text.contains("siklus baterai") ||
            text.contains("jumlah siklus baterai") ||
            text.contains("battery cycle") ||
            text.contains("battery cycles") ||
            text.contains("berapa kali baterai diisi")
        ) {
            try {
                if (Build.VERSION.SDK_INT >= 34) {
                    val batteryIntent = registerReceiver(
                        null,
                        android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)
                    )
                    val cycleCount = batteryIntent?.getIntExtra(
                        android.os.BatteryManager.EXTRA_CYCLE_COUNT, -1
                    ) ?: -1
                    if (cycleCount >= 0) {
                        showMessage("Jumlah siklus pengisian baterai yang dilaporkan perangkat adalah $cycleCount kali.")
                    } else {
                        showMessage("Perangkat tidak menyediakan data jumlah siklus baterai.")
                    }
                } else {
                    showMessage("Pembacaan siklus baterai memerlukan Android 14 atau lebih baru, dan dukungan perangkat.")
                }
            } catch (_: Exception) {
                showMessage("Maaf, jumlah siklus baterai tidak dapat dibaca pada perangkat ini.")
            }
            return
        }

        // Membaca tingkat kondisi termal perangkat melalui Android PowerManager.
        if (
            text == "status panas hp" ||
            text == "kondisi panas hp" ||
            text == "kondisi termal perangkat" ||
            text == "status suhu perangkat" ||
            text == "hp sedang panas" ||
            text == "thermal status" ||
            text == "tingkat panas hp"
        ) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val powerManager = getSystemService(
                        android.content.Context.POWER_SERVICE
                    ) as android.os.PowerManager
                    val thermalStatus = powerManager.currentThermalStatus
                    val description = when (thermalStatus) {
                        android.os.PowerManager.THERMAL_STATUS_NONE -> "normal, tidak ada pembatasan termal"
                        android.os.PowerManager.THERMAL_STATUS_LIGHT -> "hangat ringan"
                        android.os.PowerManager.THERMAL_STATUS_MODERATE -> "panas sedang"
                        android.os.PowerManager.THERMAL_STATUS_SEVERE -> "panas tinggi, kinerja dapat dibatasi"
                        android.os.PowerManager.THERMAL_STATUS_CRITICAL -> "sangat panas, sistem dapat membatasi kinerja secara ketat"
                        android.os.PowerManager.THERMAL_STATUS_EMERGENCY -> "darurat termal"
                        android.os.PowerManager.THERMAL_STATUS_SHUTDOWN -> "melewati ambang aman dan dapat memicu pemadaman"
                        else -> "status tidak dikenal"
                    }
                    showMessage(
                        "Status termal perangkat: $description. " +
                            "Ini adalah tingkat kondisi panas yang dilaporkan sistem, bukan pengukuran suhu dalam derajat."
                    )
                } else {
                    showMessage("Pembacaan status termal memerlukan Android 10 atau lebih baru.")
                }
            } catch (_: Exception) {
                showMessage("Maaf, status termal perangkat tidak dapat dibaca.")
            }
            return
        }

        // Membaca versi dan nomor build aplikasi M Launcher Voice yang sedang berjalan.
        if (
            text == "versi m asisten" ||
            text == "versi aplikasi m asisten" ||
            text == "versi m launcher voice" ||
            text == "versi aplikasi m" ||
            text == "versi aplikasi launcher" ||
            text == "nomor versi aplikasi" ||
            text == "versi aplikasi ini" ||
            text == "app version m launcher"
        ) {
            try {
                val appInfo = packageManager.getPackageInfo(packageName, 0)
                val versionName = appInfo.versionName?.takeIf { it.isNotBlank() } ?: "tidak tersedia"
                val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    appInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    appInfo.versionCode.toLong()
                }
                showMessage(
                    "M Asisten versi $versionName, nomor build aplikasi $versionCode."
                )
            } catch (_: Exception) {
                showMessage("Maaf, informasi versi M Asisten tidak dapat dibaca.")
            }
            return
        }

        // Membaca nama keyboard utama yang dipilih pada pengaturan Android.
        if (
            text == "nama keyboard hp" ||
            text == "keyboard utama hp" ||
            text == "keyboard default hp" ||
            text == "papan ketik hp" ||
            text == "keyboard yang digunakan hp" ||
            text == "cek keyboard perangkat" ||
            text == "default keyboard"
        ) {
            try {
                val defaultImeId = Settings.Secure.getString(
                    contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD
                )
                if (defaultImeId.isNullOrBlank()) {
                    showMessage("Android tidak melaporkan keyboard utama yang sedang dipilih.")
                } else {
                    val inputMethodManager = getSystemService(
                        android.content.Context.INPUT_METHOD_SERVICE
                    ) as android.view.inputmethod.InputMethodManager
                    val inputMethodInfo = inputMethodManager.inputMethodList
                        .firstOrNull { it.id == defaultImeId }
                    val keyboardName = inputMethodInfo?.loadLabel(packageManager)?.toString()
                        ?.takeIf { it.isNotBlank() }
                        ?: defaultImeId.substringBefore("/")
                    showMessage("Keyboard utama perangkat saat ini adalah $keyboardName.")
                }
            } catch (_: Exception) {
                showMessage("Maaf, nama keyboard utama tidak dapat dibaca pada perangkat ini.")
            }
            return
        }

        // Memeriksa apakah perangkat memiliki kunci layar yang aman dan status layar terkunci.
        if (
            text == "status kunci layar hp" ||
            text == "keamanan kunci layar" ||
            text == "apakah hp pakai pin" ||
            text == "apakah hp dikunci" ||
            text == "status pengunci layar" ||
            text == "cek kunci layar perangkat" ||
            text == "screen lock status"
        ) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val keyguardManager = getSystemService(
                        android.content.Context.KEYGUARD_SERVICE
                    ) as android.app.KeyguardManager
                    val secureLock = keyguardManager.isDeviceSecure
                    val currentlyLocked = keyguardManager.isKeyguardLocked
                    val secureText = if (secureLock) {
                        "kunci layar aman sudah diatur"
                    } else {
                        "belum ada PIN, pola, atau kata sandi layar yang aman"
                    }
                    val lockedText = if (currentlyLocked) {
                        "layar sedang terkunci"
                    } else {
                        "layar saat ini tidak terkunci"
                    }
                    showMessage("Status keamanan: $secureText. Status saat ini: $lockedText.")
                } else {
                    showMessage("Pemeriksaan keamanan kunci layar memerlukan Android 6.0 atau lebih baru.")
                }
            } catch (_: Exception) {
                showMessage("Maaf, status keamanan kunci layar tidak dapat dibaca.")
            }
            return
        }

        // Memeriksa apakah jam dan zona waktu disinkronkan otomatis oleh jaringan.
        if (
            text == "waktu otomatis hp" ||
            text == "jam otomatis hp" ||
            text == "tanggal otomatis hp" ||
            text == "zona waktu otomatis hp" ||
            text == "sinkronisasi waktu hp" ||
            text == "sinkronisasi jam perangkat" ||
            text == "status waktu otomatis" ||
            text == "apakah jam hp otomatis"
        ) {
            try {
                val automaticTime = Settings.Global.getInt(
                    contentResolver, Settings.Global.AUTO_TIME, 0
                ) == 1
                val automaticTimeZone = Settings.Global.getInt(
                    contentResolver, Settings.Global.AUTO_TIME_ZONE, 0
                ) == 1
                val timeText = if (automaticTime) "aktif" else "nonaktif"
                val zoneText = if (automaticTimeZone) "aktif" else "nonaktif"
                showMessage(
                    "Pengaturan tanggal dan jam otomatis: $timeText. " +
                        "Zona waktu otomatis: $zoneText."
                )
            } catch (_: Exception) {
                showMessage("Maaf, status sinkronisasi waktu otomatis tidak dapat dibaca.")
            }
            return
        }

        // Membaca preferensi format jam 12/24 jam dan format tanggal sistem.
        if (
            text == "format jam hp" ||
            text == "format jam ponsel" ||
            text == "format waktu perangkat" ||
            text == "jam 12 atau 24" ||
            text == "jam 12 atau 24 jam" ||
            text == "hp menggunakan jam berapa" ||
            text == "format tanggal hp" ||
            text == "format tanggal perangkat" ||
            text == "pengaturan format tanggal"
        ) {
            try {
                val is24Hour = android.text.format.DateFormat.is24HourFormat(this)
                val datePattern = Settings.System.getString(
                    contentResolver, Settings.System.DATE_FORMAT
                )
                val timeDescription = if (is24Hour) {
                    "24 jam (contoh 18:30)"
                } else {
                    "12 jam (contoh 6:30 PM)"
                }
                val dateDescription = if (datePattern.isNullOrBlank()) {
                    "mengikuti format tanggal bawaan wilayah perangkat"
                } else {
                    datePattern
                }
                showMessage("Format jam perangkat: $timeDescription. Format tanggal: $dateDescription.")
            } catch (_: Exception) {
                showMessage("Maaf, preferensi format jam dan tanggal tidak dapat dibaca.")
            }
            return
        }

        // Membaca skala animasi jendela, transisi, dan animator Android.
        if (
            text == "skala animasi hp" ||
            text == "skala animasi android" ||
            text == "kecepatan animasi hp" ||
            text == "kecepatan animasi sistem" ||
            text == "pengaturan animasi hp" ||
            text == "animasi jendela hp" ||
            text == "status animasi sistem"
        ) {
            try {
                val windowScale = Settings.Global.getFloat(
                    contentResolver, Settings.Global.WINDOW_ANIMATION_SCALE, 1.0f
                )
                val transitionScale = Settings.Global.getFloat(
                    contentResolver, Settings.Global.TRANSITION_ANIMATION_SCALE, 1.0f
                )
                val animatorScale = Settings.Global.getFloat(
                    contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1.0f
                )
                fun describeScale(value: Float): String {
                    val number = "%.1f".format(java.util.Locale.US, value)
                    return when {
                        value == 0f -> "mati"
                        value < 1f -> "$number kali, lebih cepat dari standar"
                        value > 1f -> "$number kali, lebih lambat dari standar"
                        else -> "1 kali, standar"
                    }
                }
                showMessage(
                    "Skala animasi Android: jendela ${describeScale(windowScale)}; " +
                        "transisi ${describeScale(transitionScale)}; " +
                        "durasi animator ${describeScale(animatorScale)}."
                )
            } catch (_: Exception) {
                showMessage("Maaf, pengaturan skala animasi tidak dapat dibaca pada perangkat ini.")
            }
            return
        }

        // Membaca skala ukuran teks sistem Android.
        if (
            text == "ukuran teks hp" ||
            text == "ukuran teks ponsel" ||
            text == "ukuran teks perangkat" ||
            text == "besar tulisan hp" ||
            text == "besar huruf hp" ||
            text == "skala font android" ||
            text == "skala tulisan hp" ||
            text == "font scale" ||
            text == "ukuran huruf android"
        ) {
            try {
                val fontScale = Settings.System.getFloat(
                    contentResolver,
                    Settings.System.FONT_SCALE,
                    1.0f
                )
                val percent = (fontScale * 100f).toInt()
                val description = when {
                    fontScale > 1.05f -> "lebih besar dari ukuran standar"
                    fontScale < 0.95f -> "lebih kecil dari ukuran standar"
                    else -> "ukuran standar"
                }
                showMessage("Ukuran teks sistem saat ini $percent persen, $description.")
            } catch (_: Exception) {
                showMessage("Maaf, ukuran teks sistem tidak dapat dibaca pada perangkat ini.")
            }
            return
        }

        // Memeriksa status opsi pengembang dan USB debugging Android.
        if (
            text == "status mode developer" ||
            text == "mode developer hp" ||
            text == "opsi pengembang hp" ||
            text == "usb debugging hp" ||
            text == "debugging usb hp" ||
            text == "status usb debugging" ||
            text == "apakah usb debugging aktif"
        ) {
            try {
                val developerEnabled = Settings.Global.getInt(
                    contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0
                ) == 1
                val adbEnabled = Settings.Global.getInt(
                    contentResolver, Settings.Global.ADB_ENABLED, 0
                ) == 1
                val developerText = if (developerEnabled) "aktif" else "nonaktif"
                val adbText = if (adbEnabled) "aktif" else "nonaktif"
                showMessage(
                    "Opsi pengembang: $developerText. USB debugging: $adbText."
                )
            } catch (_: Exception) {
                showMessage("Maaf, status opsi pengembang dan USB debugging tidak dapat dibaca.")
            }
            return
        }

        // Informasi arsitektur CPU dan platform perangkat yang dilaporkan Android.
        if (
            text == "arsitektur cpu hp" ||
            text == "arsitektur prosesor hp" ||
            text == "tipe cpu hp" ||
            text == "jenis prosesor hp" ||
            text == "arsitektur perangkat" ||
            text == "cpu architecture" ||
            text == "abi perangkat"
        ) {
            try {
                val supportedAbis = Build.SUPPORTED_ABIS
                    .filter { it.isNotBlank() }
                    .joinToString(", ")
                val hardware = Build.HARDWARE.orEmpty().ifBlank { "tidak dilaporkan" }
                val board = Build.BOARD.orEmpty().ifBlank { "tidak dilaporkan" }
                showMessage(
                    "Arsitektur aplikasi yang didukung perangkat: ${supportedAbis.ifBlank { "tidak tersedia" }}. " +
                        "Platform hardware: $hardware. Board: $board."
                )
            } catch (_: Exception) {
                showMessage("Maaf, informasi arsitektur CPU perangkat tidak dapat dibaca.")
            }
            return
        }

        // Informasi nomor build/fingerprint sistem Android untuk diagnosis perangkat.
        if (
            text.contains("nomor build android") ||
            text.contains("nomor versi build") ||
            text.contains("build fingerprint") ||
            text.contains("fingerprint perangkat") ||
            text.contains("versi build hp")
        ) {
            try {
                val buildId = Build.DISPLAY.orEmpty().trim()
                val buildNumber = Build.ID.orEmpty().trim()
                val fingerprint = Build.FINGERPRINT.orEmpty().trim()
                val answer = buildString {
                    if (buildId.isNotBlank()) append("Versi build: $buildId. ")
                    if (buildNumber.isNotBlank()) append("ID build: $buildNumber. ")
                    if (fingerprint.isNotBlank()) append("Fingerprint: $fingerprint.")
                }.trim()
                if (answer.isNotBlank()) {
                    showMessage(answer)
                } else {
                    showMessage("Informasi nomor build tidak tersedia pada perangkat ini.")
                }
            } catch (_: Exception) {
                showMessage("Maaf, informasi nomor build Android tidak dapat dibaca.")
            }
            return
        }

        // Informasi bahasa sistem dan zona waktu perangkat.
        if (
            text == "bahasa hp" ||
            text == "bahasa ponsel" ||
            text == "bahasa perangkat" ||
            text == "bahasa sistem" ||
            text == "bahasa android" ||
            text == "language hp" ||
            text == "bahasa yang digunakan hp" ||
            text == "zona waktu hp" ||
            text == "zona waktu ponsel" ||
            text == "zona waktu perangkat" ||
            text == "zona waktu android" ||
            text == "timezone hp" ||
            text == "timezone perangkat" ||
            text == "zona waktu"
        ) {
            try {
                val locale = java.util.Locale.getDefault()
                val timeZone = java.util.TimeZone.getDefault()
                val asksLanguage = text.contains("bahasa") || text == "language hp"
                val answer = if (asksLanguage) {
                    val language = locale.getDisplayLanguage(java.util.Locale("id", "ID"))
                    val country = locale.getDisplayCountry(java.util.Locale("id", "ID"))
                    val languageTag = locale.toLanguageTag()
                    buildString {
                        append("Bahasa sistem perangkat: ")
                        append(if (language.isNotBlank()) language else languageTag)
                        if (country.isNotBlank()) append(" ($country)")
                        append(". Kode bahasa: $languageTag.")
                    }
                } else {
                    val zoneName = timeZone.getDisplayName(
                        timeZone.inDaylightTime(java.util.Date()),
                        java.util.TimeZone.LONG,
                        java.util.Locale("id", "ID")
                    )
                    val offsetMinutes = timeZone.getOffset(System.currentTimeMillis()) / 60000
                    val sign = if (offsetMinutes >= 0) "+" else "-"
                    val absoluteOffset = kotlin.math.abs(offsetMinutes)
                    val offsetHours = absoluteOffset / 60
                    val remainingMinutes = absoluteOffset % 60
                    val offset = "UTC$sign%02d:%02d".format(
                        java.util.Locale.US, offsetHours, remainingMinutes
                    )
                    "Zona waktu perangkat: ${timeZone.id}, $zoneName ($offset)."
                }
                showMessage(answer)
            } catch (_: Exception) {
                showMessage("Maaf, informasi bahasa atau zona waktu perangkat tidak dapat dibaca.")
            }
            return
        }

        // Membaca tanggal patch keamanan Android yang dilaporkan sistem.
        if (
            text.contains("patch keamanan android") ||
            text.contains("tanggal patch keamanan") ||
            text.contains("tingkat patch keamanan") ||
            text.contains("security patch android") ||
            text.contains("patch keamanan hp")
        ) {
            try {
                val patchLevel = Build.VERSION.SECURITY_PATCH.orEmpty().trim()
                if (patchLevel.isNotBlank()) {
                    showMessage("Patch keamanan Android perangkat ini: $patchLevel.")
                } else {
                    showMessage("Informasi patch keamanan tidak tersedia pada perangkat ini.")
                }
            } catch (_: Exception) {
                showMessage("Maaf, tanggal patch keamanan Android tidak dapat dibaca.")
            }
            return
        }

        // Jumlah boot/restart yang dicatat Android sejak reset pabrik.
        if (
            text.contains("berapa kali hp restart") ||
            text.contains("berapa kali ponsel restart") ||
            text.contains("jumlah restart perangkat") ||
            text.contains("jumlah restart hp") ||
            text.contains("berapa kali hp dinyalakan") ||
            text.contains("boot count") ||
            text.contains("jumlah boot perangkat")
        ) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    val bootCount = Settings.Global.getInt(
                        contentResolver,
                        Settings.Global.BOOT_COUNT,
                        -1
                    )
                    if (bootCount >= 0) {
                        showMessage("Android mencatat perangkat sudah melakukan boot atau restart sebanyak $bootCount kali sejak reset pabrik.")
                    } else {
                        showMessage("Informasi jumlah restart tidak tersedia pada perangkat ini.")
                    }
                } else {
                    showMessage("Jumlah restart memerlukan Android 7.0 atau lebih baru.")
                }
            } catch (_: Exception) {
                showMessage("Maaf, jumlah restart perangkat tidak dapat dibaca pada perangkat ini.")
            }
            return
        }

        // Membaca teknologi/kimia baterai yang dilaporkan Android.
        if (
            text.contains("jenis baterai") ||
            text.contains("teknologi baterai") ||
            text.contains("tipe baterai") ||
            text.contains("bahan baterai") ||
            text.contains("battery technology") ||
            text.contains("battery type")
        ) {
            try {
                val batteryIntent = registerReceiver(
                    null,
                    android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)
                )
                val technology = batteryIntent?.getStringExtra(
                    android.os.BatteryManager.EXTRA_TECHNOLOGY
                )?.trim().orEmpty()
                if (technology.isNotBlank()) {
                    showMessage("Teknologi baterai yang dilaporkan perangkat adalah $technology.")
                } else {
                    showMessage("Informasi teknologi atau jenis baterai tidak disediakan oleh perangkat.")
                }
            } catch (_: Exception) {
                showMessage("Maaf, informasi jenis baterai tidak dapat dibaca.")
            }
            return
        }

        // Informasi baterai perangkat, dibaca langsung dari status Android.
        if (text.contains("baterai") || text.contains("battery")) {
            try {
                val batteryIntent = registerReceiver(
                    null,
                    android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED)
                )
                if (batteryIntent == null) {
                    showMessage("Informasi baterai belum tersedia.")
                } else {
                    val level = batteryIntent.getIntExtra(
                        android.os.BatteryManager.EXTRA_LEVEL, -1
                    )
                    val scale = batteryIntent.getIntExtra(
                        android.os.BatteryManager.EXTRA_SCALE, -1
                    )
                    val status = batteryIntent.getIntExtra(
                        android.os.BatteryManager.EXTRA_STATUS,
                        android.os.BatteryManager.BATTERY_STATUS_UNKNOWN
                    )
                    if (level < 0 || scale <= 0) {
                        showMessage("Persentase baterai belum dapat dibaca.")
                    } else {
                        val percent = (level * 100f / scale).toInt()
                        val chargingText = when (status) {
                            android.os.BatteryManager.BATTERY_STATUS_CHARGING -> "sedang mengisi daya"
                            android.os.BatteryManager.BATTERY_STATUS_FULL -> "sudah terisi penuh"
                            android.os.BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "terhubung ke pengisi daya tetapi tidak sedang mengisi"
                            android.os.BatteryManager.BATTERY_STATUS_DISCHARGING -> "sedang menggunakan daya baterai"
                            else -> "status pengisian tidak diketahui"
                        }
                        showMessage("Baterai tersisa $percent persen, $chargingText.")
                    }
                }
            } catch (_: Exception) {
                showMessage("Maaf, informasi baterai tidak dapat dibaca.")
            }
            return
        }

        if (text.contains("status senter") ||
            text.contains("cek senter") ||
            text.contains("senter menyala") ||
            text.contains("senter mati") ||
            text.contains("status flashlight")
        ) {
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) {
                showMessage("Pemeriksaan status senter memerlukan Android 6 atau lebih baru.")
                return
            }
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                showMessage("Izin kamera diperlukan Android untuk memeriksa status senter.")
                return
            }
            try {
                val cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager
                val cameraId = cameraManager.cameraIdList.firstOrNull {
                    cameraManager.getCameraCharacteristics(it).get(
                        CameraCharacteristics.FLASH_INFO_AVAILABLE
                    ) == true
                }
                if (cameraId == null) {
                    showMessage("Senter tidak tersedia pada perangkat ini.")
                    return
                }
                val completed = java.util.concurrent.atomic.AtomicBoolean(false)
                val callback = object : CameraManager.TorchCallback() {
                    override fun onTorchModeChanged(id: String, enabled: Boolean) {
                        if (id == cameraId && completed.compareAndSet(false, true)) {
                            cameraManager.unregisterTorchCallback(this)
                            showMessage(if (enabled) "Senter sedang menyala." else "Senter sedang mati.")
                        }
                    }

                    override fun onTorchModeUnavailable(id: String) {
                        if (id == cameraId && completed.compareAndSet(false, true)) {
                            cameraManager.unregisterTorchCallback(this)
                            showMessage("Status senter sedang tidak tersedia, mungkin sedang digunakan kamera.")
                        }
                    }
                }
                cameraManager.registerTorchCallback(callback, handler)
                handler.postDelayed({
                    if (completed.compareAndSet(false, true)) {
                        try {
                            cameraManager.unregisterTorchCallback(callback)
                        } catch (_: Exception) {
                        }
                        showMessage("Status senter tidak berhasil dibaca.")
                    }
                }, 1500L)
            } catch (_: Exception) {
                showMessage("Status senter tidak dapat dibaca pada perangkat ini.")
            }
            return
        }

        if (text.contains("senter") ||
            text.contains("flashlight") ||
            text.contains("flash")
        ) {
            when {
                text.contains("matikan") ||
                text.contains("nonaktifkan") ||
                text.contains("padamkan") ||
                text.contains("turn off") ||
                text.contains("switch off") -> controlTorch(false)

                text.contains("nyalakan") ||
                text.contains("hidupkan") ||
                text.contains("aktifkan") ||
                text.contains("turn on") ||
                text.contains("switch on") -> controlTorch(true)

                else -> showMessage("Ucapkan nyalakan senter atau matikan senter")
            }
            return
        }

        if (text.contains("wifi") || text.contains("wi-fi")) {
            openSettings(Settings.ACTION_WIFI_SETTINGS)
            return
        }

        if (text.contains("status bluetooth") ||
            text.contains("cek bluetooth") ||
            text.contains("bluetooth aktif") ||
            text.contains("bluetooth menyala") ||
            text.contains("bluetooth mati") ||
            text.contains("bluetooth nonaktif")
        ) {
            try {
                val bluetoothState = android.provider.Settings.Global.getInt(
                    contentResolver,
                    android.provider.Settings.Global.BLUETOOTH_ON,
                    0
                )
                if (bluetoothState == 1) {
                    showMessage("Bluetooth sedang aktif.")
                } else {
                    showMessage("Bluetooth sedang nonaktif.")
                }
            } catch (_: Exception) {
                showMessage("Status Bluetooth tidak dapat dibaca pada perangkat ini.")
            }
            return
        }

        if (text.contains("bluetooth")) {
            openSettings(Settings.ACTION_BLUETOOTH_SETTINGS)
            return
        }

        if (text.contains("hotspot") ||
            text.contains("hot spot") ||
            text.contains("tethering")
        ) {
            openHotspotSettings()
            return
        }

        if ((text.contains("volume") || text.contains("suara")) &&
            !text.contains("pengaturan") && !text.contains("audio") &&
            !text.contains("nada dering") &&
            !(text.contains("status") || text.contains("cek"))
        ) {
            val audio = getSystemService(AUDIO_SERVICE) as AudioManager
            val requestedVolume = Regex("(\\d{1,3})\\s*(?:persen|%)")
                .find(text)?.groupValues?.get(1)?.toIntOrNull()

            when {
                requestedVolume != null -> {
                    val maxLevel = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val targetLevel = (maxLevel * requestedVolume.coerceIn(0, 100) / 100.0)
                        .toInt().coerceIn(0, maxLevel)
                    audio.setStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        targetLevel,
                        AudioManager.FLAG_SHOW_UI
                    )
                    showMessage("Volume diatur ke ${requestedVolume.coerceIn(0, 100)} persen")
                }

                text.contains("naik") || text.contains("besar") ||
                text.contains("keras") || text.contains("tambah") ||
                text.contains("up") || text.contains("increase") ||
                text.contains("louder") ->
                    audio.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_RAISE,
                        AudioManager.FLAG_SHOW_UI
                    )

                text.contains("turun") || text.contains("kecil") ||
                text.contains("kurangi") || text.contains("down") ||
                text.contains("decrease") || text.contains("lower") ->
                    audio.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_LOWER,
                        AudioManager.FLAG_SHOW_UI
                    )

                text.contains("diam") || text.contains("mute") ||
                text.contains("silence") || text.contains("matikan") ->
                    audio.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_MUTE,
                        AudioManager.FLAG_SHOW_UI
                    )
                else -> showMessage("Ucapkan naikkan volume, turunkan volume, atau matikan suara")
            }
            return
        }

        val asksBrightnessStatus =
            text.contains("status kecerahan layar") ||
            text.contains("cek kecerahan layar") ||
            text.contains("berapa persen kecerahan") ||
            text.contains("tingkat kecerahan layar") ||
            text.contains("brightness layar") ||
            text.contains("status brightness")
        if (!asksBrightnessStatus && (
            text.contains("kecerahan") ||
            text.contains("brightness") ||
            (text.contains("layar") &&
                (text.contains("terang") || text.contains("redup") ||
                 text.contains("naik") || text.contains("turun")))
        )) {
            val requestedBrightness = Regex("(\\d{1,3})\\s*(?:persen|%)")
                .find(text)?.groupValues?.get(1)?.toIntOrNull()

            when {
                requestedBrightness != null -> setScreenBrightnessPercent(requestedBrightness)

                text.contains("naik") || text.contains("tambah") ||
                text.contains("terang") || text.contains("increase") ||
                text.contains("up") -> adjustScreenBrightness(30)

                text.contains("turun") || text.contains("kurangi") ||
                text.contains("redup") || text.contains("decrease") ||
                text.contains("down") -> adjustScreenBrightness(-30)

                else -> showMessage("Ucapkan naikkan kecerahan, turunkan kecerahan, atau sebutkan persentase kecerahan.")
            }
            return
        }

        // Pengingat suara memakai timer atau alarm bawaan Android.
        if (text.contains("ingatkan") ||
            text.contains("pengingat") ||
            text.contains("reminder")
        ) {
            val reminderDurationPattern = Regex(
                "(\\d+)\\s*(detik|det|seconds?|secs?|menit|mnt|minutes?|jam|hours?|hr)",
                RegexOption.IGNORE_CASE
            )
            var reminderSeconds = 0L
            reminderDurationPattern.findAll(text).forEach { match ->
                val amount = match.groupValues[1].toLongOrNull() ?: 0L
                val unit = match.groupValues[2].lowercase(Locale.ROOT)
                val multiplier = when {
                    unit.startsWith("det") || unit.startsWith("sec") -> 1L
                    unit.startsWith("men") || unit.startsWith("mnt") || unit.startsWith("min") -> 60L
                    else -> 3600L
                }
                reminderSeconds += amount * multiplier
            }

            val reminderLabel = text
                .replace(Regex("\\b(ingatkan saya|ingatkan|pengingat|reminder|tolong|nanti|lagi|untuk|supaya|agar|besok|lusa|hari ini)\\b"), " ")
                .replace(reminderDurationPattern, " ")
                .replace(Regex("(?:jam|pukul)\\s*\\d{1,2}[:.]\\d{2}"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifBlank { "Pengingat dari M Asisten" }

            val hasCalendarDay = text.contains("besok") ||
                text.contains("lusa") || text.contains("hari ini")

            when {
                reminderSeconds in 1L..604800L && !hasCalendarDay -> {
                    val reminderIntent = Intent(android.provider.AlarmClock.ACTION_SET_TIMER).apply {
                        putExtra(android.provider.AlarmClock.EXTRA_LENGTH, reminderSeconds.toInt())
                        putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, reminderLabel)
                        putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, false)
                    }
                    launchIntent(reminderIntent)
                    showMessage("Membuka timer pengingat: $reminderLabel. Mulai timer pada aplikasi Jam agar pengingat berjalan.")
                }

                reminderSeconds > 604800L -> {
                    showMessage("Durasi pengingat maksimal tujuh hari.")
                }

                else -> {
                    val reminderTime = Regex(
                        "(?:jam|pukul)\\s*(\\d{1,2})[:.](\\d{2})"
                    ).find(text)
                    if (reminderTime != null) {
                        val hour = reminderTime.groupValues[1].toIntOrNull()
                        val minute = reminderTime.groupValues[2].toIntOrNull()
                        if (hour != null && minute != null && hour in 0..23 && minute in 0..59) {
                            if (hasCalendarDay) {
                                val eventStart = java.util.Calendar.getInstance().apply {
                                    when {
                                        text.contains("lusa") -> add(java.util.Calendar.DAY_OF_YEAR, 2)
                                        text.contains("besok") -> add(java.util.Calendar.DAY_OF_YEAR, 1)
                                    }
                                    set(java.util.Calendar.HOUR_OF_DAY, hour)
                                    set(java.util.Calendar.MINUTE, minute)
                                    set(java.util.Calendar.SECOND, 0)
                                    set(java.util.Calendar.MILLISECOND, 0)
                                }.timeInMillis
                                val eventIntent = Intent(
                                    Intent.ACTION_INSERT,
                                    android.provider.CalendarContract.Events.CONTENT_URI
                                ).apply {
                                    putExtra(android.provider.CalendarContract.Events.TITLE, reminderLabel)
                                    putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, eventStart)
                                }
                                launchIntent(eventIntent)
                                val dayLabel = when {
                                    text.contains("lusa") -> "lusa"
                                    text.contains("besok") -> "besok"
                                    else -> "hari ini"
                                }
                                showMessage("Membuka acara kalender untuk $dayLabel pukul %02d:%02d: %s. Atur notifikasi pengingat lalu simpan acara.".format(hour, minute, reminderLabel))
                            } else {
                                val reminderIntent = Intent(android.provider.AlarmClock.ACTION_SET_ALARM).apply {
                                    putExtra(android.provider.AlarmClock.EXTRA_HOUR, hour)
                                    putExtra(android.provider.AlarmClock.EXTRA_MINUTES, minute)
                                    putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, reminderLabel)
                                    putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, false)
                                }
                                launchIntent(reminderIntent)
                                showMessage("Membuka alarm pengingat pukul %02d:%02d: %s. Simpan alarm pada aplikasi Jam.".format(hour, minute, reminderLabel))
                            }
                        } else {
                            showMessage("Waktu pengingat tidak valid. Gunakan format jam 07:30.")
                        }
                    } else {
                        showMessage("Sebutkan waktunya, misalnya ingatkan saya 10 menit lagi untuk minum, atau ingatkan saya jam 07:30 untuk rapat.")
                    }
                }
            }
            return
        }

        // Timer dan hitung mundur memakai aplikasi Jam bawaan Android.
        if (text.contains("timer") ||
            text.contains("hitung mundur") ||
            text.contains("countdown") ||
            text.contains("penghitung waktu")
        ) {
            val durationPattern = Regex(
                "(\\d+)\\s*(detik|det|seconds?|secs?|menit|mnt|minutes?|jam|hours?|hr)",
                RegexOption.IGNORE_CASE
            )
            var totalSeconds = 0L
            durationPattern.findAll(text).forEach { match ->
                val amount = match.groupValues[1].toLongOrNull() ?: 0L
                val unit = match.groupValues[2].lowercase(Locale.ROOT)
                val multiplier = when {
                    unit.startsWith("det") || unit.startsWith("sec") -> 1L
                    unit.startsWith("men") || unit.startsWith("mnt") || unit.startsWith("min") -> 60L
                    else -> 3600L
                }
                totalSeconds += amount * multiplier
            }

            if (totalSeconds <= 0L) {
                launchIntent(Intent(android.provider.AlarmClock.ACTION_SHOW_TIMERS))
                showMessage("Membuka daftar timer. Ucapkan timer 5 menit atau hitung mundur 30 detik untuk membuat timer.")
            } else if (totalSeconds > 604800L) {
                showMessage("Durasi timer maksimal tujuh hari.")
            } else {
                val timerIntent = Intent(android.provider.AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(android.provider.AlarmClock.EXTRA_LENGTH, totalSeconds.toInt())
                    putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, "Timer dari M Asisten")
                    putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, false)
                }
                launchIntent(timerIntent)
                val hours = totalSeconds / 3600
                val minutes = (totalSeconds % 3600) / 60
                val seconds = totalSeconds % 60
                val durationLabel = buildList {
                    if (hours > 0) add("$hours jam")
                    if (minutes > 0) add("$minutes menit")
                    if (seconds > 0) add("$seconds detik")
                }.joinToString(" ")
                showMessage("Membuka timer $durationLabel. Mulai atau simpan timer pada aplikasi Jam.")
            }
            return
        }

        if (text.contains("alarm") || text.contains("jam weker")) {
            val alarmTime = Regex(
                "(?:jam|pukul)\\s*(\\d{1,2})[:.](\\d{2})"
            ).find(text)
            if (alarmTime != null) {
                val hour = alarmTime.groupValues[1].toIntOrNull()
                val minute = alarmTime.groupValues[2].toIntOrNull()
                if (hour != null && minute != null && hour in 0..23 && minute in 0..59) {
                    val alarmIntent = Intent(android.provider.AlarmClock.ACTION_SET_ALARM).apply {
                        putExtra(android.provider.AlarmClock.EXTRA_HOUR, hour)
                        putExtra(android.provider.AlarmClock.EXTRA_MINUTES, minute)
                        putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, "Alarm dari M Asisten")
                        putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, false)
                    }
                    launchIntent(alarmIntent)
                    showMessage("Membuka pengaturan alarm pukul %02d:%02d. Simpan alarm pada aplikasi Jam.".format(hour, minute))
                } else {
                    showMessage("Waktu alarm tidak valid. Gunakan format jam 06:30.")
                }
            } else {
                launchIntent(Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS))
            }
            return
        }

        if (text.contains("kalender") || text.contains("calendar")) {
            val wantsNewEvent = text.contains("buat") ||
                text.contains("tambah") || text.contains("jadwalkan") ||
                text.contains("catat acara") || text.contains("buat acara")
            if (wantsNewEvent) {
                val eventTitle = text
                    .replace(Regex("\\b(kalender|calendar|buat|tambah|jadwalkan|acara|event|catat)\\b"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                    .ifBlank { "Acara baru" }
                val createEventIntent = Intent(
                    Intent.ACTION_INSERT,
                    android.provider.CalendarContract.Events.CONTENT_URI
                ).apply {
                    putExtra(android.provider.CalendarContract.Events.TITLE, eventTitle)
                }
                launchIntent(createEventIntent)
                showMessage("Membuka formulir kalender untuk acara: $eventTitle. Lengkapi tanggal dan waktu lalu simpan.")
            } else {
                val calendarIntent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_APP_CALENDAR)
                }
                launchIntent(calendarIntent)
            }
            return
        }

        if (text.contains("kontak") || text.contains("contacts") || text == "contact") {
            val contactsIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_APP_CONTACTS)
            }
            launchIntent(contactsIntent)
            return
        }

        if (text.contains("kalkulator") || text.contains("calculator") ||
            text.contains("hitung") || text.contains("calculate") ||
            text.startsWith("berapa ") || text.startsWith("hasil ") ||
            text.startsWith("what is ")
        ) {
            // Mendukung bilangan desimal yang diucapkan dengan kata "koma".
            val calculationText = text.replace(
                Regex("(\\d+)\\s+koma\\s+(\\d+)"),
                "$1.$2"
            )
            val calculation = Regex(
                "(\\d+(?:\\.\\d+)?)\\s*(tambah|plus|\\+|dikurangi|kurang|minus|kali|dikali|multiply|times|x|bagi|dibagi|divide)\\s*(\\d+(?:\\.\\d+)?)"
            ).find(calculationText)

            if (calculation != null) {
                val first = calculation.groupValues[1].toDoubleOrNull()
                val operation = calculation.groupValues[2]
                val second = calculation.groupValues[3].toDoubleOrNull()

                if (first == null || second == null) {
                    showMessage("Angka perhitungan tidak terbaca.")
                } else if ((operation == "bagi" || operation == "dibagi" || operation == "divide") && second == 0.0) {
                    showMessage("Tidak bisa membagi dengan nol.")
                } else {
                    val result = when (operation) {
                        "tambah", "plus", "+" -> first + second
                        "dikurangi", "kurang", "minus" -> first - second
                        "kali", "dikali", "multiply", "times", "x" -> first * second
                        else -> first / second
                    }
                    if (!result.isFinite()) {
                        showMessage("Hasil perhitungan terlalu besar.")
                    } else {
                        val formatted = java.text.DecimalFormat(
                            "#,##0.########",
                            java.text.DecimalFormatSymbols(Locale("id", "ID"))
                        ).format(result)
                        showMessage("Hasilnya $formatted")
                    }
                }
            } else if (openAppByName("kalkulator", "calculator") == AppOpenResult.NOT_FOUND) {
                showMessage("Aplikasi kalkulator tidak ditemukan")
            }
            return
        }

        if (text.contains("youtube")) {
            if (openAppByName("youtube") == AppOpenResult.NOT_FOUND) {
                showMessage("Aplikasi YouTube tidak ditemukan")
            }
            return
        }

        if (text.contains("browser") || text.contains("peramban") || text.contains("internet")) {
            val browserIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_APP_BROWSER)
            }
            launchIntent(browserIntent)
            return
        }

        // Pencarian tempat: dukung banyak kategori dan variasi ucapan alami.
        // Google Maps menentukan hasil berdasarkan lokasi perangkat saat ini.
        val placeCategories = listOf(
            "kantor polisi" to listOf("kantor polisi", "polsek", "polres", "polda", "pos polisi", "polisi"),
            "kantor TNI" to listOf("kantor tni", "koramil", "kodim"),
            "pemadam kebakaran" to listOf("pemadam kebakaran", "damkar", "pemadam"),
            "rumah sakit" to listOf("rumah sakit", "rsud", "rs", "igd"),
            "puskesmas" to listOf("puskesmas", "pusat kesehatan masyarakat"),
            "klinik" to listOf("klinik", "praktek dokter", "praktik dokter"),
            "dokter gigi" to listOf("dokter gigi", "klinik gigi"),
            "dokter hewan" to listOf("dokter hewan", "klinik hewan", "dokter binatang"),
            "apotek" to listOf("apotek", "apotik", "toko obat"),
            "laboratorium kesehatan" to listOf("laboratorium", "lab kesehatan", "lab medis"),
            "bidan" to listOf("bidan", "klinik bersalin", "rumah bersalin"),
            "ambulans" to listOf("ambulans", "ambulan"),
            "kantor PMI" to listOf("pmi", "palang merah"),
            "kantor SAR" to listOf("kantor sar", "basarnas"),
            "kantor BPBD" to listOf("bpbd", "badan penanggulangan bencana"),
            "ATM" to listOf("atm", "anjungan tunai mandiri"),
            "bank" to listOf("bank", "kantor bank"),
            "pegadaian" to listOf("pegadaian", "gadai"),
            "money changer" to listOf("money changer", "penukaran uang", "tukar uang"),
            "kantor pajak" to listOf("kantor pajak", "pajak"),
            "SPBU" to listOf("spbu", "pom bensin", "pompa bensin", "pertamina", "isi bensin", "isi bbm"),
            "SPKLU" to listOf("spklu", "cas mobil listrik", "pengisian mobil listrik", "charging station"),
            "bengkel mobil" to listOf("bengkel mobil", "servis mobil", "service mobil"),
            "bengkel motor" to listOf("bengkel motor", "servis motor", "service motor"),
            "tambal ban" to listOf("tambal ban", "tukang tambal ban", "toko ban"),
            "cuci mobil" to listOf("cuci mobil", "car wash"),
            "cuci motor" to listOf("cuci motor"),
            "dealer kendaraan" to listOf("dealer", "showroom mobil", "showroom motor"),
            "tempat parkir" to listOf("tempat parkir", "parkiran", "parkir"),
            "minimarket" to listOf("minimarket", "indomaret", "alfamart", "alfamidi"),
            "supermarket" to listOf("supermarket", "swalayan", "toserba"),
            "pasar tradisional" to listOf("pasar tradisional", "pasar"),
            "pusat perbelanjaan" to listOf("mall", "mal", "pusat perbelanjaan"),
            "toko elektronik" to listOf("toko elektronik", "toko listrik"),
            "toko bangunan" to listOf("toko bangunan", "material bangunan"),
            "toko komputer" to listOf("toko komputer", "servis komputer"),
            "restoran" to listOf("restoran", "restaurant"),
            "rumah makan" to listOf("rumah makan", "warung makan", "warteg", "tempat makan"),
            "kafe" to listOf("kafe", "cafe", "kedai kopi", "coffee shop", "kopi"),
            "restoran cepat saji" to listOf("fast food", "makanan cepat saji", "ayam goreng cepat saji"),
            "toko roti" to listOf("toko roti", "bakery", "toko kue", "toko donat"),
            "hotel" to listOf("hotel", "motel"),
            "penginapan" to listOf("penginapan", "homestay", "guest house", "guesthouse"),
            "vila" to listOf("vila", "villa", "resort"),
            "apartemen" to listOf("apartemen", "apartment"),
            "terminal bus" to listOf("terminal bus", "terminal"),
            "stasiun kereta" to listOf("stasiun kereta", "stasiun"),
            "bandara" to listOf("bandara", "airport", "lapangan terbang"),
            "pelabuhan" to listOf("pelabuhan", "dermaga"),
            "halte bus" to listOf("halte", "halte bus"),
            "sekolah" to listOf("sekolah", "sd", "smp", "sma", "smk"),
            "universitas" to listOf("universitas", "kampus", "perguruan tinggi"),
            "pesantren" to listOf("pesantren", "pondok pesantren"),
            "tempat kursus" to listOf("tempat kursus", "lembaga kursus", "bimbingan belajar", "bimbel"),
            "masjid" to listOf("masjid", "masjid besar"),
            "musala" to listOf("musala", "mushola", "surau"),
            "gereja" to listOf("gereja"),
            "pura" to listOf("pura"),
            "vihara" to listOf("vihara"),
            "klenteng" to listOf("klenteng"),
            "pantai" to listOf("pantai"),
            "taman wisata" to listOf("taman wisata", "tempat wisata", "objek wisata", "wisata"),
            "kebun binatang" to listOf("kebun binatang", "zoo"),
            "museum" to listOf("museum"),
            "air terjun" to listOf("air terjun", "curug"),
            "taman kota" to listOf("taman kota", "taman"),
            "alun-alun" to listOf("alun alun", "alun-alun"),
            "kantor desa" to listOf("kantor desa", "balai desa"),
            "kantor kelurahan" to listOf("kantor kelurahan", "kelurahan"),
            "kantor kecamatan" to listOf("kantor kecamatan", "kecamatan"),
            "kantor bupati" to listOf("kantor bupati", "kantor pemerintahan"),
            "kantor pos" to listOf("kantor pos", "pos indonesia"),
            "pengadilan" to listOf("pengadilan", "kantor pengadilan"),
            "perpustakaan" to listOf("perpustakaan", "library"),
            "lapangan futsal" to listOf("lapangan futsal", "futsal"),
            "lapangan sepak bola" to listOf("lapangan sepak bola", "lapangan bola"),
            "lapangan badminton" to listOf("lapangan badminton", "lapangan bulu tangkis", "badminton"),
            "lapangan tenis" to listOf("lapangan tenis", "tenis"),
            "lapangan padel" to listOf("lapangan padel", "padel"),
            "kolam renang" to listOf("kolam renang", "swimming pool"),
            "pusat kebugaran" to listOf("pusat kebugaran", "gym", "fitness"),
            "toilet umum" to listOf("toilet umum", "wc umum", "kamar mandi umum"),
            "laundry" to listOf("laundry", "tempat cuci pakaian"),
            "pangkas rambut" to listOf("pangkas rambut", "barbershop", "tukang cukur"),
            "salon" to listOf("salon", "salon kecantikan"),
            "penjahit" to listOf("penjahit", "tailor"),
            "fotokopi" to listOf("fotokopi", "photocopy"),
            "percetakan" to listOf("percetakan", "print"),
            "tempat penitipan anak" to listOf("penitipan anak", "daycare", "tempat penitipan anak")
        )
        val locationAction = Regex(
            "^(?:tolong\\s+)?(?:carikan|cari|temukan|di mana|dimana|tunjukkan|tampilkan|buka|arah ke|rute ke|navigasi ke|antar saya ke)\\b"
        ).containsMatchIn(text)
        val nearbyRequest = text.contains("terdekat") ||
            text.contains("di sekitar saya") || text.contains("di sekitar sini") ||
            text.contains("di dekat saya") || text.contains("dekat sini") ||
            text.contains("near me") || text.contains("nearby") ||
            (locationAction && placeCategories.any { entry ->
                entry.second.any { alias -> text.contains(alias) }
            })

        if (nearbyRequest) {
            var nearbyQuery = text
                .replace(
                    Regex("^(?:tolong\\s+)?(?:carikan|cari|temukan|di mana|dimana|tunjukkan|tampilkan|buka|arah ke|rute ke|navigasi ke|antar saya ke|kasih tahu)\\s*"),
                    ""
                )
                .replace(
                    Regex("\\s+(?:terdekat|di sekitar saya|di sekitar sini|di dekat saya|dekat sini|near me|nearby)$"),
                    ""
                )
                .trim()
            val matchedCategory = placeCategories.firstOrNull { entry ->
                entry.second.any { alias -> nearbyQuery.contains(alias) }
            }
            if (matchedCategory != null) nearbyQuery = matchedCategory.first
            if (nearbyQuery.isNotBlank() && nearbyQuery !in setOf("terdekat", "nearby", "near me")) {
                val query = Uri.encode(nearbyQuery)
                val mapsSearchIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://www.google.com/maps/search/?api=1&query=$query")
                ).apply {
                    setPackage("com.google.android.apps.maps")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    if (mapsSearchIntent.resolveActivity(packageManager) == null) {
                        showMessage("Aplikasi Google Maps tidak ditemukan. Pencarian tidak dialihkan ke aplikasi peta lain.")
                    } else {
                        startActivity(mapsSearchIntent)
                        showMessage("Mencari $nearbyQuery melalui Google Maps.")
                    }
                } catch (_: Exception) {
                    showMessage("Google Maps tidak dapat dibuka. Tidak ada layanan peta lain yang digunakan.")
                }
                return
            }
        }

        if (text.contains("peta") || text.contains("maps") ||
            text.contains("navigasi") || text.contains("google map") ||
            text.startsWith("arah ") || text.startsWith("rute ") ||
            text.startsWith("cari lokasi ")
        ) {
            val destination = text.replace(
                Regex("^(?:peta|maps|google maps?|navigasi|arah|rute|cari lokasi)(?:\\s+(?:ke|menuju|to))?\\s*"),
                ""
            ).trim()
            if (destination.isNotBlank()) {
                val mapsIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://www.google.com/maps/search/?api=1&query=${Uri.encode(destination)}")
                ).apply {
                    setPackage("com.google.android.apps.maps")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    if (mapsIntent.resolveActivity(packageManager) == null) {
                        showMessage("Aplikasi Google Maps tidak ditemukan. Tidak ada aplikasi peta lain yang digunakan.")
                    } else {
                        startActivity(mapsIntent)
                        showMessage("Membuka pencarian $destination melalui Google Maps.")
                    }
                } catch (_: Exception) {
                    showMessage("Google Maps tidak dapat dibuka.")
                }
            } else {
                val mapsLaunchIntent = packageManager.getLaunchIntentForPackage("com.google.android.apps.maps")
                if (mapsLaunchIntent != null) startActivity(mapsLaunchIntent)
                else showMessage("Aplikasi Google Maps tidak ditemukan.")
            }
            return
        }

        if (text.contains("menu utama") ||
            text.contains("main screen") ||
            text.contains("home screen") ||
            text == "home" ||
            text == "buka home" ||
            text.contains("layar utama") ||
            text.contains("halaman utama")
        ) {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            startActivity(intent)
            return
        }

        if (text.contains("video") || text.contains("rekam") || text.contains("record")) {
            openVideoRecorder()
            return
        }

        if (text.contains("kamera") || text.contains("camera") || text == "foto" || text.contains("photo")) {
            openCameraApp()
            return
        }

        if (text.contains("galeri") || text.contains("album") || text.contains("gallery")) {
            if (openAppByName("galeri", "gallery", "photos", "foto") == AppOpenResult.NOT_FOUND) {
                launchIntent(
                    Intent(Intent.ACTION_VIEW).apply {
                        type = "image/*"
                    }
                )
            }
            return
        }

        // Panggilan suara selalu membuka dialer dengan nomor terisi.
        // Pengguna tetap menekan tombol panggil sendiri; aplikasi tidak menelepon otomatis.
        val phoneNumberMatch = Regex("(?:\\+?\\d[\\d\\s().-]{6,}\\d)")
            .find(command.trim())
        val spokenPhoneNumber = phoneNumberMatch?.value
            ?.replace(Regex("[^+0-9]"), "")
            ?.takeIf { it.count { ch -> ch.isDigit() } in 8..15 }

        if (text.contains("telepon") ||
            text.contains("panggilan") ||
            text.contains("dialer") ||
            text.contains("phone") ||
            text.contains("call") ||
            text.contains("panggil")
        ) {
            val dialIntent = if (spokenPhoneNumber != null) {
                Intent(Intent.ACTION_DIAL, Uri.parse("tel:$spokenPhoneNumber"))
            } else {
                Intent(Intent.ACTION_DIAL)
            }
            launchIntent(dialIntent)
            return
        }

        // Perintah "pesan" hanya membuka aplikasi pesan bawaan.
        // Tidak membuat draf SMS atau mengirim pesan.
        if (text == "pesan" ||
            text.contains("messages") ||
            text.contains("message") ||
            text.contains("sms") ||
            text.contains("pesan")
        ) {
            openMessagingApp()
            return
        }

        // Membuka halaman pengaturan suara dan audio Android.
        if (
            text == "buka pengaturan suara" ||
            text == "pengaturan suara hp" ||
            text == "atur pengaturan suara" ||
            text == "buka pengaturan audio" ||
            text == "pengaturan audio hp" ||
            text == "atur nada dering hp"
        ) {
            openSettings(Settings.ACTION_SOUND_SETTINGS)
            return
        }

        // Membuka halaman info aplikasi M Launcher Voice untuk mengelola izin dan penyimpanan.
        if (
            text == "buka info aplikasi m" ||
            text == "info aplikasi m launcher voice" ||
            text == "pengaturan aplikasi m" ||
            text == "buka pengaturan aplikasi m" ||
            text == "izin aplikasi m launcher voice" ||
            text == "kelola izin aplikasi ini" ||
            text == "buka detail aplikasi ini"
        ) {
            try {
                val appDetailsIntent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:$packageName")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(appDetailsIntent)
            } catch (_: Exception) {
                showMessage("Halaman informasi aplikasi tidak dapat dibuka.")
            }
            return
        }

        // Membuka pengaturan notifikasi khusus M Launcher Voice.
        if (
            text == "buka pengaturan notifikasi aplikasi m" ||
            text == "pengaturan notifikasi m launcher voice" ||
            text == "buka pengaturan notifikasi m launcher voice" ||
            text == "atur notifikasi aplikasi ini" ||
            text == "izin notifikasi aplikasi m" ||
            text == "pengaturan pemberitahuan aplikasi m" ||
            text == "buka pengaturan pemberitahuan aplikasi m"
        ) {
            try {
                val notificationIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                } else {
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.parse("package:$packageName")
                    )
                }
                notificationIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(notificationIntent)
            } catch (_: Exception) {
                showMessage("Pengaturan notifikasi aplikasi tidak dapat dibuka.")
            }
            return
        }

        // Membuka halaman pengaturan tampilan layar Android.
        if (
            text == "buka pengaturan tampilan" ||
            text == "pengaturan tampilan hp" ||
            text == "buka pengaturan layar" ||
            text == "atur tampilan hp" ||
            text == "pengaturan display hp"
        ) {
            openSettings(Settings.ACTION_DISPLAY_SETTINGS)
            return
        }

        // Membuka halaman pengelolaan aplikasi yang terpasang pada perangkat.
        if (
            text == "buka kelola aplikasi" ||
            text == "pengelolaan aplikasi hp" ||
            text == "manajemen aplikasi hp" ||
            text == "atur aplikasi terpasang" ||
            text == "pengaturan aplikasi terpasang" ||
            text == "buka daftar aplikasi terpasang"
        ) {
            openSettings(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS)
            return
        }

        // Membuka halaman pengaturan keamanan Android.
        if (
            text == "buka pengaturan keamanan" ||
            text == "pengaturan keamanan hp" ||
            text == "atur keamanan perangkat" ||
            text == "buka keamanan android" ||
            text == "pengaturan security hp"
        ) {
            openSettings(Settings.ACTION_SECURITY_SETTINGS)
            return
        }

        // Membuka pengaturan akses penggunaan aplikasi Android.
        if (
            text == "buka akses penggunaan aplikasi" ||
            text == "pengaturan akses penggunaan" ||
            text == "izin akses penggunaan aplikasi" ||
            text == "atur akses penggunaan hp" ||
            text == "buka usage access" ||
            text == "pengaturan usage access"
        ) {
            openSettings(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            return
        }

        // Membuka halaman penggunaan data seluler dan Wi-Fi Android.
        if (
            text == "buka penggunaan data" ||
            text == "pengaturan penggunaan data" ||
            text == "cek pemakaian data internet" ||
            text == "pengaturan data seluler" ||
            text == "buka penggunaan data seluler" ||
            text == "atur pemakaian kuota internet" ||
            text == "cek penggunaan kuota"
        ) {
            openSettings(Settings.ACTION_DATA_USAGE_SETTINGS)
            return
        }

        // Membuka halaman pengaturan privasi Android jika didukung versi sistem.
        if (
            text == "buka pengaturan privasi" ||
            text == "pengaturan privasi hp" ||
            text == "atur privasi perangkat" ||
            text == "buka privasi android" ||
            text == "pengaturan privacy hp"
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                openSettings(Settings.ACTION_PRIVACY_SETTINGS)
            } else {
                openSettings(Settings.ACTION_SETTINGS)
            }
            return
        }

        // Membuka pengaturan tanggal dan waktu Android.
        if (
            text == "buka pengaturan tanggal dan waktu" ||
            text == "pengaturan tanggal hp" ||
            text == "pengaturan waktu hp" ||
            text == "atur tanggal dan jam" ||
            text == "ubah jam dan tanggal hp" ||
            text == "buka pengaturan jam"
        ) {
            openSettings(Settings.ACTION_DATE_SETTINGS)
            return
        }

        // Membuka halaman pengaturan penyimpanan internal Android.
        if (
            text == "buka pengaturan penyimpanan" ||
            text == "pengaturan penyimpanan hp" ||
            text == "kelola penyimpanan perangkat" ||
            text == "buka storage hp" ||
            text == "atur ruang penyimpanan"
        ) {
            openSettings(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
            return
        }

        // Membuka halaman pengaturan NFC Android.
        if (
            text == "buka pengaturan nfc" ||
            text == "pengaturan nfc hp" ||
            text == "atur nfc perangkat" ||
            text == "buka pengaturan pembayaran nfc" ||
            text == "pengaturan near field communication"
        ) {
            openSettings(Settings.ACTION_NFC_SETTINGS)
            return
        }

        // Membuka halaman Opsi Pengembang Android.
        if (
            text == "buka opsi pengembang" ||
            text == "buka pengaturan developer" ||
            text == "pengaturan developer hp" ||
            text == "developer options hp" ||
            text == "buka mode developer"
        ) {
            openSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            return
        }

        // Membuka halaman Tentang Ponsel atau informasi perangkat di pengaturan Android.
        if (
            text == "buka tentang ponsel" ||
            text == "pengaturan tentang ponsel" ||
            text == "buka info perangkat" ||
            text == "tentang hp" ||
            text == "about phone" ||
            text == "informasi perangkat di pengaturan"
        ) {
            openSettings(Settings.ACTION_DEVICE_INFO_SETTINGS)
            return
        }

        // Pengaturan lokasi/GPS ditangani satu kali pada blok khusus di bawah,
        // setelah pemeriksaan perintah status lokasi agar tidak bertabrakan.

        // Semua alias aksesibilitas diarahkan ke satu fungsi pembuka pengaturan.
        if (
            text == "pengaturan aksesibilitas" ||
            text == "aksesibilitas" ||
            text == "atur aksesibilitas" ||
            text == "buka aksesibilitas" ||
            text == "buka pengaturan aksesibilitas" ||
            text == "pengaturan aksesibilitas hp" ||
            text == "atur aksesibilitas hp" ||
            text == "fitur aksesibilitas" ||
            text == "buka menu aksesibilitas" ||
            text == "pengaturan kemudahan akses"
        ) {
            showMessage("Membuka pengaturan aksesibilitas perangkat...")
            openSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            return
        }

        // Semua alias keyboard diarahkan ke satu fungsi pembuka pengaturan input.
        if (
            text == "pengaturan keyboard" ||
            text == "keyboard" ||
            text == "atur keyboard" ||
            text == "buka keyboard" ||
            text == "buka pengaturan keyboard" ||
            text == "pengaturan keyboard hp" ||
            text == "ubah keyboard hp" ||
            text == "ganti keyboard hp" ||
            text == "atur keyboard hp" ||
            text == "buka pengaturan papan ketik"
        ) {
            showMessage("Membuka pengaturan keyboard perangkat...")
            openSettings(Settings.ACTION_INPUT_METHOD_SETTINGS)
            return
        }

        // Membuka pengaturan sinkronisasi akun Android.
        if (
            text == "pengaturan akun" ||
            text == "akun" ||
            text == "atur akun" ||
            text == "buka akun"
        ) {
            openSettings(Settings.ACTION_SYNC_SETTINGS)
            return
        }

        if (text.contains("pengaturan") || text.contains("setelan") || text.contains("settings")) {
            openSettings(Settings.ACTION_SETTINGS)
            return
        }

        if (text.contains("status izin mikrofon") ||
            text.contains("izin mikrofon") ||
            text.contains("cek mikrofon") ||
            text.contains("akses mikrofon") ||
            text.contains("permission microphone")
        ) {
            try {
                val microphoneGranted =
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (microphoneGranted) {
                    showMessage("Izin mikrofon untuk M Asisten sudah diberikan.")
                } else {
                    showMessage("Izin mikrofon untuk M Asisten belum diberikan. Fitur perintah suara memerlukan izin ini.")
                }
            } catch (_: Exception) {
                showMessage("Maaf, status izin mikrofon tidak dapat diperiksa.")
            }
            return
        }

        if (text.contains("status izin overlay") ||
            text.contains("status overlay") ||
            text.contains("cek izin overlay") ||
            text.contains("izin tampil di atas aplikasi") ||
            text.contains("izin tampilan di atas aplikasi") ||
            text.contains("izin jendela mengambang") ||
            text.contains("tampilan di atas aplikasi")
        ) {
            try {
                val overlayAllowed = android.provider.Settings.canDrawOverlays(this)
                if (overlayAllowed) {
                    showMessage("Izin tampil di atas aplikasi untuk M Asisten sudah diberikan. Tombol mengambang dapat ditampilkan.")
                } else {
                    showMessage("Izin tampil di atas aplikasi untuk M Asisten belum diberikan. Tombol mengambang memerlukan izin ini.")
                }
            } catch (_: Exception) {
                showMessage("Maaf, status izin tampilan di atas aplikasi tidak dapat diperiksa.")
            }
            return
        }

        if (text.contains("status izin pengaturan") ||
            text.contains("status izin ubah pengaturan") ||
            text.contains("cek izin pengaturan sistem") ||
            text.contains("izin kecerahan") ||
            text.contains("izin mengubah kecerahan") ||
            text.contains("write settings") ||
            text.contains("ubah pengaturan sistem")
        ) {
            try {
                val canWriteSettings = android.provider.Settings.System.canWrite(this)
                if (canWriteSettings) {
                    showMessage("Izin mengubah pengaturan sistem untuk M Asisten sudah diberikan. Pengaturan seperti kecerahan layar dapat diubah.")
                } else {
                    showMessage("Izin mengubah pengaturan sistem untuk M Asisten belum diberikan. Fitur pengaturan seperti kecerahan layar memerlukan izin ini.")
                }
            } catch (_: Exception) {
                showMessage("Maaf, status izin mengubah pengaturan sistem tidak dapat diperiksa.")
            }
            return
        }

        if (text.contains("status optimasi baterai") ||
            text.contains("optimasi baterai") ||
            text.contains("pengoptimalan baterai") ||
            text.contains("hemat baterai untuk aplikasi") ||
            text.contains("pembatasan baterai") ||
            text.contains("battery optimization") ||
            text.contains("battery optimizations")
        ) {
            try {
                val powerManager = getSystemService(POWER_SERVICE) as android.os.PowerManager
                val ignoringOptimizations = powerManager.isIgnoringBatteryOptimizations(packageName)
                if (ignoringOptimizations) {
                    showMessage("M Asisten dikecualikan dari optimasi baterai. Sistem tidak menerapkan pembatasan optimasi baterai pada aplikasi ini.")
                } else {
                    showMessage("M Asisten masih mengikuti optimasi baterai Android. Sistem dapat membatasi aktivitas latar belakang aplikasi.")
                }
            } catch (_: Exception) {
                showMessage("Maaf, status optimasi baterai tidak dapat diperiksa.")
            }
            return
        }

        if (text.contains("status notifikasi") ||
            text.contains("notifikasi aplikasi") ||
            text.contains("izin notifikasi") ||
            text.contains("cek notifikasi") ||
            text.contains("pemberitahuan aplikasi")
        ) {
            try {
                val notificationManager = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
                val notificationsEnabled = notificationManager.areNotificationsEnabled()
                val postPermissionGranted =
                    android.os.Build.VERSION.SDK_INT < 33 ||
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                val message = when {
                    !notificationsEnabled -> "Notifikasi untuk M Asisten sedang diblokir di pengaturan aplikasi."
                    !postPermissionGranted -> "Izin notifikasi M Asisten belum diberikan."
                    else -> "Notifikasi M Asisten diizinkan dan tidak diblokir."
                }
                showMessage(message)
            } catch (_: Exception) {
                showMessage("Maaf, status notifikasi aplikasi tidak dapat dibaca.")
            }
            return
        }

        if (text.contains("kartu sd") ||
            text.contains("memori eksternal") ||
            text.contains("penyimpanan eksternal") ||
            text.contains("cek sd card") ||
            text.contains("sd card")
        ) {
            try {
                val removableStorage = getExternalFilesDirs(null)
                    .filterNotNull()
                    .firstOrNull { android.os.Environment.isExternalStorageRemovable(it) }
                if (removableStorage == null) {
                    showMessage("Kartu SD eksternal tidak terdeteksi pada perangkat ini.")
                } else {
                    val state = android.os.Environment.getExternalStorageState(removableStorage)
                    if (state == android.os.Environment.MEDIA_MOUNTED ||
                        state == android.os.Environment.MEDIA_MOUNTED_READ_ONLY
                    ) {
                        val stat = android.os.StatFs(removableStorage.path)
                        val totalGb = stat.totalBytes / (1024.0 * 1024.0 * 1024.0)
                        val freeGb = stat.availableBytes / (1024.0 * 1024.0 * 1024.0)
                        val totalText = String.format(java.util.Locale("id", "ID"), "%.1f", totalGb)
                        val freeText = String.format(java.util.Locale("id", "ID"), "%.1f", freeGb)
                        showMessage("Kartu SD terdeteksi dan dapat dibaca. Kapasitas sekitar $totalText gigabita, ruang tersedia $freeText gigabita.")
                    } else {
                        showMessage("Slot penyimpanan eksternal terdeteksi, tetapi kartu SD tidak siap digunakan. Status: $state.")
                    }
                }
            } catch (_: Exception) {
                showMessage("Maaf, status kartu SD tidak dapat diperiksa.")
            }
            return
        }

        if (text.contains("sensor hp") ||
            text.contains("sensor perangkat") ||
            text.contains("sensor apa saja") ||
            text.contains("cek sensor") ||
            text.contains("sensor tersedia") ||
            text.contains("daftar sensor")
        ) {
            try {
                val sensorManager = getSystemService(SENSOR_SERVICE) as android.hardware.SensorManager
                val sensorTypes = listOf(
                    android.hardware.Sensor.TYPE_ACCELEROMETER to "akselerometer",
                    android.hardware.Sensor.TYPE_GYROSCOPE to "giroskop",
                    android.hardware.Sensor.TYPE_PROXIMITY to "proximity",
                    android.hardware.Sensor.TYPE_LIGHT to "cahaya",
                    android.hardware.Sensor.TYPE_MAGNETIC_FIELD to "magnetometer",
                    android.hardware.Sensor.TYPE_PRESSURE to "tekanan udara",
                    android.hardware.Sensor.TYPE_ROTATION_VECTOR to "rotasi"
                )
                val availableSensors = sensorTypes
                    .filter { sensorManager.getDefaultSensor(it.first) != null }
                    .map { it.second }
                if (availableSensors.isEmpty()) {
                    showMessage("Tidak ditemukan sensor utama yang didukung pada perangkat ini.")
                } else {
                    showMessage("Sensor yang tersedia: " + availableSensors.joinToString(", ") + ".")
                }
            } catch (_: Exception) {
                showMessage("Maaf, daftar sensor perangkat tidak dapat dibaca.")
            }
            return
        }

        if (text.contains("resolusi layar") ||
            text.contains("cek resolusi") ||
            text.contains("ukuran layar") ||
            text.contains("berapa resolusi") ||
            text.contains("display resolution") ||
            text.contains("pixel layar")
        ) {
            try {
                val displayMetrics = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                (getSystemService(WINDOW_SERVICE) as android.view.WindowManager)
                    .defaultDisplay.getRealMetrics(displayMetrics)
                val width = displayMetrics.widthPixels
                val height = displayMetrics.heightPixels
                val density = displayMetrics.densityDpi
                showMessage("Resolusi layar perangkat ini $width kali $height piksel, dengan kepadatan $density DPI.")
            } catch (_: Exception) {
                showMessage("Maaf, informasi resolusi layar tidak dapat dibaca.")
            }
            return
        }

        if (text.contains("waktu layar mati") ||
            text.contains("timeout layar") ||
            text.contains("screen timeout") ||
            text.contains("durasi layar aktif") ||
            text.contains("berapa lama layar mati") ||
            text.contains("layar mati setelah")
        ) {
            try {
                val timeoutMs = android.provider.Settings.System.getInt(
                    contentResolver,
                    android.provider.Settings.System.SCREEN_OFF_TIMEOUT,
                    30000
                ).toLong().coerceAtLeast(0L)
                val totalSeconds = timeoutMs / 1000L
                val minutes = totalSeconds / 60L
                val seconds = totalSeconds % 60L
                val durationText = when {
                    minutes > 0 && seconds > 0 -> "$minutes menit $seconds detik"
                    minutes > 0 -> "$minutes menit"
                    else -> "$seconds detik"
                }
                showMessage("Layar diatur mati otomatis setelah $durationText tidak digunakan.")
            } catch (_: Exception) {
                showMessage("Maaf, pengaturan waktu layar mati tidak dapat dibaca.")
            }
            return
        }

        if (text.contains("status getaran") ||
            text.contains("cek getaran") ||
            text.contains("mode getar") ||
            text.contains("getaran perangkat") ||
            text.contains("vibrate mode") ||
            text.contains("status vibrasi")
        ) {
            try {
                val audioManager = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
                val ringerMode = audioManager.ringerMode
                val vibrateSetting = android.provider.Settings.System.getInt(
                    contentResolver,
                    android.provider.Settings.System.VIBRATE_WHEN_RINGING,
                    0
                )
                val description = when (ringerMode) {
                    android.media.AudioManager.RINGER_MODE_SILENT -> "mode senyap aktif"
                    android.media.AudioManager.RINGER_MODE_VIBRATE -> "mode getar aktif"
                    android.media.AudioManager.RINGER_MODE_NORMAL ->
                        if (vibrateSetting == 1) "mode suara aktif dan getar saat dering diaktifkan"
                        else "mode suara aktif dan getar saat dering nonaktif"
                    else -> "mode dering tidak diketahui"
                }
                showMessage("Status suara dan getaran: $description.")
            } catch (_: Exception) {
                showMessage("Maaf, status suara dan getaran tidak dapat dibaca.")
            }
            return
        }

        if (text.contains("status kecerahan layar") ||
            text.contains("cek kecerahan layar") ||
            text.contains("berapa persen kecerahan") ||
            text.contains("tingkat kecerahan layar") ||
            text.contains("brightness layar") ||
            text.contains("status brightness")
        ) {
            try {
                val brightness = android.provider.Settings.System.getInt(
                    contentResolver,
                    android.provider.Settings.System.SCREEN_BRIGHTNESS,
                    0
                ).coerceIn(0, 255)
                val percent = kotlin.math.round(brightness * 100.0 / 255.0).toInt()
                val brightnessMode = android.provider.Settings.System.getInt(
                    contentResolver,
                    android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE,
                    android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
                val modeText = if (
                    brightnessMode == android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                ) "mode kecerahan otomatis aktif" else "mode kecerahan manual"
                showMessage("Nilai pengaturan kecerahan layar $percent persen, $modeText.")
            } catch (_: Exception) {
                showMessage("Maaf, pengaturan kecerahan layar tidak dapat dibaca.")
            }
            return
        }

        if (text.contains("refresh rate") ||
            text.contains("refresh layar") ||
            text.contains("berapa hz layar") ||
            text.contains("kecepatan refresh layar") ||
            text.contains("frekuensi layar") ||
            text.contains("hz layar")
        ) {
            try {
                val windowManager = getSystemService(WINDOW_SERVICE) as android.view.WindowManager
                val refreshRate = windowManager.defaultDisplay.refreshRate
                if (refreshRate > 0f) {
                    val refreshText = String.format(java.util.Locale("id", "ID"), "%.1f", refreshRate)
                    showMessage("Refresh rate layar saat ini sekitar $refreshText hertz.")
                } else {
                    showMessage("Informasi refresh rate layar tidak tersedia.")
                }
            } catch (_: Exception) {
                showMessage("Maaf, refresh rate layar tidak dapat dibaca.")
            }
            return
        }

        if (text.contains("status rotasi layar") ||
            text.contains("cek rotasi layar") ||
            text.contains("rotasi otomatis") ||
            text.contains("putar otomatis") ||
            text.contains("auto rotate") ||
            text.contains("layar berputar otomatis")
        ) {
            try {
                val rotationEnabled = android.provider.Settings.System.getInt(
                    contentResolver,
                    android.provider.Settings.System.ACCELEROMETER_ROTATION,
                    0
                ) == 1
                showMessage(
                    if (rotationEnabled) {
                        "Rotasi otomatis layar sedang aktif."
                    } else {
                        "Rotasi otomatis layar sedang nonaktif. Layar terkunci pada orientasi saat ini."
                    }
                )
            } catch (_: Exception) {
                showMessage("Maaf, status rotasi otomatis layar tidak dapat dibaca.")
            }
            return
        }

        if (
            text.contains("posisi saya") ||
            text.contains("lokasi saya") ||
            text.contains("posisi sendiri") ||
            text.contains("lokasi sendiri") ||
            text.contains("buka posisi") ||
            text.contains("buka lokasi") ||
            text.contains("tampilkan posisi") ||
            text.contains("tampilkan lokasi") ||
            text.contains("lihat posisi saya") ||
            text.contains("di mana saya") ||
            text.contains("dimana saya") ||
            text.contains("saya ada di mana") ||
            text.contains("saya ada dimana") ||
            text.contains("tunjukkan posisi") ||
            text.contains("cek posisi saya") ||
            text.contains("my location") ||
            text.contains("where am i")
        ) {
            // Perintah posisi diri selalu membuka titik koordinat di aplikasi peta.
            getCurrentUserLocation(openInMaps = true)
            return
        }

        if (text.contains("status lokasi") ||
            text.contains("cek lokasi") ||
            text.contains("status gps") ||
            text.contains("cek gps") ||
            text.contains("gps aktif") ||
            text.contains("gps menyala") ||
            text.contains("lokasi aktif") ||
            text.contains("layanan lokasi")
        ) {
            try {
                val locationManager = getSystemService(
                    android.content.Context.LOCATION_SERVICE
                ) as android.location.LocationManager
                if (locationManager.isLocationEnabled) {
                    showMessage("Layanan lokasi perangkat sedang aktif.")
                } else {
                    showMessage("Layanan lokasi perangkat sedang nonaktif.")
                }
            } catch (_: Exception) {
                showMessage("Status layanan lokasi tidak dapat dibaca pada perangkat ini.")
            }
            return
        }

        if (text.contains("lokasi") || text.contains("location") || text.contains("gps")) {
            openSettings(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            return
        }

        if (text.contains("status mode pesawat") ||
            text.contains("cek mode pesawat") ||
            text.contains("mode pesawat aktif") ||
            text.contains("mode pesawat menyala") ||
            text.contains("mode pesawat mati") ||
            text.contains("status airplane") ||
            text.contains("flight mode aktif")
        ) {
            try {
                val airplaneMode = android.provider.Settings.Global.getInt(
                    contentResolver,
                    android.provider.Settings.Global.AIRPLANE_MODE_ON,
                    0
                )
                if (airplaneMode == 1) {
                    showMessage("Mode pesawat sedang aktif.")
                } else {
                    showMessage("Mode pesawat sedang nonaktif.")
                }
            } catch (_: Exception) {
                showMessage("Status mode pesawat tidak dapat dibaca pada perangkat ini.")
            }
            return
        }

        val asksNfcSettings = text.contains("pengaturan nfc") ||
            text.contains("atur nfc") || text.contains("buka nfc")
        if (!asksNfcSettings && (
            text.contains("nfc") ||
            text.contains("near field communication") ||
            text.contains("status pembayaran nirsentuh")
        )) {
            try {
                val nfcAdapter = android.nfc.NfcAdapter.getDefaultAdapter(this)
                when {
                    nfcAdapter == null -> showMessage("Perangkat ini tidak memiliki fitur NFC.")
                    nfcAdapter.isEnabled -> showMessage("NFC tersedia dan sedang aktif.")
                    else -> showMessage("NFC tersedia, tetapi sedang nonaktif.")
                }
            } catch (_: Exception) {
                showMessage("Status NFC tidak dapat dibaca pada perangkat ini.")
            }
            return
        }

        if (text.contains("pesawat") || text.contains("airplane") || text.contains("flight mode")) {
            openSettings(Settings.ACTION_AIRPLANE_MODE_SETTINGS)
            return
        }

        val target = text
            .replace(Regex("\\b(aplikasi|app|program)\\b"), " ")
            .replace(Regex("\\b(buka|bukakan|jalankan|jalankanlah|mulai|akses|tolong|dong|ya|please)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (target.isNotBlank()) {
            // Alias ucapan umum dipetakan ke label aplikasi; pencarian tetap
            // menggunakan PackageManager dan tetap melewati pembatas VIP+.
            val appAliases = mapOf(
                "wa" to arrayOf("WhatsApp"),
                "w a" to arrayOf("WhatsApp"),
                "whatsapp" to arrayOf("WhatsApp"),
                "ig" to arrayOf("Instagram"),
                "instagram" to arrayOf("Instagram"),
                "fb" to arrayOf("Facebook"),
                "facebook" to arrayOf("Facebook"),
                "yt" to arrayOf("YouTube"),
                "youtube" to arrayOf("YouTube"),
                "chrome" to arrayOf("Chrome", "Google Chrome"),
                "maps" to arrayOf("Maps", "Google Maps"),
                "google maps" to arrayOf("Maps", "Google Maps"),
                "gmail" to arrayOf("Gmail"),
                "tiktok" to arrayOf("TikTok"),
                "telegram" to arrayOf("Telegram"),
                "spotify" to arrayOf("Spotify"),
                "accesskai" to arrayOf("Access by KAI", "AccessKAI", "Access Kai", "KAI Access"),
                "access kai" to arrayOf("Access by KAI", "AccessKAI", "Access Kai", "KAI Access"),
                "access by kai" to arrayOf("Access by KAI", "AccessKAI", "Access Kai", "KAI Access"),
                "kai access" to arrayOf("Access by KAI", "AccessKAI", "Access Kai", "KAI Access"),
                "byu" to arrayOf("by.U", "by U", "b.y.u"),
                "by u" to arrayOf("by.U", "by U", "b.y.u"),
                "b y u" to arrayOf("by.U", "by U", "b.y.u"),
                "ikd" to arrayOf("Identitas Kependudukan Digital", "IKD"),
                "i k d" to arrayOf("Identitas Kependudukan Digital", "IKD"),
                "identitas kependudukan digital" to arrayOf("Identitas Kependudukan Digital", "IKD")
            )
            val aliases = appAliases[target] ?: arrayOf(target)
            if (openAppByName(*aliases) == AppOpenResult.NOT_FOUND) {
                showMessage("Aplikasi $target tidak ditemukan atau tidak tersedia pada mode ini")
            }
        } else {
            showMessage("Perintah tidak dikenali")
        }
    }

    // Menemukan aplikasi yang benar-benar dapat dibuka pada perangkat.
    // Mode Standar hanya menampilkan aplikasi sistem; VIP+ menampilkan seluruh
    // aplikasi launcher yang terlihat oleh Android Package Visibility.
    private fun showAvailableApps() {
        try {
            val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val activities = if (Build.VERSION.SDK_INT >= 33) {
                packageManager.queryIntentActivities(
                    launcherIntent,
                    PackageManager.ResolveInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(launcherIntent, 0)
            }

            val available = activities.mapNotNull { info ->
                val targetPackage = info.activityInfo.packageName
                if (targetPackage == packageName) {
                    null
                } else {
                    info.loadLabel(packageManager).toString().trim()
                }
            }.filter { it.isNotBlank() }
                .distinctBy { it.lowercase(Locale("id", "ID")) }
                .sortedBy { it.lowercase(Locale("id", "ID")) }

            if (available.isEmpty()) {
                showMessage("Belum ada aplikasi yang dapat ditampilkan")
                return
            }

            val visible = available.take(8)
            val remaining = available.size - visible.size
            val modeLabel = if (vipMode) "VIP" else "Standar"
            val suffix = if (remaining > 0) " dan $remaining aplikasi lainnya" else ""
            showMessage(
                "Aplikasi $modeLabel (${available.size}): " +
                    visible.joinToString(", ") + suffix
            )
        } catch (_: Exception) {
            showMessage("Daftar aplikasi tidak dapat dibaca oleh Android")
        }
    }

    private fun openVideoRecorder() {
        val videoIntent = Intent("android.media.action.VIDEO_CAPTURE").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        launchIntent(videoIntent)
    }

    private fun openCameraApp() {
        val cameraIntent = Intent("android.media.action.STILL_IMAGE_CAMERA").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val fallbackIntent = Intent("android.media.action.IMAGE_CAPTURE").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            // Lewat pemeriksaan paket agar Standar hanya membuka kamera bawaan.
            val resolved = packageManager.resolveActivity(
                cameraIntent,
                PackageManager.MATCH_DEFAULT_ONLY
            )
            if (resolved != null) {
                launchIntent(cameraIntent)
            } else {
                launchIntent(fallbackIntent)
            }
        } catch (_: Exception) {
            showMessage("Aplikasi kamera tidak dapat dibuka")
        }
    }

    private fun openMessagingApp() {
        val mainIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_APP_MESSAGING)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val fallbackIntent = Intent(
            Intent.ACTION_SENDTO,
            Uri.parse("smsto:")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        try {
            val resolved = packageManager.resolveActivity(
                mainIntent,
                PackageManager.MATCH_DEFAULT_ONLY
            )
            if (resolved != null) {
                launchIntent(mainIntent)
            } else {
                launchIntent(fallbackIntent)
            }
        } catch (_: Exception) {
            showMessage("Aplikasi pesan/SMS tidak dapat dibuka")
        }
    }

    private fun openHotspotSettings() {
        val actions = listOf(
            "android.settings.TETHER_SETTINGS",
            "android.settings.WIRELESS_SETTINGS"
        )

        for (action in actions) {
            try {
                startActivity(
                    Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
             return
            } catch (_: Exception) {
                // Try the next supported settings screen.
            }
        }
        showMessage("Pengaturan hotspot tidak dapat dibuka")
    }

    private fun setScreenBrightnessPercent(percent: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            !Settings.System.canWrite(this)
        ) {
            showMessage("Izinkan M Asisten mengubah kecerahan layar")
            val permissionIntent = Intent(
                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                Uri.parse("package:$packageName")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                startActivity(permissionIntent)
            } catch (_: Exception) {
                showMessage("Izin perubahan kecerahan tidak dapat dibuka")
            }
            return
        }

        try {
            val safePercent = percent.coerceIn(0, 100)
            val target = (safePercent * 255 / 100.0).toInt().coerceIn(10, 255)
            Settings.System.putInt(
                contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            val saved = Settings.System.putInt(
                contentResolver,
                Settings.System.SCREEN_BRIGHTNESS,
                target
            )
            if (saved) {
                showMessage("Kecerahan layar diatur ke $safePercent persen")
            } else {
                showMessage("Kecerahan tidak berhasil diubah")
            }
        } catch (_: Exception) {
            showMessage("Kecerahan tidak dapat diubah. Periksa izin aplikasi.")
        }
    }

    private fun adjustScreenBrightness(change: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            !Settings.System.canWrite(this)
        ) {
            showMessage("Izinkan M Asisten mengubah kecerahan layar")
            val permissionIntent = Intent(
                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                Uri.parse("package:$packageName")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                startActivity(permissionIntent)
            } catch (_: Exception) {
                showMessage("Izin perubahan kecerahan tidak dapat dibuka")
            }
            return
        }

        try {
            val current = Settings.System.getInt(
                contentResolver,
                Settings.System.SCREEN_BRIGHTNESS,
                128
            )
            val updated = (current + change).coerceIn(10, 255)
            Settings.System.putInt(
                contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            val saved = Settings.System.putInt(
                contentResolver,
                Settings.System.SCREEN_BRIGHTNESS,
                updated
            )
            if (saved) {
                showMessage(
                    if (change > 0) "Kecerahan layar dinaikkan"
                    else "Kecerahan layar diturunkan"
                )
            } else {
                showMessage("Kecerahan tidak berhasil diubah")
            }
        } catch (_: Exception) {
            showMessage("Kecerahan tidak dapat diubah. Periksa izin aplikasi.")
        }
    }

    private fun openSettings(action: String) {
        try {
            startActivity(
                Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            showMessage("Pengaturan tidak dapat dibuka")
        }
    }

    private fun isBuiltInSystemApp(packageNameToCheck: String): Boolean {
        return try {
            val info = if (Build.VERSION.SDK_INT >= 33) {
                packageManager.getApplicationInfo(
                    packageNameToCheck,
                    PackageManager.ApplicationInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getApplicationInfo(packageNameToCheck, 0)
            }
            val systemFlags = android.content.pm.ApplicationInfo.FLAG_SYSTEM or
                android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
            (info.flags and systemFlags) != 0
        } catch (_: Exception) {
            false
        }
    }

    private fun launchVipApp(intent: Intent) {
        val user = FirebaseAuth.getInstance().currentUser
        if (user == null) {
            showMessage("Aplikasi ini khusus VIP. Hubungkan akun Google dan aktifkan VIP.")
            return
        }

        fun openVipTarget() {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
            } catch (_: Exception) {
                showMessage("Aplikasi tidak dapat dibuka")
            }
        }

        fun useOfflineEntitlement() {
            if (VipEntitlementCache.isActive(this, user.uid)) {
                openVipTarget()
            } else {
                showMessage("Akses VIP belum dapat diverifikasi. Periksa koneksi internet atau status keanggotaan.")
            }
        }

        fun checkRegularVip() {
            FirebaseFirestore.getInstance()
                .collection("vip_members")
                .document(user.uid)
                .get(com.google.firebase.firestore.Source.SERVER)
                .addOnSuccessListener { member ->
                    val expiresAt = member.getTimestamp("expiresAt")?.toDate()?.time ?: 0L
                    val vipActive = member.getString("membershipStatus") == "ACTIVE" &&
                        (expiresAt == 0L || expiresAt > System.currentTimeMillis())
                    VipEntitlementCache.save(this, user.uid, vipActive, expiresAt, false)
                    if (vipActive) openVipTarget()
                    else showMessage("Aplikasi ini khusus VIP. Aktifkan VIP untuk membukanya.")
                }
                .addOnFailureListener { useOfflineEntitlement() }
        }

        showMessage("Memeriksa akses VIP...")
        user.getIdToken(true)
            .addOnSuccessListener { token ->
                if (token.claims["admin"] == true) {
                    VipEntitlementCache.save(this, user.uid, true, 0L, true)
                    openVipTarget()
                } else checkRegularVip()
            }
            .addOnFailureListener { useOfflineEntitlement() }
    }

    private fun launchIntent(intent: Intent) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val resolved = packageManager.resolveActivity(
                intent,
                PackageManager.MATCH_DEFAULT_ONLY
            )
            val targetPackage = resolved?.activityInfo?.packageName
            if (targetPackage.isNullOrBlank()) {
                showMessage("Aplikasi tidak ditemukan")
                return
            }

            if (targetPackage == packageName || isBuiltInSystemApp(targetPackage)) {
                startActivity(intent)
            } else {
                launchVipApp(intent)
            }
        } catch (_: Exception) {
            showMessage("Aplikasi tidak ditemukan")
        }
    }

    private fun normalizeAppName(value: String): String =
        value.replace(Regex("(?<=[a-z])(?=[A-Z])"), " ")
            .lowercase(Locale("id", "ID"))
            .replace(Regex("[^\\p{L}\\p{N} ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    // Menggabungkan kata agar "fine drama" tetap cocok dengan label "FineDrama".
    private fun compactAppName(value: String): String =
        normalizeAppName(value).replace(" ", "")

    // Kunci bunyi sederhana untuk variasi transkripsi nama Inggris oleh SpeechRecognizer.
    // Contoh: "FineDrama" dan ucapan/transkripsi "fain drama" menjadi kunci yang sama.
    private fun phoneticAppName(value: String): String =
        normalizeAppName(value).split(" ")
            .filter { it.isNotBlank() }
            .joinToString("") { word ->
                var sound = word
                    .replace("ph", "f")
                    .replace("ck", "k")
                    .replace("qu", "kw")
                    .replace("ai", "i")
                    .replace("ay", "i")
                    .replace("ee", "i")
                    .replace("ea", "i")
                    .replace("oo", "u")
                    .replace("x", "ks")
                if (sound.length > 3 && sound.endsWith("e")) {
                    sound = sound.dropLast(1)
                }
                sound
            }

    private fun appNameSimilarity(first: String, second: String): Double {
        if (first.isBlank() || second.isBlank()) return 0.0
        if (first == second) return 1.0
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
        val distance = previous[second.length]
        return 1.0 - distance.toDouble() / maxOf(first.length, second.length)
    }

    private fun openAppByName(vararg names: String): AppOpenResult {
        return try {
            // Selalu ambil daftar launcher terbaru saat perintah diucapkan.
            // Aplikasi yang baru dipasang otomatis ikut dikenali tanpa cache/manual registration.
            val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val apps = if (Build.VERSION.SDK_INT >= 33) {
                packageManager.queryIntentActivities(
                    launcherIntent,
                    PackageManager.ResolveInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(launcherIntent, 0)
            }

            val aliases = names.map(::normalizeAppName)
                .filter { it.length >= 2 }
                .distinct()
            if (aliases.isEmpty()) return AppOpenResult.NOT_FOUND

            val compactAliases = aliases.map(::compactAppName).distinct()
            val phoneticAliases = aliases.map(::phoneticAppName)
                .filter { it.length >= 5 }
                .distinct()

            val candidates = apps.mapNotNull { app ->
                val targetPackage = app.activityInfo.packageName
                if (targetPackage == packageName ||
                    (!vipMode && !isBuiltInSystemApp(targetPackage))
                ) {
                    null
                } else {
                    val label = normalizeAppName(app.loadLabel(packageManager).toString())
                    val packageLabel = normalizeAppName(targetPackage.substringAfterLast('.'))
                    val compactLabel = compactAppName(label)
                    val compactPackage = compactAppName(packageLabel)
                    val phoneticLabel = phoneticAppName(label)
                    val phoneticPackage = phoneticAppName(packageLabel)

                    val score = when {
                        aliases.any { label == it || packageLabel == it } -> 0
                        compactAliases.any { compactLabel == it || compactPackage == it } -> 1
                        aliases.any {
                            it.length >= 4 &&
                                (label.startsWith(it) || packageLabel.startsWith(it))
                        } -> 2
                        aliases.any {
                            it.length >= 4 &&
                                (label.contains(it) || packageLabel.contains(it))
                        } -> 3
                        phoneticAliases.any {
                            phoneticLabel == it || phoneticPackage == it
                        } -> 4
                        else -> {
                            val bestSimilarity = compactAliases.maxOfOrNull { alias ->
                                maxOf(
                                    appNameSimilarity(compactLabel, alias),
                                    appNameSimilarity(compactPackage, alias)
                                )
                            } ?: 0.0
                            if (compactAliases.any { it.length >= 6 } &&
                                bestSimilarity >= 0.80
                            ) 5 else null
                        }
                    }
                    if (score == null) null else Triple(app, score, label)
                }
            }.distinctBy { it.first.activityInfo.packageName }
                .sortedWith(
                    compareBy<Triple<android.content.pm.ResolveInfo, Int, String>> { it.second }
                        .thenBy { it.third }
                        .thenBy { it.first.activityInfo.packageName }
                )

            val best = candidates.firstOrNull() ?: return AppOpenResult.NOT_FOUND
            if (!vipMode && !isBuiltInSystemApp(best.first.activityInfo.packageName)) {
                return AppOpenResult.VIP_ONLY
            }
            val equallyGood = candidates.filter { it.second == best.second }
            if (equallyGood.size > 1) {
                val choices = equallyGood.take(3)
                    .map { it.first.loadLabel(packageManager).toString().trim() }
                    .distinct()
                showMessage(
                    "Ada beberapa aplikasi dengan nama atau bunyi mirip: " +
                        choices.joinToString(", ") +
                        ". Ucapkan nama aplikasi secara lebih lengkap."
                )
                return AppOpenResult.AMBIGUOUS
            }

            // Hanya satu kandidat terbaik yang dibuka; tidak pernah menjalankan dua aplikasi.
            val matched = best.first
            val launch = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                setClassName(
                    matched.activityInfo.packageName,
                    matched.activityInfo.name
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            launchIntent(launch)
            AppOpenResult.OPENED
        } catch (_: Exception) {
            AppOpenResult.NOT_FOUND
        }
    }

    private fun controlTorch(turnOn: Boolean) {
        if (checkSelfPermission(Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            showMessage("Izin kamera belum diberikan")
            return
        }

        try {
            val cameraManager =
                getSystemService(CAMERA_SERVICE) as CameraManager

            val cameraId = cameraManager.cameraIdList.firstOrNull {
                cameraManager.getCameraCharacteristics(it).get(
                    CameraCharacteristics.FLASH_INFO_AVAILABLE
                ) == true
            }

            if (cameraId == null) {
                showMessage("Senter tidak tersedia")
                return
            }

            cameraManager.setTorchMode(cameraId, turnOn)
            showMessage(
                if (turnOn) "Senter dinyalakan" else "Senter dimatikan"
            )
        } catch (e: Exception) {
            showMessage("Senter tidak dapat digunakan")
        }
    }


    private fun getCurrentUserLocation(openInMaps: Boolean = false) {
        val fineGranted = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarseGranted = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!fineGranted && !coarseGranted) {
            showMessage("Izin lokasi belum diberikan. Buka M Asisten, lalu aktifkan izin Lokasi di Pusat Perizinan.")
            return
        }

        val locationManager = getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
        if (!locationManager.isLocationEnabled) {
            showMessage("Layanan lokasi perangkat sedang nonaktif. Aktifkan Lokasi, lalu ucapkan Buka posisi sendiri.")
            return
        }

        val providers = try {
            locationManager.getProviders(true)
                .filter {
                    it == android.location.LocationManager.GPS_PROVIDER ||
                        it == android.location.LocationManager.NETWORK_PROVIDER
                }
                .sortedBy { if (it == android.location.LocationManager.GPS_PROVIDER) 0 else 1 }
        } catch (_: Exception) {
            emptyList()
        }
        if (providers.isEmpty()) {
            showMessage("Layanan lokasi aktif, tetapi penyedia lokasi tidak tersedia pada perangkat.")
            return
        }

        showMessage("Sedang mengambil koordinat GPS perangkat.", speak = false)
        var bestLocation: android.location.Location? = null
        var completed = false
        val listeners = mutableListOf<android.location.LocationListener>()
        lateinit var timeout: Runnable

        fun openLocationInMaps(location: android.location.Location) {
            if (!openInMaps) return
            val latitude = String.format(Locale.US, "%.6f", location.latitude)
            val longitude = String.format(Locale.US, "%.6f", location.longitude)
            val coordinates = "$latitude,$longitude"
            val geoUri = Uri.parse("geo:$coordinates?q=$coordinates(M%20Asisten)")
            try {
                val googleMapsIntent = Intent(Intent.ACTION_VIEW, geoUri).apply {
                    setPackage("com.google.android.apps.maps")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                if (googleMapsIntent.resolveActivity(packageManager) != null) {
                    startActivity(googleMapsIntent)
                    showMessage("Lokasi ditemukan. Membuka Google Maps.")
                    return
                }

                val anyMapsIntent = Intent(Intent.ACTION_VIEW, geoUri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (anyMapsIntent.resolveActivity(packageManager) != null) {
                    startActivity(anyMapsIntent)
                    showMessage("Lokasi ditemukan. Membuka aplikasi peta.")
                    return
                }

                val browserIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://www.google.com/maps/search/?api=1&query=$latitude,$longitude")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(browserIntent)
                showMessage("Lokasi ditemukan. Membuka peta melalui browser.")
            } catch (_: Exception) {
                showMessage("Koordinat berhasil diperoleh ($coordinates), tetapi Android menolak membuka aplikasi peta. Buka Google Maps secara manual.")
            }
        }

        fun finish(location: android.location.Location?) {
            if (completed) return
            completed = true
            handler.removeCallbacks(timeout)
            listeners.forEach {
                try { locationManager.removeUpdates(it) } catch (_: Exception) {}
            }
            if (location == null) {
                showMessage("GPS aktif, tetapi Android belum memberikan koordinat. Pastikan izin lokasi M Asisten diizinkan saat aplikasi digunakan, lalu coba lagi.")
                return
            }

            val latitude = String.format(Locale.US, "%.6f", location.latitude)
            val longitude = String.format(Locale.US, "%.6f", location.longitude)
            val accuracy = if (location.hasAccuracy()) {
                " Akurasi sekitar ${location.accuracy.toInt()} meter."
            } else {
                ""
            }
            showMessage("Lokasi ditemukan. Koordinat: $latitude, $longitude.$accuracy")
            openLocationInMaps(location)
        }

        timeout = Runnable { finish(bestLocation) }
        handler.postDelayed(timeout, 20000L)

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            // Android 11+ meminta lokasi terkini melalui LocationManager API,
            // bukan hanya menunggu cache lokasi lama yang bisa kosong.
            providers.forEach { provider ->
                try {
                    locationManager.getCurrentLocation(
                        provider,
                        null,
                        mainExecutor
                    ) { location ->
                        if (location != null && !completed) {
                            val current = bestLocation
                            if (current == null ||
                                (location.hasAccuracy() && (!current.hasAccuracy() ||
                                    location.accuracy < current.accuracy)) ||
                                location.time > current.time
                            ) {
                                bestLocation = location
                            }
                            finish(bestLocation)
                        }
                    }
                } catch (_: SecurityException) {
                    // Izin dapat berubah saat service berjalan.
                } catch (_: Exception) {
                    // Coba provider lain; timeout akan memberi pesan yang jelas.
                }
            }
        } else {
            // Kompatibilitas untuk Android sebelum versi 11.
            try {
                val cached = providers.mapNotNull { provider ->
                    @Suppress("DEPRECATION")
                    locationManager.getLastKnownLocation(provider)
                }.maxByOrNull { it.time }
                if (cached != null) {
                    bestLocation = cached
                    finish(cached)
                    return
                }
            } catch (_: Exception) {}

            providers.forEach { provider ->
                try {
                    @Suppress("DEPRECATION")
                    val listener = object : android.location.LocationListener {
                        override fun onLocationChanged(location: android.location.Location) {
                            if (completed) return
                            bestLocation = location
                            finish(location)
                        }
                    }
                    listeners.add(listener)
                    locationManager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                } catch (_: Exception) {}
            }
        }
    }

    override fun onDestroy() {
        stopCurrentMode()
        serviceInitialized = false
        super.onDestroy()
    }
}
