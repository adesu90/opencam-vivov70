# Dokumentasi Fitur Ultra Detail, Profil Vivid & AI On-Device (Vivo V70)

Dokumen ini menjelaskan arsitektur, profil warna, pipeline komputasi foto (CPU + Vulkan GPU + AI On-Device via LiteRT & Qualcomm QNN HTP), serta model AI aktif pada **OpenCamera OMT (Vivo V70 / Snapdragon 7 Gen 4)**.

---

## 1. Perbandingan Profil Warna & Akselerasi Hardware

| Profil | Pipeline Utama | AI On-Device (Kamera Belakang) | Ultra HDR Gain Map | Karakteristik Warna & Tone |
|---|---|---|---|---|
| **Vivid (`vivid`)** | Multi-Frame RAW (CPU + Vulkan GPU Adreno 722) | **Aktif — Netral Warna** (`neutralColorOnly = true`) + **YOLOX Subject-Tracking AF** di preview Foto | **Nonaktif** | **100% warna & langit identik Sony Standard** (`lum >= 0.28` nol perubahan) + *Shadow-Only Region Lift* (`+0.65 EV`) & *Shadow-Only Luma+Chroma Denoise* di Linear RAW + AI *dark-subject lift* (`<= +0.30 EV`), mata, Portrait Bokeh 3D, & zoom `>= 4x`. Kamera depan menjalankan pipeline selfie iPhone utuh |
| **ZEISS (`zeiss`)** | Multi-Frame RAW (CPU + Vulkan GPU Adreno 722) | **Aktif — Netral Warna** (`neutralColorOnly = true`) | **Aktif** (`ISO 21496-1`, nonaktif di Portrait) | **100% warna asli vivo ZEISS CCM**, Natural HDR anti-halo, area gelap terbuka natural, detail optik tajam |
| **Sony (`sony_standard`, `classic_chrome`, `rich_warm`, `monochrome`)** | Multi-Frame RAW (CPU + Vulkan GPU Adreno 722) | **Nonaktif (0 model)** | **Nonaktif** | **100% murni CPU + Vulkan GPU** tanpa pemrosesan AI sama sekali |
| **Manual ISO/Shutter/EV** | Multi-Frame RAW (CPU + Vulkan GPU) | **Dilewati** | Mengikuti eksposur manual | Kecerahan dikunci 1:1 terhadap live preview |

---

## 2. Pipeline Ultra Detail Multi-Frame & Shadow-Only Vivid (C++ / Vulkan)

Diimplementasikan pada `app/src/main/cpp/ultraraw/ultra_raw_merge.cpp`, `ultra_raw_jni.cpp`, dan `ultra_raw_tone.cpp`:

- **Vulkan GPU Merge (~10 dtk total per foto)**:
  - Menangkap 8–12 frame ZSL RAW, alignment sub-piksel, dan merge 2× Anisotropic EWA Super-Resolution di **Vulkan GPU (Adreno 722)** (`shaders/sr2x_ewa.comp`) dengan *single-channel clipping takeover*.
- **Vivid Shadow-Only Lift & Denoise (16-bit Linear RAW)**:
  - **Shadow-Only Luma-Guided Chroma Denoise** (`Step 2.6`, grid 1/4 joint-bilateral) & **Shadow-Only 5×5 Edge-Preserving Bilateral Luma Denoise** (`Step 2.7`, LUT 256-entri) dijalankan **sebelum** shadow lift dan dibatasi ketat pada `lum < 0.28`.
  - **Region-Based Extra Shadow Lift (`+0.65 EV`)** dengan *grey-closing guard* (`regionLumHalf`) menjaga kabel/ranting tipis terhadap langit tetap gelap tajam, sementara piksel terang & langit (`lum >= 0.28`) menerima **tepat `0.0 EV`** (100% identik Sony Standard).
- **Mode Portrait (Depan & Belakang) — HDR Dinonaktifkan Total**:
  - Ultra HDR Gain Map (`has_gain_map = 0`), Camera2 `JPEG_R`, Natural HDR, dual-exposure `-EV` RAW, dan fusi `-2 EV` depan dinonaktifkan saat mode Portrait aktif agar latar belakang tidak menyilaukan.
- **Backlit LoCA Defringe & Radial RL Deconvolution**:
  - Defringe otomatis tepian gelap terhadap langit cerah + 7-iterasi Radial Damped Richardson-Lucy di Vulkan GPU.

---

## 3. Model AI On-Device Aktif (`app/src/main/assets/models/`)

Model scene yang tidak memberi dampak visual nyata (`SegFormer-Base`, `ConvNeXt-Base`, `FCN-ResNet50`) telah dihapus dari pipeline demi kecepatan (~10 detik per foto).

