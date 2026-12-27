# AutoClick (Android)

**Bahasa Indonesia:** Aplikasi auto-clicker native Android (Kotlin) yang ringan (`< 1 MB`), bebas iklan, dan open-source dengan kontrol kecepatan presisi, durasi sentuhan, multi-titik (`1–10` target), dan ganti template langsung dari overlay.

**English:** Lightweight (`< 1 MB`), ad-free, open-source native Android auto-clicker written in Kotlin with configurable click intervals, touch duration, multi-target support (`1–10` targets), and instant in-overlay template switching.

### Unduh APK / Download APK
➡️ **[Download AutoClick APK Terbaru (GitHub Releases)](https://github.com/Limzy71/autoclick-android/releases/latest)**

---

## Fitur Utama / Key Features
- **Tanpa Root / No Root Required:** Menggunakan `AccessibilityService` (`dispatchGesture`) dan `TYPE_ACCESSIBILITY_OVERLAY` (tidak memerlukan izin overlay terpisah dan aman dari blokir *untrusted touch* di Android 12+).
- **3 Template Bawaan + Maksimal 5 Template Buatan Sendiri:**
  - **Cepat & Aman (ms):** jeda tetap `25 ms` (titik 2–3 bertahap `35` & `30 ms`), durasi sentuhan `40 ms`, batas `5 menit`.
  - **Santai (Detik):** jeda tetap `2 detik` (titik 2: `3 detik`), durasi sentuhan `40 ms`, batas `5 menit`.
  - **Berkala (Menit):** jeda tetap `1 menit`, durasi sentuhan `40 ms`, berhenti manual.
  - **Buat, Edit, & Hapus Template Sendiri:** atur bebas nama (maks. 25 karakter), jeda (`20 ms`–`60 menit`), durasi sentuhan (`20–500 ms`), dan jumlah titik (`1–10`), plus **simpan tata letak titik & ganti template langsung dari panel overlay**.
- **Multi-Titik Presisi (`1–10` Target) & Animasi Denyut GPU:**
  - Titik bidik putih di tengah lingkaran menunjukkan pixel klik yang tepat.
  - Lingkaran biru = mengikuti jeda global, lingkaran kuning + label angka (mis. `35ms`) = jeda khusus per titik, lingkaran hijau + efek denyut = sedang aktif mengetuk.
- **Mode 2 Fase (`Semua` vs `1 Dulu` → `2→N`):** Tahan klik hanya di titik `1` sambil menunggu tombol/popup muncul, lalu sentuh `2→N` sekali untuk langsung berpindah ke titik `2` sampai `N` tanpa risiko salah pencet (pilihan `1 Dulu`/`Semua` tersimpan otomatis per template).
- **Batas Berhenti Otomatis & Emergency Stop:** Berhenti otomatis berdasarkan jumlah klik atau durasi, serta berhenti darurat instan lewat tombol **Pause**, tombol fisik **Volume Turun**, atau mematikan layar.
- **Tema Gelap OLED / Tema Terang & Privasi Terjaga:** Dilengkapi panduan satuan di menu pojok kanan atas (`⋮`), `canRetrieveWindowContent="false"`, dan `allowBackup="false"`.

---

## Cara Install (Android 7.0+) / Installation
1. Unduh file `.apk` terbaru dari halaman **Releases** GitHub repositori ini (*Download the latest `.apk` from GitHub Releases*).
2. Install `.apk` di HP Android kamu (aktifkan *Install unknown apps* jika diminta).
3. Buka **AutoClick** → ketuk **Aktifkan Aksesibilitas** → nyalakan layanan **AutoClick**.

### Khusus Android 13 / 14 / 15 (Restricted Settings)
Android secara default mengunci izin Aksesibilitas untuk aplikasi yang di-install di luar Play Store:
1. Buka **Pengaturan HP → Aplikasi → AutoClick (Info Aplikasi)**.
2. Ketuk ikon **titik tiga (⋮)** di pojok kanan atas → pilih **Izinkan setelan terbatas (Allow restricted settings)**.
3. Kembali ke **Aksesibilitas** dan aktifkan **AutoClick**.

### Catatan Aplikasi Perbankan / Banking App Notice
- **ID:** Sebagian aplikasi m-banking (misalnya SeaBank, Livin', dan sejenisnya) secara resmi memblokir pembukaan aplikasi jika mendeteksi APK dari luar Play Store yang memiliki izin `AccessibilityService`. Ini bukan virus atau bug, melainkan proteksi standar keamanan bank. Jika mengalami hal ini, matikan Aksesibilitas atau uninstall sementara AutoClick saat memakai m-banking, atau gunakan AutoClick di perangkat kedua.
- **EN:** Some mobile banking apps intentionally refuse to open when a sideloaded app declaring `AccessibilityService` is installed as part of standard anti-tapjacking protection (not a bug or malware). Disable Accessibility, temporarily uninstall AutoClick while banking, or use a secondary device.

---

## Build & Rilis Otomatis (Developer)
```bash
./gradlew testDebugUnitTest lintVitalRelease assembleRelease
```

Untuk merilis APK bertanda tangan (*signed*) secara otomatis ke **GitHub Releases**, tambahkan keempat GitHub Secrets berikut (`Settings → Secrets and variables → Actions`) lalu push tag `v1.0.0`:
- `KEYSTORE_BASE64` — file `.jks` hasil encode Base64
- `KEYSTORE_PASSWORD`
- `KEY_ALIAS`
- `KEY_PASSWORD`

> **Catatan:** Workflow rilis otomatis menolak tag `v*` jika salah satu secret signing di atas belum diisi agar pengguna tidak menerima APK *unsigned* yang gagal di-install. Untuk uji coba build tanpa rilis, jalankan workflow secara manual lewat **Actions → Release APK → Run workflow**.

## Disclaimer
AutoClick adalah alat bantu klik umum (*general-purpose auto-clicker*). Penggunaan pada aplikasi pihak ketiga sepenuhnya menjadi tanggung jawab pengguna sesuai syarat & ketentuan masing-masing platform.
