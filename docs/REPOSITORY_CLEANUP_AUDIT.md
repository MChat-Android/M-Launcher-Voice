# Audit dan rencana perapian M Asisten

Tanggal: 3 Desember 2026  
Repository: `MChat-Android/M-Launcher-Voice`  
Branch kerja: `maintenance/repository-cleanup`  
Baseline: `main` pada `e971b16980ada19dbc3d42f15c68b3f0bb6e23c3`

## Tujuan

Mengurangi kebingungan dan duplikasi tanpa merusak aplikasi yang sudah ada, identitas package, Firebase, sistem admin/VIP, proses update, signing, atau rahasia GitHub.

## Temuan terverifikasi

1. Pada `main`, proyek Android belum disimpan sebagai struktur Gradle konvensional yang lengkap. Sebagian besar file Gradle, manifest, resource, dan Kotlin dibuat di dalam `.github/workflows/blank.yml` melalui skrip generator.
2. `rebuild/basic-foundation` mempunyai struktur Gradle dan UI Android biasa, tetapi yang diperiksa belum memiliki integrasi Firebase Auth/Firestore dan entitlement VIP yang setara dengan implementasi lama. Branch itu bukan pengganti aman untuk `main`.
3. Workflow admin-notifications menjalankan `npm ci` langsung menggunakan lockfile yang tertinggal. `admin-tools/package.json` menetapkan Firebase Admin `14.5.1`, sedangkan lockfile pada baseline mencatat `13.10.0`. Workflow build utama sudah membuat ulang lockfile sebelum instalasi.
4. Generator pada `main` masih memuat logika Trial 72 jam dan rujukan ke koleksi Firestore trial. Menghapus hanya teks atau aturan Firestore dapat merusak alur pemeriksaan akses; penghapusan harus dilakukan sebagai satu perubahan terkoordinasi setelah seluruh pemanggil dan skema diperiksa.
5. Dokumen `VIP_PAYMENT_INTEGRATION_PLAN.md`, `OFFLINE_AI_MIGRATION_PLAN.md`, dan `OFFLINE_AI_SOURCE_AUDIT.md` berisi keputusan/rencana atau temuan historis. Isinya perlu diberi status dan diperbarui, bukan langsung dihapus.
6. Nama file `vip_widget.png` tidak ditemukan pada root saat pemeriksaan. Tidak ada penghapusan aset berdasarkan dugaan nama file.
7. File `launcher_icon.png` dipakai workflow untuk menghasilkan ikon launcher dan harus dipertahankan.
8. `admin-tools/`, `security-tests/`, `firestore.rules`, `firebase.json`, workflow notifikasi admin, serta secrets/signing tidak boleh dianggap file usang.

## Perubahan aman yang sudah dibuat pada branch kerja

- Memperbarui README agar fungsi komponen utama repository dan batas keamanan lebih jelas.
- Menambahkan dokumen audit ini sebagai catatan checkpoint.
- Mengubah workflow notifikasi admin agar menyelaraskan lockfile dari `admin-tools/package.json` sebelum `npm ci`, sehingga tidak mengandalkan lockfile lama yang tidak cocok.
- Memperbaiki smoke test Firebase Admin pada workflow build agar pengujian dijalankan dari direktori `admin-tools` dengan import package modular resmi (`firebase-admin/app`, `firebase-admin/auth`, `firebase-admin/firestore`, `firebase-admin/messaging`).

## Jangan dihapus pada tahap ini

- `.github/workflows/blank.yml`: masih merupakan satu-satunya sumber generator Android yang terverifikasi di `main`.
- `launcher_icon.png`: input generator ikon.
- `admin-tools/`, `security-tests/`, `firestore.rules`, `firebase.json`.
- Semua branch yang sudah ada sampai perbandingan isi dan riwayat pekerjaan selesai.
- Semua GitHub Secrets, Firebase credentials, signing keystore, key alias, dan konfigurasi updater.

## Tahapan berikutnya

### A. Ekstraksi source Android

1. Ekstrak seluruh output generator ke struktur proyek Android standar: Gradle, manifest, Kotlin, resource, dan konfigurasi yang memang diperlukan.
2. Pertahankan applicationId `com.m.launchervoice`, label `M Asisten`, minSdk/targetSdk, versioning, permission, service, receiver, widget, Firebase, VIP, serta updater.
3. Bandingkan output APK dari generator lama dengan hasil proyek hasil ekstraksi.
4. Build dan uji APK serta alur login, VIP, widget, notifikasi, dan update.
5. Hanya setelah hasil setara dan build hijau, ubah workflow resmi agar membangun source normal. Simpan generator lama di branch/commit historis sampai masa verifikasi selesai.

### B. Menghapus Trial 72 jam

1. Petakan seluruh pemanggil trial di generator, Firestore rules, dan test.
2. Pastikan tidak ada fitur VIP berbayar yang bergantung pada koleksi trial.
3. Hapus logika trial dan aturan terkait dalam satu perubahan terkoordinasi.
4. Uji akun Standard, VIP aktif, VIP kedaluwarsa, offline cache, dan akun admin.
5. Jangan mengubah dokumen data pengguna yang sudah ada secara otomatis.

### C. Membersihkan branch dan file

1. Bandingkan setiap branch dengan `main`.
2. Identifikasi apakah branch sudah tergabung atau masih menyimpan perubahan unik.
3. Periksa semua referensi aset dan skrip sebelum menghapus file.
4. Hapus hanya kandidat yang terbukti tidak dipakai, melalui branch kerja dan pull request.
5. Jangan menghapus commit history, secrets, signing keys, atau release APK yang dipakai updater.

## Status

- Belum ada file/folder/branch lama yang dihapus.
- Belum ada secrets, kunci, konfigurasi Firebase, atau signing yang disentuh.
- Belum ada perubahan yang digabung ke `main`.
- Build dan uji perangkat untuk perubahan branch ini masih harus dijalankan sebelum penggabungan.
