# OpenCam Vivo V70 (Open Camera OMT — Vivo V70 Edition)

> **Khusus Vivo V70 5G (`V2538` / `PD2529`)** — Dioptimalkan khusus untuk hardware **Qualcomm Snapdragon 7 Gen 4 (`SM7750`)**, **GPU Adreno (TM) 722**, **Qualcomm Hexagon HTP / NPU (QNN & LiteRT)**, sensor utama **Sony IMX766 (f/1.88 + Hardware OIS)**, dan **OriginOS 6 (Android 16 / API 36)**.

Fork dari [Open Camera OMT](https://github.com/ysdede/opencamera-omt) & [Open Camera](https://opencamera.org.uk/) dengan pipeline **Hybrid CPU + GPU Vulkan 1.1 Compute + Native Qualcomm Hexagon HTP (NPU)** (**~6–7 detik** per foto Ultra Detail RAW, **~8.5 detik** Portrait 3D Bokeh, **~9.2 detik** 20× Zoom + AI SR), profil warna **Vivid** (warna persis Sony α6000 + *shadow-only lift & denoise* + AI netral-warna + YOLOX Subject-Tracking AF), **ZEISS Natural HDR**, dan **Sony α6000 (100% Pure GPU+CPU)**, **Portrait Bokeh 3D** (HDR otomatis nonaktif di mode Portrait), **Android 14+ Ultra HDR Gain Map** (ZEISS), video **2K/4K 60fps bitrate tinggi anti-frame-drop + AAC Stereo 48 kHz 256 kbps** dengan **Cinematic Face-Chasing & YOLOX Object-Tracking AF**, penyimpanan langsung ke **`DCIM/Camera`** (menyatu dengan galeri Vivo), serta dukungan **Open Media Transport (OMT)** streaming.

---

## Perangkat Target & Profil Hardware

| Komponen | Spesifikasi Vivo V70 5G (`V2538`) |
|---|---|
| **OS** | OriginOS 6 (Android 16 / API 36), kompatibel penuh **16 KB ELF page size** |
| **SoC / GPU / NPU** | Qualcomm Snapdragon 7 Gen 4 (`SM7750`) / **Adreno (TM) 722** (Vulkan 1.3) / **Hexagon HTP (Qualcomm QNN 1.29 & LiteRT)** |
| **Kamera Utama (ID 0)** | **Sony IMX766** 50MP Quad-Bayer → Camera2 `RAW_SENSOR` `4096×3072` (12,6 MP), f/1.88, **Hardware OIS**, `LEVEL_3`, ISO `50–3200`, Shutter `1/13.849s – 31,97s` |
| **Kamera Depan (ID 1)** | Samsung S5KJN1 (`4080×3072`), Autofocus, **5-Frame Smart HDR + Temporal MFNR** (`+0.6 EV` sensor base + `-2 EV` highlight saver) + Selfie AI Pipeline (SDR bersih tanpa Gain Map), 4K60 |

---

## Perbandingan Profil Warna & Akselerasi Hardware

| Profil | Pipeline Utama | AI On-Device (Kamera Belakang) | Ultra HDR Gain Map | Karakteristik |
|---|---|---|---|---|
| **Vivid (`vivid`)** | Multi-Frame RAW (CPU + Vulkan GPU) | **Aktif — Netral Warna** (`neutralColorOnly = true`) + **YOLOX Subject-Tracking AF** di preview Foto | **Nonaktif** | Render dasar identik Sony Standard + *Shadow-Only Region Lift* (`+0.65 EV`) & *Shadow-Only Luma+Chroma Denoise* di Linear RAW, lalu **Vivid look** (`ultra_raw_vivid.cpp`): warna hasil kalibrasi Galeri vivo + tone lokal yang menjaga gradasi highlight dan membuka area gelap luas, dengan setelan khusus **malam redup** (hitam pekat, warna tebal tanpa menggeser rona, pembersih kabut) + AI *dark-subject lift* (`<= +0.30 EV`), mata, Portrait Bokeh 3D, & zoom `>= 4x`. Di kamera depan, menjalankan pipeline selfie iPhone utuh |
| **ZEISS (`zeiss`)** | Multi-Frame RAW (CPU + Vulkan GPU) | **Aktif — Netral Warna** (`neutralColorOnly = true`) | **Aktif** (`ISO 21496-1`, nonaktif di Portrait) | **100% warna asli vivo ZEISS CCM**, Natural HDR anti-halo, area gelap terbuka natural, detail optik tajam |
| **Sony (`sony_standard`, `classic_chrome`, `rich_warm`, `monochrome`)** | Multi-Frame RAW (CPU + Vulkan GPU) | **Nonaktif (0 model)** | **Nonaktif** | **100% murni CPU + Vulkan GPU** tanpa pemrosesan AI sama sekali |

---

## Fitur Utama

### 1. Ultra Detail v3 — Hybrid CPU + GPU Vulkan Mirrorless Engine (`libultraraw.so`)
- **Kecepatan ~6–7 detik/foto & anti-panas**: seluruh tahap berat (*merge* `sr2x_ewa.comp`, Radial RL `rl_deconv.comp`, Vivid Tone-Map + Shadow Lift `tone_map.comp`, dan 2-skala Shadow Denoise `shadow_denoise.comp` + `shadow_denoise_coarse.comp`) berjalan penuh di **Vulkan GPU (Adreno 722)** dengan worker thread dibatasi 4 core (`THREAD_PRIORITY_DEFAULT`) agar tetap dingin.
- **Adaptive Multi-Frame ZSL Dual-Exposure RAW Burst**:
  - **8 frame** di siang hari / zoom normal (`ISO < 400`, `< 10x`), **10 frame** di malam hari (`ISO >= 400`), dan **12 frame** *lucky-frame* pada telephoto jauh (`>= 10x`), dengan pengaman shutter OIS (`1/25s` pada `ISO >= 1000`, `1/30s` pada `ISO >= 500`).
  - **Mode gelap otomatis** (kamera belakang): saat preview mentok di `ISO 3200` dan masih butuh *boost* `>= 2x`, bukaan per frame diperpanjang hingga `1/8s`, dipersingkat otomatis menurut goyangan tangan (giroskop) dan zoom.
  - **Mode redup otomatis** (kamera belakang `Vivid`, `ISO >= 1000` & preview gelap): bukaan sampai `2x` dengan ISO diturunkan setara, menunggu fokus selesai (maks. ~1 detik tambahan), penyelarasan yang tidak tertipu bintik, dan pembatas supaya AI tidak meluberkan warna. Tempat terang tetap memakai jalur lama.
  - **Koreksi cahaya campuran** (lampu hangat + layar): kuning lampu dinetralkan di data sensor sebelum *tone mapping*, jadi warna benda tidak memudar.
  - **Layar TV/laptop di dalam foto**: layar dikenali dari warna dan kecerahannya, lalu ditahan supaya gambarnya tidak memutih, kebiruan, atau berkabut. Saat layar menjadi satu-satunya cahaya, ruangan dicerahkan secukupnya dan warna merah di bagian gelap dibuang. Tidak aktif di tempat yang sangat terang.
  - **Catatan bukaan per bidikan**: bidikan yang catatannya belum tiba memakai bukaan yang direncanakan, bukan catatan bidikan lain. Sebelumnya bidikan gelap bisa dianggap normal dan merusak penggabungan.
  - Pengaman *long exposure* otomatis (`≥ 4s` mengambil 1 frame RAW utuh; `1s–3,9s` mengambil 3 frame).
  - **Mode Portrait (depan & belakang)**: seluruh HDR & Ultra HDR Gain Map dinonaktifkan total agar tidak menyilaukan; kamera depan tetap menjalankan 5-frame `0 EV` MFNR bersih.
- **Shadow-Only Lift & 2-Scale High-ISO Denoise untuk Profil `Vivid` (Vulkan GPU Linear RAW)**:
  - Mengangkat **hanya area gelap** (`+0.65 EV`, *grey-closing guard* menjaga kabel/ranting tipis terhadap langit tetap gelap tajam) + 2-skala shadow denoise (*coarse 1/2-res 7×7* untuk high-ISO + *5×5 edge-preserving bilateral luma* & *1/4-grid luma-guided chroma*) khusus bayangan (`lum < 0.28`).
  - Area terang dan langit (`lum >= 0.28`) **0% disentuh** (identik persis Sony Standard).
- **Radial Lateral CA + Backlit LoCA Defringe** + **7-iterasi Radial Damped Richardson-Lucy** di Vulkan GPU.

### 2. AI On-Device — Native Qualcomm Hexagon HTP (`QNN_HTP`) + LiteRT
Dokumentasi teknis lengkap tersedia di [docs/ultra-detail-npu-features.md](docs/ultra-detail-npu-features.md).

- **100% Native Hexagon HTP (Zero CPU Fallback)** melalui [HexagonQnnRunner.java](app/src/main/java/net/sourceforge/opencamera/ultraraw/HexagonQnnRunner.java) + **ONNX Runtime QNN 1.29.0** (`libQnnHtp.so` + `ADSP_LIBRARY_PATH` + `session.disable_cpu_ep_fallback = 1`) dengan **persistent HTP graph context cache** (`files/qnn_cache/*_htp_ctx.onnx`), sehingga model tidak pernah di-compile ulang tiap jepretan (init dari cache hanya `128–243 ms`).
- **YOLOX Subject-Tracking AF (`yolox_qnn/`)**: berjalan native di **Hexagon HTP** (`init=243ms` dari cache), aktif di **Video** (`~5.5 Hz`) dan di **preview Foto/Portrait profil `Vivid`** (`~1.3 Hz`, otomatis jeda saat saving / *Tap-to-Focus* / *Manual Focus*).
- **Real-ESRGAN-x4plus 20× Zoom SR (`real_esrgan_qnn/`)**: berjalan native di **Hexagon HTP** (`init=128ms`, 30 tile `576×688` dengan 8px overlap anti-seam = **`2.05s`**) + *edge-protected subtle blend* (`8–20%`) agar noise berkurang tanpa halusinasi huruf/teks.
- **NAFNet-DeNoise High-ISO (`nafnet_denoise/*.onnx`)* di Hexagon HTP**: aktif otomatis saat **`ISO >= 250`** (profil `Vivid` & `ZEISS`, *zero AI* di `Sony`) menggunakan **Edge-Guarded Chroma/Luma Neural Residual Transfer** (`1536×1152`, 35 tiles = **`~3.3–4.0s`** dari cache `QNN_HTP`, *prewarm* di background saat buka app). Membersihkan bintik warna (`chromaMix 70–85%`) & grain dinding/shadow (`lumaMix 55–75%` di area datar, turun otomatis ke `~5%` di tepi tajam) sehingga **ketajaman 12 MP tetap 100% utuh**. Khusus `Vivid`: seluruh foto diproses pada 1/2 resolusi (63 tiles, ~5–6 s, campuran luma 70%) dan grain 1–2 px hanya dikurangi sebagian agar tekstur tetap alami.
- **Portrait Bokeh 3D (`midas_qnn/`)**: peta kedalaman 3D **MiDaS-V2 (`w8a8`)** di **Hexagon HTP** (inferensi hanya **`11.5 ms`**!) + blur lensa melingkar (*24-tap Vogel disc*) + proteksi tepi rambut `selfie_multiclass`.
- **Selfie Kamera Depan (`Vivid` & `ZEISS`)**:
  - **5-Frame Smart HDR + Temporal MFNR**: frame utama `+0.6 EV` di sensor + frame `-2 EV` penyelamat highlight monitor/jendela, *tight ghost-rejection*, denoise chroma 1/4-res, *detail-aware unsharp*, dan *strip* gainmap lama dari HAL agar wajah cerah alami di Galeri.
  - **Selfie AI Polish**: `selfie_multiclass_256x256.tflite` + `face_landmark_with_attention.tflite` (*catchlight* mata & *under-eye soft lift*).

| No | Model (`app/src/main/assets/models/`) | Runtime & Akselerator | Ukuran | Status & Fungsi |
|---|---|---|---:|---|
| 1 | `yolox_qnn/` (`w8a8` ONNX) | **Hexagon HTP (`QNN_HTP`)** | 34.0 MB | **Aktif** — Deteksi 80 kelas COCO (`init=243ms` cache) untuk **Video & Vivid Photo Subject-Tracking AF** |
| 2 | `real_esrgan_qnn/` (`w8a8` ONNX) | **Hexagon HTP (`QNN_HTP`)** | 65.0 MB | **Aktif (zoom `>= 4x`)** — 4× Super-Resolution (`init=128ms`, 30 tiles `2.05s`, blend 8–20% anti-halusinasi teks) |
| 3 | `midas_qnn/` (`w8a8` ONNX) | **Hexagon HTP (`QNN_HTP`)** | 64.0 MB | **Aktif (Portrait only)** — Peta kedalaman 3D `256×256` (**`11.5 ms`** inferensi) untuk **Portrait Bokeh 3D** |
| 4 | `selfie_multiclass_256x256.tflite` | Google MediaPipe (LiteRT) | 16.0 MB | **Aktif** — segmentasi 6 kelas wajah/kulit/rambut (*dark-subject lift* netral-warna `Vivid`/`ZEISS`, *skin polish* selfie, guard rambut Portrait) |
| 5 | `face_landmark_with_attention.tflite` | Google MediaPipe (LiteRT) | 2.4 MB | **Aktif (on-demand)** — 478 titik wajah (*catchlight* mata & *under-eye soft lift*) |
| 6 | `yolox_w8a8.tflite` | LiteRT (fallback cadangan) | 9.0 MB | **Fallback** — hanya dipakai jika QNN HTP tidak tersedia |
| 7 | `nafnet_denoise/*.onnx`* | **Hexagon HTP (`QNN_HTP`)** | 444 MB | **Aktif (`ISO >= 250`)** — Edge-Guarded Chroma/Luma Residual Denoise (`1536×1152`, 35 tiles `~3.3–4.0s` cache, dinding bersih & detail 12 MP tetap tajam). `Vivid`: seluruh foto pada 1/2 resolusi (`2048×1536`, 63 tiles, ~5–6 s) + grain 1–2 px dikurangi sebagian (`HalfResDenoise.java`) |

> \* File >100 MB (`nafnet_denoise/`) dikecualikan dari Git via `.gitignore` dan dapat diunduh langsung dari repositori publik Qualcomm AI Hub (`v0.68.0`).

### 3. Video 2K/4K 60fps Anti-Frame-Drop, Audio 256 kbps & Cinematic Face-Chasing AF
- **Bitrate Video Otomatis Ultra-Mulus**: **60 Mbps** (1080p 60fps), **100 Mbps** (2K 60fps), **120 Mbps** (4K 60fps) + dukungan **HEVC 10-bit HLG10/HDR10**.
- **Audio Video Studio**: default **AAC Stereo 48 kHz 256 kbps** (`CAMCORDER` dual-mic DSP).
- **Anti-Frame-Drop Hardware**: vendor tag Qualcomm `StreamBasedFPSTable` + mode ISP `FAST` pada `>= 50fps` + kombinasi **Hardware OIS + Android 13+ Preview/EIS Stabilization**.
- **Cinematic Face-Chasing + YOLOX Object-Tracking AF (0 Frame Drop)** + pemilih langsung Resolusi & FPS di badge atas (`4K · 60` / `2K · 60`).

### 4. Kontrol Pro, Tap-to-Focus & OMT Streaming
- **Kontrol Pro**: Manual ISO (`50–3200`), Shutter (`1/2000s – 32s`), & Manual Focus.
- **Tap-to-Focus + Switch Face Detection**: ketuk layar menangguhkan sementara prioritas wajah & YOLOX tracker agar fokus mengunci titik ketukan.
- **OMT Streaming**: streaming real-time ke vMix / OBS / OMT Viewer via WiFi + mDNS.

---

## Build & Pengujian

### Prasyarat
- **JDK 17**
- Android SDK (API 36, `minSdk 24`) & **Android NDK r28 (`28.0.13004108`)**

### Build Debug APK
```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew :app:assembleDebug \
  -Porg.gradle.java.installations.auto-detect=false \
  -Porg.gradle.java.installations.paths=/opt/homebrew/opt/openjdk@17
```
Output APK: `app/build/outputs/apk/debug/OpenCameraOMT-debug.apk`

---

## Native Libraries (`16 KB Page Aligned`)

| Library | Deskripsi | Lisensi |
|---|---|---|
| `libultraraw.so` | Hybrid CPU + Vulkan 1.1 Compute RAW Super-Resolution, Shadow-Only Denoise/Lift, Natural HDR, Radial RL, LoCA Defringe & AI Post-Processing | GPLv3 |
| `libomt.so` | Open Media Transport (OMT) protocol implementation | MIT |
| `libvmx.so` | VMX low-latency video codec | MIT |
| `libomtbridge.so` | JNI bridge antara Open Camera dan OMT/VMX | GPLv3 |

---

## Dokumentasi & Lisensi

- Dokumentasi fitur Ultra Detail, Profil Vivid & AI On-Device: [docs/ultra-detail-npu-features.md](docs/ultra-detail-npu-features.md)
- Catatan teknis Vivo V70 & OriginOS 6: [docs/vivo-v70-originos6-notes.md](docs/vivo-v70-originos6-notes.md)
- Dilisensikan di bawah **GNU General Public License v3.0** ([gpl-3.0.txt](gpl-3.0.txt)).
