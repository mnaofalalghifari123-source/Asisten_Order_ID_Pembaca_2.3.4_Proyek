# Asisten Order ID Pembaca 2.3.4

Aplikasi pendamping Lalamove Driver Indonesia dengan dukungan **Shizuku + Jalur Cadangan Shizuku Shell** untuk Android 14 / 15 (termasuk Infinix XOS 15), filter **Pooling**, filter jarak pengiriman **1–40 km**, serta filter metode pembayaran **Tunai** (ikon uang kertas) dan **Non-Tunai** (ikon dompet).

## Pembaruan Utama v2.3.4

1. **Jalur Cadangan Otomatis Shizuku Shell (`ShizukuState.SHELL_CONNECTED`)**: Mengatasi status kuning *"Shizuku Diizinkan · Menghubungkan layanan…"* yang macet pada Android 15 / Infinix XOS 15 ketika `bindUserService` tertahan. Jika `UserService` belum tersambung dalam **2,5 detik** (atau saat tombol **Izinkan Shizuku** / **Cek status** diketuk), aplikasi otomatis beralih menggunakan proses shell Shizuku untuk memindai hierarki layar (`uiautomator dump`), mendeteksi ikon pembayaran (`screencap`), membuka kartu order (`input tap`), dan menggeser tombol terima order (`input swipe`).
2. **Dukungan Penuh Filter Lalamove Driver Indonesia**: Mendukung filter jenis order (**Prioritas**, **Regular**, **Pooling**, **Semua**), jarak jemput **1–5 km**, jarak pengiriman **1–40 km**, mode **Searah**, metode pembayaran **Tunai & Non-Tunai**, tarif minimum, dan filter armada.

## Menghasilkan APK di GitHub

1. Ekstrak file ZIP ini dan letakkan seluruh isinya langsung di akar repositori GitHub Anda (termasuk folder tersembunyi `.github/workflows/build-apk.yml`).
2. Jalankan `git add -A`, `git commit -m "Update ke v2.3.4 (Jalur cadangan Shizuku Shell)"`, lalu `git push`.
3. Buka tab **Actions → Build APK** di GitHub, tunggu hingga proses selesai, lalu unduh **Artifacts → app-debug** untuk mendapatkan `app-debug.apk`.
