# OpenCam Vivo V70 (Open Camera OMT — Vivo V70 Edition)

> **Khusus Vivo V70 5G (`V2538` / `PD2529`)** — Dioptimalkan khusus untuk hardware **Qualcomm Snapdragon 7 Gen 4 (`SM7750`)**, **GPU Adreno (TM) 722**, sensor utama **Sony IMX766 (f/1.88 + Hardware OIS)**, dan **OriginOS 6 (Android 16 / API 36)**.

Fork dari [Open Camera OMT](https://github.com/ysdede/opencamera-omt) & [Open Camera](https://opencamera.org.uk/) yang dikembangkan ulang secara khusus untuk menghasilkan foto berkarakter **kamera mirrorless (Sony α6000 tone)** dengan akselerasi **Hybrid CPU + GPU Vulkan 1.1 Compute**, video **4K60 hardware murni**, antarmuka bersih bergaya **One UI 8.5**, serta dukungan **Open Media Transport (OMT)** streaming.

---

## Perangkat Target & Profil Hardware

| Komponen | Spesifikasi Vivo V70 5G (`V2538`) |
|---|---|
| **OS** | OriginOS 6 (Android 16 / API 36), kompatibel penuh **16 KB ELF page size** |
| **SoC / GPU** | Qualcomm Snapdragon 7 Gen 4 (`SM7750`) / **Adreno (TM) 722** (Vulkan 1.3) |
| **Kamera Utama (ID 0)** | **Sony IMX766** 50MP Quad-Bayer → Camera2 `RAW_SENSOR` `4096×3072` (12,6 MP), f/1.88, **Hardware OIS**, `LEVEL_3`, ISO `50–3200`, Shutter `1/13.849s – 31,97s` |
| **Kamera Depan (ID 1)** | Samsung S5KJN1 (`4080×3072`), Autofocus, RAW, 4K60 |

> **Catatan Batasan OEM OriginOS 6**: CameraService Vivo membatasi akses lensa Ultra-Wide dan Telefoto 3× (`ID 2/3/4`) hanya untuk aplikasi kamera bawaan (`persist.camera.privapp.list`). Aplikasi ini memaksimalkan potensi penuh sensor utama **Sony IMX766 (ID 0)** dan kamera depan **(ID 1)**.

---

## Fitur Utama & Perubahan

### 1. Ultra Detail v3 — Hybrid CPU + GPU Vulkan Mirrorless Engine (`libultraraw.so`)
Pipeline komputasional RAW murni berbasis C++17 + **7 shader Vulkan 1.1 Compute (`fp32`)** yang dikompilasi ke SPIR-V embedded saat build (dengan **fallback otomatis 100% ke CPU** jika Vulkan tidak tersedia/gagal):
- **Fast 12-Frame ZSL Dual-Exposure RAW Burst (`~0,66 detik`)**:
  - Menggunakan `TEMPLATE_ZERO_SHUTTER_LAG` (fallback `TEMPLATE_PREVIEW`), `AF Freeze` agar fokus tidak hunting di tengah burst, background `HandlerThread` (`UltraRawReader`) dengan lock-free copy, dan pre-alokasi buffer native paralel.
  - Menggabungkan frame `0 EV` + `-2 EV` (*highlight protection*) dengan *gyro-gated reference selection*.
  - Pengaman *long exposure* otomatis untuk mode manual shutter lambat (`≥ 4s` mengambil 1 frame RAW utuh; `1s–3,9s` mengambil 3 frame).
- **Akselerasi Hybrid CPU (6-thread NEON) + GPU Vulkan (Adreno 722)**:
  - **Stage 1–2 (CPU)**: Pemilihan frame referensi tertajam (Tenengrad + Laplacian + gyro) & *EV-normalized full-res Gauss-Newton tile alignment*.
  - **Stage 3 (GPU Vulkan — `sr2x_ewa`, `lanczos2_h`, `lanczos2_v`)**: Strip-based **2× Anisotropic EWA Super-Resolution** + Dual-Exposure Linear RAW Fusion → 8-tap Anti-Ringing Lanczos2 (hemat memori, aman di bawah `maxSSBO=128MB` Adreno 722).
  - **Stage 4 (CPU)**: Koreksi otomatis **Radial Lateral Chromatic Aberration (CA)** sub-piksel.
  - **Stage 5 (GPU Vulkan — `rl_radial_h`, `rl_radial_v_ratio`, `rl_radial_v_step`, `rl_final_clamp`)**: 7 iterasi **Spatially-Varying Radial Damped Richardson-Lucy** (5×5 tengah → 7×7 tepi) dengan *hard clamp 3×3* (**0% halo putih**).
  - **Stage 6 (CPU) — Sony α6000 (BIONZ X Standard) Color Science**:
    - Kalibrasi warna sensor Sony IMX766 via DNG `ForwardMatrix` + adaptasi kromatik **Bradford D50 → D65** (putih awan bersih netral).
    - Mendukung `CONTROL_POST_RAW_SENSITIVITY_BOOST`, *adaptive midtone exposure anchor*, *natural shadow recovery* tanpa halo HDR palsu, kurva *Luminous Filmic S-Curve*, serta penyelarasan biru langit *cobalt*, hijau daun *emerald*, dan terracotta/merah dengan proteksi warna kulit.
    - Simpan JPEG kualitas **Q100** dengan orientasi fisik & EXIF yang benar.

### 2. Kontrol Pro (Manual ISO, Shutter hingga 32s, & Manual Focus)
- **Tombol `ISO` khusus di kiri bawah** (simetris dengan pil Zoom di tengah dan tombol Titik-4 di kanan bawah) untuk membuka panel kontrol Pro:
  - Chip pill **ISO** (`Auto · 50 · 100 · 200 · 400 · 800 · 1600 · 3200`) + slider halus & pembacaan angka live.
  - Preset cepat **Shutter Speed** dari **`1/2000s` hingga `32s`** (menyelaraskan ke batas fisik `31,97s` Sony IMX766) + slider kontinu.
  - Tetap aktif di mode **Photo** maupun **Video** dengan override `CONTROL_MODE_AUTO` agar tidak diblokir CamX HAL.
- **Manual Focus Slider**: Diperbaiki agar `LENS_FOCUS_DISTANCE` selalu dihormati oleh CamX (tidak tertimpa Scene Mode) dan bertumpuk rapi di atas panel slider tanpa tumpang tindih.

### 3. Antarmuka Ringkas Bergaya One UI 8.5
- **Bar Atas**: `Settings`, `Timer`, dan tombol **`Flash / Lightning`** khusus dengan modal dropdown di bawahnya.
- **Tombol Titik-4 di Kanan Bawah**: Membuka modal pengaturan cepat yang lebih lebar (`~324–340 dp`) dan rapi di atas kontrol bawah.
- **Menu Dibersihkan**: Hanya menyisakan mode **Ultra Detail** (menghapus `STD`, `NR`, `DRO`, `HDR`, `Pano`, `Fast Burst`, `Expo/Focus Bracketing`, `X-Night`, `EDOF`, duplikat `Timer`, `Repeat/Looping`, `Scene Mode`, dan `Color Effect` di Photo & Video).

### 4. Video 4K60 Hardware Murni, OIS, & OMT Streaming
- Membaca vendor tag Qualcomm (`StreamBasedFPSTable` & `SensorModeTable`) untuk mengaktifkan **4K 60 FPS hardware murni** (HEVC hingga 100 Mbps) dan **Hardware OIS**.
- **OMT Streaming**: Streaming real-time ke vMix / OBS / OMT Viewer via WiFi + mDNS dengan **Foreground Service `camera`** yang patuh Android 15/16 (OriginOS 6).

---

## Build & Pengujian

### Prasyarat
- JDK 17
- Android SDK (API 36) & **Android NDK r28 (`28.0.13004108`)** — menyertakan `glslc` untuk kompilasi shader Vulkan Compute.

### Build Debug APK
```bash
git clone https://github.com/adesu90/opencam-vivov70.git
cd opencam-vivov70
./gradlew assembleDebug
```
Output APK: `app/build/outputs/apk/debug/OpenCameraOMT-debug.apk`

### Verifikasi Unit Test & 16 KB Page Alignment
```bash
# 1. Native C++ unit tests (7/7 tests)
clang++ -std=c++17 -O2 -Wall -Wextra -Iapp/src/main/cpp/ultraraw \
  app/src/main/cpp/ultraraw/ultra_raw_align.cpp \
  app/src/main/cpp/ultraraw/ultra_raw_merge.cpp \
  app/src/main/cpp/ultraraw/ultra_raw_demosaic.cpp \
  app/src/main/cpp/ultraraw/ultra_raw_tone.cpp \
  app/src/main/cpp/ultraraw/ultra_raw_vulkan.cpp \
  app/src/test/cpp/ultra_raw_test.cpp -o /tmp/ultra_raw_test && /tmp/ultra_raw_test

# 2. JVM unit tests (profil Vivo V70 & UltraRaw)
./gradlew testDebugUnitTest --tests "*VivoDeviceProfileTest*" --tests "*UltraRawPipelineTest*"

# 3. Verifikasi 16 KB ELF page alignment (Android 15/16)
zipalign -c -P 16 -v 4 app/build/outputs/apk/debug/OpenCameraOMT-debug.apk
```

---

## Native Libraries (`16 KB Page Aligned`)

| Library | Deskripsi | Lisensi |
|---|---|---|
| `libultraraw.so` | Hybrid CPU + Vulkan 1.1 Compute RAW Super-Resolution, Radial RL, & Sony α6000 Color Engine | GPLv3 |
| `libomt.so` | Open Media Transport (OMT) protocol implementation | MIT |
| `libvmx.so` | VMX low-latency video codec | MIT |
| `libomtbridge.so` | JNI bridge antara Open Camera dan OMT/VMX | GPLv3 |

---

## Lisensi & Atribusi

Proyek ini dilisensikan di bawah **GNU General Public License v3.0** — lihat [gpl-3.0.txt](gpl-3.0.txt).

- **Original Open Camera** — Copyright 2013–2025 Mark Harman ([opencamera.org.uk](https://opencamera.org.uk/))
- **Open Camera OMT Integration** — Copyright 2026 ysdede ([github.com/ysdede/opencamera-omt](https://github.com/ysdede/opencamera-omt))
- **Vivo V70 Hybrid Vulkan & Sony α6000 Edition** — Dokumentasi teknis lengkap tersedia di [docs/vivo-v70-originos6-notes.md](docs/vivo-v70-originos6-notes.md).
