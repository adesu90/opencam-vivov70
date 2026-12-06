# OpenCam Vivo V70 (Open Camera OMT — Vivo V70 Edition)

> **Khusus Vivo V70 5G (`V2538` / `PD2529`)** — Dioptimalkan khusus untuk hardware **Qualcomm Snapdragon 7 Gen 4 (`SM7750`)**, **GPU Adreno (TM) 722**, **Qualcomm Hexagon NPU (NNAPI)**, sensor utama **Sony IMX766 (f/1.88 + Hardware OIS)**, dan **OriginOS 6 (Android 16 / API 36)**.

Fork dari [Open Camera OMT](https://github.com/ysdede/opencamera-omt) & [Open Camera](https://opencamera.org.uk/) dengan pipeline **Hybrid CPU + GPU Vulkan 1.1 Compute + 10 Model Qualcomm Hexagon NPU**, profil warna **iPhone 16 Smart HDR**, **ZEISS Natural HDR**, dan **Sony α6000 (100% Pure GPU+CPU)**, **Portrait Bokeh 3D**, **Semantic AWB**, **Android 14+ Ultra HDR Gain Map**, video **2K/4K 60fps bitrate tinggi anti-frame-drop + AAC Stereo 48 kHz 256 kbps** dengan **Cinematic Face-Chasing & YOLOX Object-Tracking AF**, penyimpanan langsung ke **`DCIM/Camera`** (menyatu dengan galeri Vivo), serta dukungan **Open Media Transport (OMT)** streaming.

---

## Perangkat Target & Profil Hardware

| Komponen | Spesifikasi Vivo V70 5G (`V2538`) |
|---|---|
| **OS** | OriginOS 6 (Android 16 / API 36), kompatibel penuh **16 KB ELF page size** |
| **SoC / GPU / NPU** | Qualcomm Snapdragon 7 Gen 4 (`SM7750`) / **Adreno (TM) 722** (Vulkan 1.3) / **Hexagon NPU (NNAPI)** |
| **Kamera Utama (ID 0)** | **Sony IMX766** 50MP Quad-Bayer → Camera2 `RAW_SENSOR` `4096×3072` (12,6 MP), f/1.88, **Hardware OIS**, `LEVEL_3`, ISO `50–3200`, Shutter `1/13.849s – 31,97s` |
| **Kamera Depan (ID 1)** | Samsung S5KJN1 (`4080×3072`), Autofocus, **5-Frame Smart HDR + Temporal MFNR** (`1× -2 EV` + `4× 0 EV`) + Hexagon NPU Selfie Pipeline, 4K60 |

---

## Perbandingan Profil Warna & Akselerasi Hardware

| Profil | Pipeline Utama | Hexagon NPU (7 Model Foto) | Ultra HDR Gain Map | Karakteristik |
|---|---|---|---|---|
| **iPhone (`iphone`)** | Multi-Frame RAW (CPU + Vulkan GPU) | **Aktif Penuh** (Warna + Kecerdasan) | **Aktif** (`ISO 21496-1`) | Kalibrasi referensi iPhone 16 Smart HDR, highlight padat natural, warna adaptif per objek, penghalusan kulit NPU |
| **ZEISS (`zeiss`)** | Multi-Frame RAW (CPU + Vulkan GPU) | **Aktif — Netral Warna** (`neutralColorOnly = true`) | **Aktif** (`ISO 21496-1`) | **100% warna asli vivo ZEISS CCM** (nol pergeseran warna iPhone), Natural HDR anti-halo, area gelap terbuka natural, detail optik tajam |
| **Sony (`sony_standard`, `classic_chrome`, `rich_warm`, `monochrome`)** | Multi-Frame RAW (CPU + Vulkan GPU) | **Nonaktif (0 model)** | **Nonaktif** | **100% murni CPU + Vulkan GPU** tanpa pemrosesan NPU sama sekali |

---

## Fitur Utama

### 1. Ultra Detail v3 — Hybrid CPU + GPU Vulkan Mirrorless Engine (`libultraraw.so`)
- **Adaptive Multi-Frame ZSL Dual-Exposure RAW Burst**:
  - **8 frame** di siang hari / zoom normal (`ISO < 400`, `< 10x`) untuk proses cepat & bebas ghosting.
  - **10 frame** di malam hari (`ISO >= 400`) dan **12 frame** *lucky-frame* pada telephoto jauh (`>= 10x`).
  - Pengaman *long exposure* otomatis (`≥ 4s` mengambil 1 frame RAW utuh; `1s–3,9s` mengambil 3 frame).
- **Akselerasi Hybrid CPU (6-thread NEON) + GPU Vulkan (Adreno 722)**:
  - **2× Anisotropic EWA Super-Resolution** + Dual-Exposure Linear RAW Fusion + 8-tap Anti-Ringing Lanczos2.
  - **Radial Lateral Chromatic Aberration (CA)** + **Backlit LoCA Blue/Purple Defringe** (menghilangkan tepi biru/ungu pada kabel & ranting melawan langit cerah).
  - **7-iterasi Spatially-Varying Radial Damped Richardson-Lucy** di Vulkan GPU + **Halo-Free Bilateral Natural HDR** + *Perona-Malik edge damping* (**0% halo putih & 0% efek cat air**).
- **Android 14+ Ultra HDR Gain Map (`ISO 21496-1`)**: highlight cerah menyala autentik di layar AMOLED HDR (aktif di profil **iPhone** & **ZEISS**).

### 2. Suite 10 Model Flagship Qualcomm Hexagon NPU (Parallel + On-Demand)
Dokumentasi teknis lengkap tersedia di [docs/ultra-detail-npu-features.md](docs/ultra-detail-npu-features.md).

- **Inferensi Paralel**: `Selfie Multiclass`, `SegFormer-Base`, `ConvNeXt-Base`, dan `Depth-Anything-V2` berjalan bersamaan di 4 thread paralel.
- **On-Demand Smart Gating**: `NAFNet-DeNoise` (ONNX) hanya jalan malam `ISO >= 800`; `NAFNet-DeBlur` hanya jalan zoom `>= 6x` atau shutter lambat `>= 1/30s`; `FCN-ResNet50` hanya jalan saat `ConvNeXt-Base` mendeteksi hewan; `Face Landmarker 478-pt` hanya jalan saat wajah terdeteksi; `Real-ESRGAN-x4plus` hanya jalan pada zoom `>= 4x`.
- **Semantic Auto White Balance (AWB)**: memakai masker `SegFormer-Base` (permukaan netral dinding/beton/langit-langit) untuk mengoreksi warna lampu neon/kuning campuran dengan proteksi golden-hour/sunset.
- **Portrait Bokeh 3D**: blur lensa melingkar (*24-tap Vogel disc*) bertingkat sesuai jarak 3D `Depth-Anything-V2` + proteksi tepi rambut `selfie_multiclass` + *specular bokeh orb bloom* (switch **Portrait Bokeh 3D** di Pengaturan).
- **Selfie Kamera Depan (Smart HDR + MFNR + Crystal Clarity)**:
  - **5-Frame Smart HDR + Temporal MFNR** (`1× -2 EV` + `4× 0 EV`, ISP `NOISE_REDUCTION_MODE_HIGH_QUALITY`): menyelaraskan & merata-ratakan 4 frame `0 EV` dengan *ghost-rejection* (**-6 dB lebih bersih**) + *5×5 Joint-Bilateral YCbCr denoise* (menghapus bercak warna & bintik dinding/plafon), lalu **Highlight-Only Fusion** dari frame `-2 EV` agar layar monitor/jendela di belakang tetap jelas tidak silau.
  - **NPU Selfie Polish & Foreground Crystal Clarity**: deteksi kulit wajah via `selfie_multiclass_256x256.tflite` dengan +25% *edge-preserving bilateral polish*, **Chroma Micro-Smoothing (~18%)**, **Subtle Reflector Lift (`+0.10 EV`)**, kontrol kilap zona-T, **Under-Eye Soft Shadow Lift (`+0.13 EV`)**, *Clean Black Anchor*, serta **Foreground-Only Micro-Acutance** khusus mata/bulu mata/alis/rambut/baju (tanpa menajamkan noise latar belakang).

| No | Model (`app/src/main/assets/models/`) | Sumber | Ukuran | Fungsi |
|---|---|---|---:|---|
| 1 | `real_esrgan_x4plus_float.tflite` | Qualcomm AI Hub v0.68.0 | 63.9 MB | 4× Super-Resolution (`128→512`) saat zoom `>= 4x` |
| 2 | `depth_anything_v2_float.tflite` | Qualcomm AI Hub v0.68.0 | 94.3 MB | Peta kedalaman 3D (`518×518`) & **Portrait Bokeh 3D** |
| 3 | `segformer_base_float.tflite` | Qualcomm AI Hub v0.68.0 | 14.4 MB | Segmentasi Transformer 150-kelas ADE20K + **Semantic AWB** |
| 4 | `fcn_resnet50_float.tflite`* | Qualcomm AI Hub v0.68.0 | 125.6 MB | Segmentasi hewan PASCAL VOC (`520×520`, on-demand) |
| 5 | `convnext_base_float.tflite`* | Qualcomm AI Hub v0.68.0 | 338.0 MB | Klasifikasi 1000-kelas ImageNet (food, flower, sunset, night, animal scan) |
| 6 | `selfie_multiclass_256x256.tflite` | Google MediaPipe | 16.0 MB | Segmentasi 6 kelas wajah/kulit/rambut + *backlight fill* & *skin polish* |
| 7 | `face_landmark_with_attention.tflite` | Google MediaPipe | 2.4 MB | 478 titik wajah (*catchlight* mata/iris & *under-eye soft lift*) |
| 8 | `nafnet_deblur_w8a8.tflite` | Qualcomm AI Hub v0.68.0 | 69.3 MB | AI Anti-Blur / Motion Deblur INT8 (`360×640`, on-demand zoom `>= 6x` / shutter `>= 1/30s`) |
| 9 | `nafnet_denoise/*.onnx`* | Qualcomm AI Hub v0.68.0 | 444 MB | AI Night Denoise ONNX `w8a16` (on-demand malam `ISO >= 800`) |
| 10 | `yolox_w8a8.tflite` | Qualcomm AI Hub v0.68.0 | 9.0 MB | Deteksi 80 kelas COCO INT8 untuk **Video AI Object-Tracking AF** |

> \* File >100 MB (`convnext_base_float.tflite`, `fcn_resnet50_float.tflite`, `nafnet_denoise/`) dikecualikan dari Git via `.gitignore` dan dapat diunduh langsung dari repositori publik Qualcomm AI Hub (`v0.68.0`).

### 3. Video 2K/4K 60fps Anti-Frame-Drop, Audio 256 kbps & Cinematic Face-Chasing AF
- **Bitrate Video Otomatis Ultra-Mulus**: **60 Mbps** (1080p 60fps), **100 Mbps** (2K 60fps), **120 Mbps** (4K 60fps) + dukungan **HEVC 10-bit HLG10/HDR10**.
- **Audio Video Studio**: default **AAC Stereo 48 kHz 256 kbps** (`CAMCORDER` dual-mic DSP).
- **Anti-Frame-Drop Hardware**: vendor tag Qualcomm `StreamBasedFPSTable` + mode ISP `FAST` pada `>= 50fps` + kombinasi **Hardware OIS + Android 13+ Preview/EIS Stabilization**.
- **Cinematic Face-Chasing + YOLOX Object-Tracking AF (0 Frame Drop)**:
  - Prioritas 1: mengikuti wajah bergerak secara kontinu pada **30–60 fps** dengan *rack focus* sinematik (cukup tap wajah/objek lain untuk memindahkan fokus).
  - Prioritas 2: saat wajah menoleh atau memotret hewan/kendaraan, `yolox_w8a8.tflite` di stream preview terpisah (`~5.5 Hz`) menahan fokus di zona kepala/objek tanpa menyentuh jalur rekam 2K/4K 60fps.
- **Pemilih Langsung Resolusi & FPS**: tap badge resolusi/FPS di atas (`4K · 60` / `2K · 60`) langsung membuka panel chip **RESOLUTION (`720p · 1080p · 2K · 4K`)** & **FPS (`Auto · 24 · 30 · 60`)** tepat di bawahnya.

### 4. Kontrol Pro, Tap-to-Focus & OMT Streaming
- **Kontrol Pro**: Manual ISO (`50–3200`), Shutter (`1/2000s – 32s`), & Manual Focus.
- **Tap-to-Focus + Switch Face Detection**: ketuk layar menangguhkan sementara prioritas wajah agar fokus mengunci titik ketukan; switch **Face Detection** bergaya iOS di Pengaturan; perbaikan sentuhan pil zoom agar tidak memicu fokus.
- **OMT Streaming**: streaming real-time ke vMix / OBS / OMT Viewer via WiFi + mDNS.

---

## Build & Pengujian

### Prasyarat
- **JDK 17**
- Android SDK (API 36) & **Android NDK r28 (`28.0.13004108`)**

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
| `libultraraw.so` | Hybrid CPU + Vulkan 1.1 Compute RAW Super-Resolution, Natural HDR, Radial RL, LoCA Defringe & NPU Post-Processing | GPLv3 |
| `libomt.so` | Open Media Transport (OMT) protocol implementation | MIT |
| `libvmx.so` | VMX low-latency video codec | MIT |
| `libomtbridge.so` | JNI bridge antara Open Camera dan OMT/VMX | GPLv3 |

---

## Dokumentasi & Lisensi

- Dokumentasi fitur Ultra Detail & 8 Model Hexagon NPU: [docs/ultra-detail-npu-features.md](docs/ultra-detail-npu-features.md)
- Catatan teknis Vivo V70 & OriginOS 6: [docs/vivo-v70-originos6-notes.md](docs/vivo-v70-originos6-notes.md)
- Dilisensikan di bawah **GNU General Public License v3.0** ([gpl-3.0.txt](gpl-3.0.txt)).
