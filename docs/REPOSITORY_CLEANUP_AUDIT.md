# Audit repositori M Asisten

**Tanggal pembaruan:** 6 Desember 2026  
**Repository:** `MChat-Android/M-Launcher-Voice`  
**Branch yang diperiksa:** `main`  
**Tujuan:** mencatat kondisi yang telah diperiksa dan perubahan perapian yang benar-benar sudah dilakukan tanpa menghapus fitur, data, kredensial, atau riwayat proyek.

## Ringkasan kondisi saat ini

Repositori `main` menggunakan workflow GitHub Actions `.github/workflows/blank.yml` sebagai sumber generator proyek Android dan proses build APK. Repository juga memiliki alat operator Firebase di `admin-tools/`, aturan Firestore di `firestore.rules`, konfigurasi Firebase di `firebase.json`, serta pengujian rules di `security-tests/`.

Jangan menganggap folder atau file tersebut tidak terpakai hanya karena sebagian source Android dihasilkan oleh workflow. Workflow build merupakan bagian penting dari proses saat ini.

## Perubahan perapian yang sudah tersimpan di main

Perubahan berikut sudah dibuat sebagai commit terpisah:

1. **`d3c3b6c` — Deduplicate admin FCM token persistence**
   - Menyatukan penyimpanan token perangkat admin melalui satu fungsi `saveAdminToken()`.
   - Menghapus implementasi penulisan token yang berulang.
2. **`3005183` — Remove redundant local color declarations**
   - Menghapus deklarasi lokal `Navy`, `Panel`, `Cyan`, dan `Muted` yang menimpa nilai warna yang sudah tersedia.
3. **`c65a14b` — Remove unused membership snapshot flag**
   - Menghapus variabel `firstMemberSnapshot` yang tidak digunakan untuk keputusan atau tampilan.

Perubahan tersebut tidak menghapus koleksi Firestore, alur transaksi, kunci, secrets, signing, atau fitur pengguna.

## Pemeriksaan duplikasi yang telah dilakukan

Pemeriksaan terhadap file sumber dan konfigurasi yang tersedia menemukan:

- Satu deklarasi fungsi `saveAdminToken()` setelah perapian.
- Tidak ditemukan nama deklarasi tingkat atas yang ganda pada file Kotlin utama yang diperiksa.
- Tidak ditemukan deklarasi dependensi Gradle identik yang berulang pada `app/build.gradle.kts`.
- Modul `:app` hanya dimasukkan satu kali pada `settings.gradle.kts`.
- Tidak ditemukan izin Android duplikat pada `AndroidManifest.xml`.
- Ada beberapa metode `onReceive()` di kelas penerima siaran yang berbeda; ini bukan duplikasi karena setiap receiver memiliki tanggung jawab sendiri.
- Beberapa listener Firestore berjalan di bagian aplikasi dan layanan yang berbeda. Listener tersebut tidak dihapus karena perlu dibuktikan terlebih dahulu bahwa target dokumen, lifecycle, dan fungsi yang dilayani benar-benar sama.

Pemeriksaan ini adalah audit statis terhadap file yang dibaca, bukan bukti bahwa seluruh perilaku runtime sudah bebas dari pembacaan data berulang. Pengujian perangkat tetap diperlukan untuk memastikan lifecycle listener dan notifikasi.

## Logika yang mirip tetapi sengaja dipertahankan

### Pembayaran dan keanggotaan VIP

Aplikasi Android dan `admin-tools/vip-admin.js` sama-sama memvalidasi proses VIP, tetapi jalurnya memiliki tanggung jawab berbeda. Aplikasi menangani pengalaman pengguna dan panel admin; alat operator menyediakan perintah administratif tepercaya. Jangan menghapus salah satu hanya karena nama koleksi atau aturan validasinya mirip.

### Pemeriksaan integritas dan notifikasi admin

