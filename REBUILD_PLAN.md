# Rencana Pembangunan Ulang M Asisten

## Tujuan
Membangun ulang M Asisten dari fondasi yang sederhana dan terawat, dengan **satu aplikasi Android dan dua mode**: Standar dan VIP. Pengguna tidak perlu memasang aplikasi kedua ketika berlangganan VIP.

## Aturan keselamatan proyek
- Branch `main` dan seluruh riwayatnya tetap utuh.
- Pembangunan baru dilakukan pada branch `rebuild/basic-foundation`.
- Jangan menghapus, mengganti, memindahkan, atau merotasi keystore maupun GitHub Secrets.
- Pertahankan applicationId `com.m.launchervoice` agar aplikasi tetap satu identitas.
- APK rilis harus ditandatangani memakai keystore yang sudah ada agar pembaruan aplikasi dapat dipasang di atas versi lama.
- Jangan melakukan rilis publik selama tahap pembangunan.

## Rancangan produk
### Mode Standar
- Gratis dan dapat digunakan tanpa membeli paket.
- Pengenalan perintah suara bahasa Indonesia.
- Respons suara memakai Text-to-Speech bawaan Android.
- Membuka fungsi/aplikasi yang didukung dalam batas mode Standar.

### Mode VIP
- Berada di dalam aplikasi yang sama.
- Aktif hanya setelah status pembelian diverifikasi.
- Menambahkan kemampuan premium, termasuk dukungan membuka aplikasi tambahan.
- Memiliki tanggal kedaluwarsa sesuai paket.
- Ketika masa VIP berakhir atau status tidak lagi valid, aplikasi kembali ke mode Standar.

## Prinsip implementasi akses VIP
- Jangan menganggap pilihan UI atau nilai lokal pengguna sebagai bukti pembayaran.
- Status VIP harus berasal dari sumber verifikasi tepercaya (Firebase/backend) dan terikat pada akun pengguna.
- Cache lokal hanya untuk pengalaman offline terbatas; tidak boleh memperpanjang masa VIP melewati tanggal kedaluwarsa.
- Alur pembayaran dan panel admin dibangun setelah fondasi aplikasi stabil.

## Urutan pengerjaan
1. Buat cabang kerja terpisah dan dokumentasikan rancangan.
2. Bangun aplikasi dasar yang dapat dibuka, dengan identitas M Asisten dan UI dua mode.
3. Tambahkan fondasi suara: izin mikrofon, pengenalan suara Indonesia, dan TTS.
4. Implementasikan pembatasan fitur Standar dan jalur aktivasi VIP terverifikasi.
5. Bangun pembelian paket dan verifikasi admin.
6. Uji pembaruan APK bertanda tangan sama, kedaluwarsa VIP, dan keamanan akses.
7. Simpan checkpoint setiap perubahan selesai; catat commit, file, serta hasil build.

