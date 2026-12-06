# M Asisten — alat operator admin

Alat di folder ini adalah utilitas Node.js untuk operator tepercaya. Alat ini berjalan di lingkungan privat, terpisah dari APK Android, dan menggunakan Firebase Admin SDK. Kredensial service account memiliki hak istimewa tinggi: jangan pernah menanamkannya di APK, mengunggah file JSON kredensial ke repository, atau membagikannya kepada pengguna.

Aplikasi Android juga memiliki panel Admin untuk memantau dan memproses data sesuai hak akses akun admin. Utilitas di folder ini merupakan jalur operasional tambahan untuk tugas admin tertentu, bukan pengganti panel dalam aplikasi.

## Kondisi paket VIP saat ini

Aplikasi saat ini menampilkan satu paket pembelian:

- **VIP Permanen**
- Harga normal: **Rp150.000**
- Diskon: **50%**
- Harga pembayaran: **Rp75.000**

Nama paket internal yang digunakan pada data dan validasi adalah `VIP+ Permanen`. `vip-admin.js` menerima verifikasi pembayaran untuk paket tersebut dengan nominal tepat **75000**. Jangan mengubah harga atau nama internal hanya pada satu tempat.

## Persiapan lingkungan operator

1. Gunakan komputer atau lingkungan privat yang hanya diakses operator tepercaya.
2. Di Firebase Console, buka **Project settings → Service accounts**.
3. Siapkan service-account key secara privat dan simpan di luar folder repository.
4. Pasang Node.js 18 atau lebih baru.
5. Dari folder `admin-tools`, pasang dependensi:
   
   ```bash
   npm ci
   ```

6. Atur `GOOGLE_APPLICATION_CREDENTIALS` ke lokasi file JSON privat tersebut.

Linux/macOS:

```bash
export GOOGLE_APPLICATION_CREDENTIALS="/lokasi-aman/firebase-admin-key.json"
```

Windows PowerShell:

```powershell
$env:GOOGLE_APPLICATION_CREDENTIALS="C:\lokasi-aman\firebase-admin-key.json"
```

Jalankan perintah dari direktori `admin-tools`, kecuali jika contoh secara eksplisit menggunakan path `admin-tools/vip-admin.js`.

## Perintah yang tersedia

### Mengatur admin utama

Akun admin utama yang diizinkan oleh skrip adalah `m.suara.pintar@gmail.com`.

Setelah akun tersebut sudah ada di Firebase Authentication:

```bash
node vip-admin.js set-primary-admin
```

Atau gunakan UID akun tersebut:

```bash
node vip-admin.js set-admin UID_FIREBASE
```

Skrip memastikan hanya akun email admin utama yang dapat memegang claim `admin: true`, dan mencabut claim admin dari akun lain yang ditemukan. Setelah perubahan claim, admin perlu memperbarui token ID atau keluar dan masuk kembali.

Untuk mencabut claim admin dari UID:

```bash
node vip-admin.js remove-admin UID_FIREBASE
```

### Verifikasi permintaan pembayaran

Pembayaran pelanggan harus dicocokkan secara manual dengan riwayat transaksi merchant QRIS M Digi Studio. Jangan melakukan verifikasi hanya berdasarkan keterangan yang dikirim pelanggan.

Atur UID admin utama untuk pemeriksaan operator:

```bash
export M_ASISTEN_ADMIN_UID="UID_ADMIN_FIREBASE"
```

Verifikasi permintaan berdasarkan ID dokumen pada koleksi `vip_payment_requests`:

```bash
node vip-admin.js verify ID_DOKUMEN_PERMINTAAN "Pembayaran QRIS cocok dengan riwayat transaksi QRIS merchant M Digi Studio"
```

Jika pembayaran tidak cocok:

```bash
node vip-admin.js reject ID_DOKUMEN_PERMINTAAN "Nominal atau ID transaksi QRIS tidak cocok"
```

Skrip hanya menerima permintaan berstatus `PENDING_REVIEW`, memeriksa bahwa paket internal adalah `VIP+ Permanen` dan nominalnya tepat Rp75.000, serta memastikan operator adalah admin utama. Verifikasi memperbarui data permintaan dan keanggotaan dalam transaksi Firestore serta menghapus penanda pending akun tersebut.

### Pemberian VIP manual

Untuk memberikan VIP permanen secara manual kepada akun yang sudah pernah masuk ke aplikasi dan memiliki dokumen `vip_members/{uid}`:

```bash
node vip-admin.js grant-permanent pengguna@example.com
```

Untuk akses sementara khusus pengujian:

```bash
node vip-admin.js grant-temporary pengguna@example.com 3
```

Akses sementara diberi penanda `testMode: true` dan bukan pembayaran pelanggan. Jangan menggunakan perintah ini untuk menggantikan proses verifikasi pembayaran.

## Notifikasi admin

`notify-admin.js` dijalankan oleh workflow GitHub Actions terjadwal setiap lima menit. Workflow menggunakan secret `FIREBASE_SERVICE_ACCOUNT_JSON`, memeriksa perubahan status akun/pembayaran, dan mengirim push notification ke perangkat admin yang terdaftar pada `admin_devices/{uid}`.

Event yang sudah terkirim dicatat di `admin_notification_events` untuk mencegah pengiriman ulang. Riwayat notifikasi disimpan di `admin_notifications`. Status pemeriksaan terakhir disimpan di `admin_notification_state`.

Jangan menjalankan skrip ini dari perangkat pelanggan atau menaruh kredensial Firebase Admin di aplikasi Android.

## Firestore Rules

Aturan Firestore berada di file root repository `firestore.rules`, dengan konfigurasi target di `firebase.json`. Pengujian aturan berada di `security-tests/` dan dijalankan pada workflow keamanan.

Perubahan atau deployment rules harus melalui pemeriksaan dan persetujuan tersendiri. Pastikan proyek tujuan adalah `m-messenger-9d903`. Jangan menganggap perubahan file lokal otomatis sudah diterapkan ke Firebase.

## Batasan dan catatan keamanan

- Alat ini tidak menerima atau mengunggah bukti pembayaran QRIS pelanggan.
- Alat ini tidak membaca riwayat transaksi QRIS merchant M Digi Studio secara otomatis.
- Firebase Admin SDK dapat melewati Firestore Security Rules; jalankan hanya sebagai operator tepercaya.
- Jangan pernah menyimpan service-account JSON, private key, password, atau token di source code.
- Jika kredensial pernah terekspos, cabut dan rotasi key melalui Firebase Console.
- Jangan mengubah nominal atau daftar paket tanpa menyelaraskan aplikasi Android, alat admin, dokumentasi, dan pengujian.