| No | File Model | Sumber | Ukuran | Input → Output | Status & Fungsi |
|---|---|---|---:|---|---|
| 1 | `selfie_multiclass_256x256.tflite` | Google MediaPipe | 16.0 MB | `[1, 256, 256, 3]` → 6 kelas | **Aktif** — *dark-subject / backlit lift* netral-warna (`<= +0.30 EV` di `Vivid` belakang, 0% geser warna/langit), *skin polish* selfie depan, dan guard tepi rambut Portrait Bokeh 3D |
| 2 | `face_landmark_with_attention.tflite` | Google MediaPipe | 2.4 MB | `[1, 192, 192, 3]` → 478 titik | **Aktif (on-demand saat wajah terdeteksi)** — *catchlight* mata & *under-eye soft lift* netral-warna |
| 3 | `depth_anything_v2_float.tflite` | Qualcomm AI Hub v0.68.0 | 94.3 MB | `[1, 518, 518, 3]` → `[1, 518, 518, 1]` | **Aktif (Portrait only)** — peta kedalaman 3D untuk **Portrait Bokeh 3D** |
| 4 | `real_esrgan_x4plus_float.tflite` | Qualcomm AI Hub v0.68.0 | 63.9 MB | `[1, 128, 128, 3]` → `[1, 512, 512, 3]` | **Aktif (zoom `>= 4x`)** — 4× Super-Resolution optik jarak jauh |
| 5 | `yolox_w8a8.tflite` | Qualcomm AI Hub v0.68.0 | 9.0 MB | `[1, 640, 640, 3]` → 80 kelas COCO | **Aktif** — **Video Object-Tracking AF** (~5,5 Hz) & **Vivid Photo Subject-Tracking AF** (~3,8 Hz, otomatis jeda saat *Tap-to-Focus* / *Manual Focus*) |
| 6 | `nafnet_denoise/*.onnx`* | Qualcomm AI Hub v0.68.0 | 444 MB | ONNX Runtime **QNN HTP 1.29.0** | **Siap QNN HTP (`DENOISE_ENABLED = false`)** — berjalan asli di Hexagon HTP (`53 ms/tile`, `libcdsprpc.so` + `ADSP_LIBRARY_PATH` + cache graf HTP), dinonaktifkan sementara demi budget waktu ~10 dtk |
| 7 | `nafnet_deblur_w8a8.tflite` | Qualcomm AI Hub v0.68.0 | 69.3 MB | `[1, 360, 640, 3]` | **Nonaktif** — fallback CPU terlalu lambat (~38 dtk) |

---

## 4. Pipeline Kamera Depan (Selfie)

Sensor kamera depan Vivo V70 mengemas `RAW_SENSOR` dalam MIPI RAW10 sehingga Ultra Detail RAW burst khusus kamera belakang (`FACING_BACK`). Untuk kamera depan:

- **Profil `Vivid` (eks-iPhone depan — utuh)**:
  - **5-Frame Smart HDR + Temporal MFNR**: frame utama diekspos `+0.6 EV` di sensor + frame `-2 EV` penyelamat highlight layar/jendela (pada mode Portrait seluruh 5 frame `0 EV` murni MFNR tanpa HDR).
  - *Tight ghost-rejection* MFNR + denoise chroma 1/4-res + *detail-aware unsharp* + fusi highlight per-region + `nativeApplyIphoneJpegLook` + `selfie_multiclass` & `face_landmark` + *strip* Gain Map lama dari HAL (SDR bersih di Galeri).
- **Profil `ZEISS`**: melewati `nativeApplyIphoneJpegLook` dan menjalankan suite selfie mode netral-warna.
- **Profil `Sony`**: menggunakan ISP JPEG standar tanpa AI.

---

## 5. Peta File Sumber Utama

| Komponen | Lokasi File |
|---|---|
| Vulkan GPU Merge & Shaders | `app/src/main/cpp/ultraraw/ultra_raw_merge.cpp`, `shaders/sr2x_ewa.comp` |
| Tone Mapping, Vivid Shadow-Only Lift & Denoise | `app/src/main/cpp/ultraraw/ultra_raw_tone.cpp` |
| JNI Bridge, Profile Config & AI Refinement (C++) | `app/src/main/cpp/ultraraw/ultra_raw_jni.cpp` |
| Java Native Wrapper | `app/src/main/java/net/sourceforge/opencamera/ultraraw/UltraRawProcessor.java` |
| Person/Face/Skin Masker | `app/src/main/java/net/sourceforge/opencamera/ultraraw/NpuSemanticMasker.java` |
| Face 478-pt, Depth-Anything-V2, Real-ESRGAN, Ultra HDR | `app/src/main/java/net/sourceforge/opencamera/ultraraw/NpuIphoneIntelligence.java` |
| Qualcomm QNN HTP Restoration Engine & Benchmark | `app/src/main/java/net/sourceforge/opencamera/ultraraw/NpuRestorationEngine.java`, `NpuBenchmark.java` |
| YOLOX Subject-Tracking AF (Video & Vivid Photo) | `app/src/main/java/net/sourceforge/opencamera/ultraraw/NpuVideoObjectTracker.java`, `preview/Preview.java` |
| Orkestrasi Simpan Foto & Gating Profil | `app/src/main/java/net/sourceforge/opencamera/ImageSaver.java` |

---

## 6. Cara Build & Verifikasi di Perangkat

### Build APK (JDK 17)
```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew :app:assembleDebug \
  -Porg.gradle.java.installations.auto-detect=false \
  -Porg.gradle.java.installations.paths=/opt/homebrew/opt/openjdk@17
```
Output APK: `app/build/outputs/apk/debug/OpenCameraOMT-debug.apk`

### Install & Cek Logcat
```bash
adb install -r app/build/outputs/apk/debug/OpenCameraOMT-debug.apk
adb logcat -d | grep -E "ULTRA_RAW|NPU_|FRONT_SMART_HDR|NpuVideoTrack"
```
> **Catatan GitHub**: Folder `app/src/main/assets/models/nafnet_denoise/` (>100 MB) dikecualikan via `.gitignore`.