Dashboard aplikasi menampilkan kondisi sistem saat dibuka. `admin-tools/notify-admin.js` memeriksa perubahan secara terjadwal agar notifikasi dapat dikirim ketika aplikasi tidak sedang dibuka. Kesamaan perhitungan status tidak otomatis berarti implementasinya duplikat yang aman dihapus.

### Koleksi Firestore

Koleksi berikut memiliki tujuan berbeda dan harus tetap dibedakan:

- `vip_members`: status dan masa keanggotaan.
- `vip_payment_requests`: catatan permintaan pembayaran.
- `vip_payment_pending`: penanda permintaan yang masih menunggu per UID.
- `admin_devices`: token perangkat admin.
- `admin_notification_events`: kontrol pengiriman/idempotensi event.
- `admin_notifications`: riwayat notifikasi.
- `admin_notification_state`: baseline dan cursor polling notifikasi.

Jangan menggabungkan atau menghapus koleksi berdasarkan kemiripan nama.

## Ketidakkonsistenan yang masih perlu ditangani

1. **Lockfile dependensi admin**
   - `admin-tools/package.json` menetapkan Firebase Admin `14.5.1`.
   - Lockfile yang tersimpan sebelumnya masih merekam versi `13.10.0` dan rentang root lama.
   - Workflow utama membangun ulang lockfile sebelum instalasi; workflow notifikasi juga menyelaraskan lockfile sebelum `npm ci`.
   - Kondisi ini membuat CI dapat berjalan, tetapi lockfile di repository masih perlu diperbarui dan diuji sebagai perubahan tersendiri.

2. **Dokumentasi paket dan proses pembayaran**
   - `VIP_PAYMENT_INTEGRATION_PLAN.md` dan `admin-tools/README.md` sudah diperbarui untuk paket yang tampil saat ini: VIP Permanen, harga normal Rp150.000, diskon 50%, harga pembayaran Rp75.000.
   - Nama paket internal `VIP+ Permanen` tetap dipakai oleh data dan validasi untuk menjaga kompatibilitas.

3. **Dokumen historis lain**
   - Dokumen rencana/audit lama lain harus dibaca sebagai catatan historis sampai diverifikasi kembali terhadap `main`. Jangan menganggap semua rencana di dalamnya sudah diterapkan.

## File dan konfigurasi yang wajib dilindungi

- `.github/workflows/blank.yml`: generator dan workflow build Android saat ini.
- `launcher_icon.png` dan aset yang dipakai generator.
- `admin-tools/`, `security-tests/`, `firestore.rules`, dan `firebase.json`.
- GitHub Secrets, Firebase service-account credentials, signing keystore, alias/password signing, dan konfigurasi updater.
- Data dan koleksi Firebase pengguna.

Jangan menghapus, mengganti, mempublikasikan, atau merotasi item tersebut sebagai bagian dari perapian dokumentasi.

## Pekerjaan lanjutan yang belum dilakukan

1. Selaraskan `admin-tools/package-lock.json` secara permanen dengan `admin-tools/package.json`, lalu jalankan audit dependensi dan workflow terkait.
2. Lakukan audit lifecycle listener Firestore pada perangkat, terutama saat berpindah halaman, aplikasi masuk latar belakang, dan service dihentikan.
3. Uji notifikasi admin saat aplikasi di latar belakang dan ketika menu Admin tertutup.
4. Bandingkan seluruh validasi nominal/paket antara aplikasi Android dan alat operator setiap kali harga atau paket diubah.
5. Lanjutkan audit branch dan aset hanya setelah membandingkan perubahan unik dan seluruh referensinya.

## Batas audit dan status

- Audit ini tidak mengklaim semua source atau perilaku runtime sudah bebas duplikasi.
- Tidak ada data pengguna atau dokumen Firestore yang dihapus.
- Tidak ada GitHub Secrets, Firebase credentials, signing key, atau updater key yang diubah.
- Tidak ada branch atau riwayat commit yang dihapus.
- Tidak ada rilis publik yang dilakukan.
- Perubahan dokumentasi tidak mengubah perilaku aplikasi atau konfigurasi Firebase.
