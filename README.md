# M Asisten

Repository Android untuk aplikasi **M Asisten**.

- **Android applicationId:** `com.m.launchervoice`
- **Firebase project:** `m-messenger-9d903`
- **Bahasa utama:** Indonesia
- **Build resmi saat ini:** GitHub Actions workflow `.github/workflows/blank.yml`

## Struktur penting

| Lokasi | Fungsi |
|---|---|
| `.github/workflows/blank.yml` | Build Android dan pemeriksaan keamanan. Saat ini workflow masih menghasilkan sebagian besar proyek Android dari skrip generator. |
| `.github/workflows/admin-notifications.yml` | Pemeriksaan berkala dan pengiriman notifikasi admin melalui Firebase Cloud Messaging. |
| `admin-tools/` | Utilitas tepercaya untuk verifikasi pembayaran dan notifikasi admin. Hanya dijalankan di lingkungan admin, bukan di APK. |
| `firestore.rules` | Aturan keamanan Firestore untuk akun, permintaan pembayaran, VIP, dan administrasi. |
| `security-tests/` | Pengujian aturan keamanan Firestore. |
| `launcher_icon.png` | Sumber gambar ikon launcher yang dipakai proses build. |
| `firebase.json` | Konfigurasi Firebase CLI. |

## Keamanan dan rahasia

- Jangan menghapus atau mengganti GitHub Secrets, kunci signing, konfigurasi Firebase, atau kredensial admin saat merapikan repository.
- Jangan pernah menambahkan service-account JSON, private key, password, atau token ke source APK maupun repository.
- `FIREBASE_SERVICE_ACCOUNT_JSON` dipakai workflow notifikasi admin.
- `GOOGLE_SERVICES_JSON_BASE64` dan variabel signing dipakai oleh proses build jika tersedia.
- Aktivasi VIP harus dilakukan melalui proses admin tepercaya setelah pembayaran diverifikasi.

## Status perapian repository

Pekerjaan pemisahan source Android dari generator masih bertahap. Jangan menghapus generator `.github/workflows/blank.yml` sebelum seluruh file Android hasil generator dipindahkan, dibandingkan, dan berhasil dibangun dari struktur proyek normal.

Branch `maintenance/repository-cleanup` dipakai untuk menyiapkan perapian secara aman. Perubahan pada branch ini belum mengganti branch `main` dan belum dirilis ke pengguna.

Lihat [audit perapian repository](docs/REPOSITORY_CLEANUP_AUDIT.md) untuk daftar temuan dan keputusan file.