## Checkpoint 1 — fondasi aplikasi dibuat
- Branch kerja: `rebuild/basic-foundation`
- Basis branch: `main` pada commit `e971b16980ada19dbc3d42f15c68b3f0bb6e23c3`
- Rancangan tersimpan pada commit `f7bf93a8c3aafeb4319aaa8edf7cfe85c203995a`.
- Fondasi proyek Android, layar dua mode, perintah suara dasar bahasa Indonesia, TTS, dan workflow build terpisah ditambahkan.
- File utama: `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `app/build.gradle.kts`, `app/src/main/AndroidManifest.xml`, `app/src/main/java/com/m/launchervoice/MainActivity.kt`, `.github/workflows/rebuild-basic.yml`.
- APK tetap memakai `applicationId` `com.m.launchervoice`, `versionCode` 36, dan empat signing secrets yang sama seperti workflow lama.
- Workflow lama `.github/workflows/blank.yml` tidak diubah.
- Signing secrets/keystore dan Firebase secrets tidak disentuh atau dihapus.
- Commit kode fondasi: `6edc8c081bf02e1eb47ec9be8bfa6dcf5845473b`.
- Commit perbaikan import: `87691cc9e80a4e53004fc85dab795310f7017bb9`.
- Belum ada rilis publik. Mode VIP masih terkunci sebagai placeholder sampai sistem verifikasi pembayaran tepercaya dibangun.

## Checkpoint 2 — pemicu Actions diperbaiki
- Penyebab workflow baru tidak terlihat: workflow baru hanya ada di branch pembangunan, belum ada di branch default sehingga tidak muncul sebagai pilihan workflow terpisah pada halaman Actions.
- Salinan `.github/workflows/blank.yml` di branch `rebuild/basic-foundation` kini menjalankan build fondasi baru dan tetap menggunakan empat signing secrets lama.
- File `.github/workflows/blank.yml` pada `main` tidak diubah.
- Commit: `230d7e5d3e4626a48c2bd113d768c1abd0470f13`.
- Build fondasi pada commit ini hijau: GitHub Actions run #5, APK berhasil ditandatangani dan diunggah sebagai artifact `M-Asisten-Basic-Foundation`.
- Signing secrets/keystore tetap tidak disentuh.

## Checkpoint 3 — batas perangkat dan nomor versi
- Mengikuti keputusan dukungan Android 12 ke atas: `minSdk` diubah dari 23 menjadi 31.
- `versionCode` dinaikkan dari 36 menjadi 37 dan `versionName` menjadi 3.1 agar build berikutnya memiliki nomor pembaruan lebih tinggi.
- `applicationId` tetap `com.m.launchervoice`; konfigurasi signing dan nama secrets tidak diubah.
- Commit: `1401a213316a949c8993aceec817453ee67f08f7`.
- Status build commit ini: belum ada workflow run/status check yang tercatat saat checkpoint dibuat; jangan menganggap perubahan ini sudah hijau atau mengunduh APK lama sebagai hasil perubahan terbaru.
- Branch `main`, Firebase secrets, dan keystore tidak diubah.


## Checkpoint 4 — sistem pembaruan dari dalam aplikasi
- Ditambahkan kartu Pembaruan Aplikasi di layar utama: periksa versi, unduh APK, lalu pasang melalui pemasang resmi Android.
- Pemeriksaan versi mengambil rilis terbaru dari GitHub Releases pada repositori publik ini; APK tidak lagi bergantung pada artifact Actions yang kedaluwarsa.
- Setiap build CI mendapat versionCode unik berdasarkan nomor run GitHub, sehingga pembaruan berikutnya dikenali sebagai versi lebih baru.
- Setelah APK berhasil dibangun dan tanda tangannya diverifikasi, workflow menerbitkan masisten.apk dan masisten.apk.sha256 sebagai GitHub Release terbaru.
- Aplikasi mengunduh APK, memeriksa SHA-256 sebelum pemasangan, dan menggunakan Android FileProvider untuk menyerahkan file ke pemasang sistem.
- Android tetap meminta izin pemasangan dari sumber aplikasi ini dan konfirmasi pemasangan pengguna; tidak ada pemasangan diam-diam.
- Berkas yang ditambahkan: app/src/main/java/com/m/launchervoice/AppUpdater.kt, app/src/main/res/xml/file_paths.xml.
- Berkas yang diperbarui: MainActivity.kt, AndroidManifest.xml, app/build.gradle.kts, .github/workflows/rebuild-basic.yml.
- Commit implementasi utama: 904e7064ab1331d1d2bfd7792e3c1c035309cbb6, 1bb6779d291cb621bc4161e50e18b8e52664f962, 5728443ecdf24a076600ca9e668ce151797a940e, 13cb6407acc8a3cd05a2817b3776c47b3e5d6c47, d2a0f9272efa8a67acdd1817b608feab04802b8a, e3a12d11587cd4a2b1b6c2922163c1bcaac43efa.
- Perbaikan validasi URI pemasang, ekstraksi nomor versi, dan tampilan layar kecil: 2641c841750a5444c14d5102873f07d14755f2b7, 9b3b7db2977556f8a29cdd0216257f2f8d29192c, 6212c46c5d07582b417fa694a356e04cca114ece, 5b2867efb18896ced291d9fda2574022f5e90b1b.
- Status build untuk commit terakhir saat checkpoint ini ditulis: workflow Build M Asisten - Fondasi Baru run #17 sedang berjalan; belum boleh disebut hijau sampai hasil akhirnya diverifikasi.
- Keystore dan empat signing secrets lama tetap dipakai; tidak ada secret yang dihapus atau diganti. Branch main tidak diubah.


## Checkpoint 5 — penguatan respons suara Mode Standar
- Memisahkan pengelola Text-to-Speech ke file StandardSpeechOutput.kt agar inisialisasi mesin suara tidak bercampur dengan logika layar.
- Bahasa suara mengutamakan Bahasa Indonesia. Jika mesin TTS perangkat tidak menyediakan Bahasa Indonesia, aplikasi mencoba bahasa sistem perangkat.
- Balasan suara yang diminta sebelum mesin TTS siap disimpan sementara dan diputar setelah mesin siap, sehingga respons awal tidak hilang.
- Status bahasa/mesin suara ditampilkan pada layar utama agar pengguna mengetahui bahasa suara yang aktif atau jika mesin suara tidak tersedia.
- Normalisasi teks perintah merapikan spasi berulang dan menggunakan Locale.ROOT sebelum pencocokan perintah.
- File baru: app/src/main/java/com/m/launchervoice/StandardSpeechOutput.kt.
- File diperbarui: app/src/main/java/com/m/launchervoice/MainActivity.kt.
- Commit implementasi: 0124cde30432056c352f8438690ef52817c684ba dan c1a5c2a8b8ec3b6b043b70ca14b5e6e1a508cef6.
- Build workflow Build M Asisten - Fondasi Baru run #21 sedang berjalan pada saat checkpoint dicatat; jangan anggap hijau sebelum semua langkah termasuk tanda tangan APK dan publikasi rilis selesai.
- Keystore, signing secrets, Firebase secrets, applicationId, dan branch main tidak diubah.


## Checkpoint 6 — perluasan perintah suara Mode Standar
- Menambahkan perintah lisan "bantuan" / "bantuan perintah" untuk membacakan daftar perintah dasar.
- Menambahkan variasi perintah untuk membuka kontak, jam/alarm, kalender, dan peta.
- Mempertahankan perintah yang sudah ada: telepon, pesan/SMS, kamera, pengaturan, browser, dan pemeriksaan status VIP.
- Setiap pembukaan aplikasi kini memeriksa apakah intent berhasil dijalankan dan memberi respons suara yang sesuai jika aplikasi tidak tersedia.
- Perintah yang tidak dikenal memberi petunjuk agar pengguna mengucapkan "bantuan perintah".
- File diperbarui: app/src/main/java/com/m/launchervoice/MainActivity.kt.
- Commit implementasi: aaab6e4a8b692eac279f284e090bd5ba1315fef8 dan fca15bb4d41eaa00038128030051e6bdae18af11.
- Build #21 pada checkpoint sebelumnya telah selesai hijau, termasuk verifikasi tanda tangan APK, checksum, publikasi pembaruan, dan unggah artifact.
- Build untuk checkpoint ini harus diverifikasi secara terpisah sebelum disebut hijau.
- Keystore, signing secrets, Firebase secrets, applicationId, dan branch main tidak diubah.
