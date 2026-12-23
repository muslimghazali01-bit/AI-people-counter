# Smart People Counter AI (Android APK & Raspberry Pi 3)

Sistem pengira manusia masa nyata (*real-time*) menggunakan **AI TFLite INT8 (COCO SSD-MobileNet — kelas `person`)** + **NMS (Non-Maximum Suppression)**, **CentroidTracker Dwi-Hala (Masuk / Keluar / Anggaran Di Dalam / Jumlah Laluan)**, **SQLite (WAL)**, **Graf Masuk & Keluar Ikut Jam**, **Export CSV**, dan **Dashboard Web Mod Gelap** dengan keselamatan **Login/Password**.

Projek ini menyokong **2 platform** (struktur sama seperti `AI-car-counter`):
1. **Android APK (`android/`)** — Aplikasi **Smart People AI** (`com.peoplecounter.ai`, boleh dipasang serentak bersama *Smart Traffic AI*) menggunakan kamera fon (belakang/hadapan), model AI terbina, bateri terbina, dan **Web Server terbina (port 8080)**.
2. **Raspberry Pi 3 / PC (`app.py`)** — Versi Python/Flask + Webcam USB + Cloudflare Tunnel.

---

## Ciri Utama Kiraan Manusia

- **4 Metrik Masa Nyata:**
  - **Anggaran Di Dalam (*Occupancy*):** `Masuk − Keluar` (dengan pilihan **Amaran Had Kapasiti Maksimum** jika penuh).
  - **Masuk (*In*):** Jumlah pengunjung yang melintas ke arah masuk (Hijau).
  - **Keluar (*Out*):** Jumlah pengunjung yang melintas ke arah keluar (Oren/Amber).
  - **Jumlah Laluan (*Footfall*):** Jumlah keseluruhan `Masuk + Keluar` (Cyan).
- **Garisan Kiraan Fleksibel (Mendatar ↕ & Menegak ↔):**
  - Pilih **Mendatar (Atas ↔ Bawah)** untuk kamera dari atas pintu atau **Menegak (Kiri ↔ Kanan)** untuk kamera tepi koridor.
  - Suis **Songsangkan Arah Masuk / Keluar** supaya sentiasa sepadan dengan sudut pemasangan kamera anda.
- **Pengesanan Manusia Lebih Tepat:**
  - Menggunakan kelas `person` daripada model INT8 COCO SSD-MobileNet + **IoU NMS** untuk mengelak kotak bertindih mengira orang yang sama dua kali.
  - ID penjejakan kekal dan tahan gangguan seketika (*occlusion survival*) sehingga 15 bingkai.

---

## Bahagian 1: Aplikasi Android APK (`Smart People AI`)

### Ciri Utama APK
- **100% Berdiri Sendiri (Standalone):** Model AI `detect.tflite` (INT8 + XNNPACK) terbina di dalam APK — terus jalan sebaik dipasang.
- **Kamera Belakang / Hadapan & Zoom (1.0x–4.0x):** Boleh tukar kamera depan/belakang terus dari tab Kalibrasi + laras Zon ROI 4 penjuru.
- **Graf 24 Jam & Export/Kongsi CSV:** Carta bar berkumpulan (*Masuk* vs *Keluar*) terbina 100% *offline* + eksport & kongsi laporan CSV terus ke WhatsApp/Google Drive/Email.
- **Web Server Terbina (Port 8080 + Akaun Admin & Penyelia):** Pantau *live feed*, laras garisan kiraan, dan muat turun CSV dari fon/PC lain melalui WiFi atau **Tailscale (4G/5G)**.
- **Mod Jimat Skrin:** Gelapkan skrin fon untuk jimat bateri semasa operasi lama (ketik 2x untuk buka semula).

### Cara Pasang APK di Telefon Android
1. Muat turun **`SmartPeopleAI-v1.0.0.apk`** daripada folder **`releases/`** (atau bahagian Releases repositori ini).
2. Buka fail `.apk` di telefon Android (benarkan *Install from unknown sources* jika diminta).
3. Buka aplikasi **Smart People AI** dan benarkan akses **Kamera** & **Notifikasi**.
4. Di tab **Akses Jauh**, tukar **Username & Password** login web anda (lalai: `admin` / `manusia123`).

### Cara Pantau Live Feed Dari Network Berbeza (4G/5G Guna Tailscale)
1. Pasang aplikasi percuma **Tailscale** di Google Play Store pada **fon kamera** dan **fon/PC pemantau** anda.
2. Log masuk akaun yang sama pada kedua-dua peranti dan aktifkan Tailscale.
3. Dalam aplikasi **Smart People AI** → tab **Akses Jauh** → tekan **Semak IP** → salin pautan **`[TAILSCALE 4G/5G] http://100.x.x.x:8080`**.
4. Buka pautan tersebut di *browser* peranti pemantau dan log masuk.

---

## Bahagian 2: Versi Raspberry Pi 3 / PC

1. Salin atau `git clone` repo ini ke Raspberry Pi 3 (contoh `/home/pi/people-counter`):
   ```bash
   git clone https://github.com/muslimghazali01-bit/AI-people-counter.git ~/people-counter
   cd ~/people-counter
   chmod +x setup_pi.sh setup_cloudflare.sh
   bash setup_pi.sh
   ```
2. Tukar kata laluan login di `.env` dan *restart* servis:
   ```bash
   nano ~/people-counter/.env
   sudo systemctl restart people-counter
   ```
3. Aktifkan Cloudflare Tunnel (pilihan untuk akses jauh):
   ```bash
   bash setup_cloudflare.sh
   cloudflared tunnel --url http://localhost:8080
   ```
