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

## Status awal
- Branch kerja: `rebuild/basic-foundation`
- Basis branch: `main` pada commit `e971b16980ada19dbc3d42f15c68b3f0bb6e23c3`
- Perubahan kode aplikasi: belum dimulai.
- Signing secrets/keystore: tidak disentuh.
- Build: belum dijalankan.
