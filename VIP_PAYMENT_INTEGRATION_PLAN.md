# M Asisten VIP Payment and Membership Operations

**Status dokumen:** diperbarui berdasarkan implementasi pada branch `main`  
**Firebase project:** `m-messenger-9d903`  
**Android package:** `com.m.launchervoice`

## Paket VIP yang berlaku di aplikasi

Saat dokumen ini diperbarui, aplikasi menampilkan satu paket pembelian:

| Paket | Harga normal | Diskon | Harga yang dibayar |
|---|---:|---:|---:|
| VIP Permanen | Rp150.000 | 50% | **Rp75.000** |

Nilai transaksi yang dikirim aplikasi dan diterima alat verifikasi adalah **Rp75.000** untuk paket internal `VIP+ Permanen`. Nama internal tersebut dipertahankan agar cocok dengan data keanggotaan dan transaksi yang sudah ada.

Jangan mengubah nominal hanya di dokumen. Jika harga atau paket berubah, perbarui dan uji bersama-sama tampilan Android, validasi permintaan pembayaran, alat admin, dan aturan keamanan terkait.

## Alur pembayaran saat ini

1. Pengguna masuk ke M Asisten menggunakan akun Google/Firebase.
2. Pengguna membuka kartu peningkatan VIP di halaman utama. Tombol paket membuka alur pembelian dan menampilkan rincian pembayaran.
3. Aplikasi menampilkan gambar QRIS statis M Digi Studio, serta instruksi konfirmasi pembayaran.
4. Pengguna mengisi nama pembayar dan, bila tersedia, ID transaksi QRIS.
5. Setelah konfirmasi dikirim, aplikasi membuat permintaan baru berstatus `PENDING_REVIEW` di koleksi `vip_payment_requests`.
6. Aplikasi membuat/menulis penanda permintaan tertunda pada `vip_payment_pending/{uid}` agar status menunggu dapat dilacak per akun.
7. VIP belum aktif hanya karena pengguna mengirim konfirmasi. Admin harus memeriksa riwayat transaksi merchant QRIS M Digi Studio secara manual.
8. Admin memverifikasi atau menolak permintaan melalui panel admin aplikasi atau alat operator tepercaya.
9. Saat verifikasi berhasil, permintaan diubah menjadi `VERIFIED`, penanda pending dihapus, dan data `vip_members/{uid}` diperbarui. Operasi verifikasi utama menggunakan transaksi Firestore agar perubahan terkait tetap konsisten.

Setiap pengiriman konfirmasi pembayaran yang baru membuat dokumen permintaan transaksi baru. Itu merupakan catatan transaksi baru, bukan duplikasi akibat tombol pembelian yang dipindahkan.

## Koleksi Firestore terkait

- `vip_members`: status, paket, masa berlaku, dan referensi pembayaran terverifikasi milik anggota.
- `vip_payment_requests`: catatan permintaan pembayaran dan hasil pemeriksaannya.
- `vip_payment_pending`: penanda permintaan pembayaran yang masih menunggu untuk UID pengguna.
- `admin_devices`: token perangkat admin untuk pengiriman notifikasi.
- `admin_notification_events`, `admin_notifications`, dan `admin_notification_state`: idempotensi, riwayat, serta posisi pemeriksaan notifikasi admin.

Nama koleksi yang mirip tidak berarti datanya boleh digabung. Masing-masing memiliki tujuan berbeda.

## Verifikasi dan pengaktifan VIP

Alat operator `admin-tools/vip-admin.js` saat ini mengizinkan verifikasi paket internal `VIP+ Permanen` dengan nominal tepat Rp75.000. Skrip menolak permintaan yang tidak berstatus `PENDING_REVIEW`, paket/nominal yang tidak cocok, atau referensi transfer yang ditandai sebagai TEST.

Perintah operator yang tersedia meliputi:
- `set-admin` / `set-primary-admin`: menetapkan akun admin utama yang diizinkan.
- `remove-admin`: mencabut custom claim admin dari UID.
- `grant-permanent`: memberi VIP permanen secara manual kepada akun yang sudah memiliki profil anggota.
- `grant-temporary`: memberi akses sementara untuk pengujian dengan penanda `testMode: true`.
- `verify` dan `reject`: memproses permintaan pembayaran.

Pemberian VIP sementara untuk pengujian bukan pembayaran pelanggan dan ditandai sebagai data uji. Jangan menganggapnya sebagai transaksi berbayar.

## Batas keamanan dan operasional

- Pengguna tidak boleh dapat mengubah sendiri status `VERIFIED` atau mengaktifkan VIP berbayar.
- Verifikasi pembayaran harus didahului pemeriksaan riwayat transaksi merchant QRIS M Digi Studio oleh admin.
- Jangan mengaktifkan VIP hanya berdasarkan nama pengirim atau nomor referensi yang diketik pengguna.
- Kredensial Firebase Admin hanya boleh berada di secret GitHub atau lingkungan operator privat. Jangan masukkan service-account JSON atau private key ke APK maupun repository.
- Aturan Firestore yang tersimpan di `firestore.rules` harus diuji dan dipublikasikan ke proyek Firebase yang benar sebelum diandalkan pada produksi.
- Workflow deploy Firestore Rules merupakan tindakan terpisah; jangan menjalankannya tanpa permintaan dan konfirmasi yang sesuai.
- Harga pada dokumen ini merupakan catatan implementasi saat diperiksa, bukan mekanisme penetapan harga otomatis.

## Batasan pembayaran

Pembayaran saat ini menggunakan QRIS statis M Digi Studio dan pemeriksaan manual. Sistem ini bukan payment gateway otomatis dan tidak membaca riwayat transaksi merchant QRIS secara langsung. Otomatisasi pembayaran memerlukan penyedia pembayaran atau integrasi bank resmi dengan notifikasi server-ke-server, validasi tanda tangan, serta penanganan transaksi idempoten.

## Checklist pemeriksaan operasional

- [ ] Pastikan harga yang tampil di aplikasi adalah Rp75.000, dengan harga normal Rp150.000 dan diskon 50%.
- [ ] Pastikan nominal yang dikirim aplikasi sama dengan nominal yang diterima alat verifikasi.
- [ ] Uji pengiriman konfirmasi dari akun pengguna biasa.
- [ ] Pastikan permintaan masuk ke daftar menunggu admin.
- [ ] Cocokkan pembayaran dengan riwayat transaksi merchant QRIS M Digi Studio sebelum verifikasi.
- [ ] Pastikan permintaan yang ditolak tidak mengaktifkan VIP.
- [ ] Pastikan akun uji bertanda `testMode: true` tidak dihitung sebagai VIP berbayar.
- [ ] Pastikan notifikasi admin tidak mengirim ulang event yang sudah berstatus terkirim.
