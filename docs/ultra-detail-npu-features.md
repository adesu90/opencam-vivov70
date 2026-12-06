# Dokumentasi Fitur Ultra Detail, Natural HDR & Suite 7 Model Hexagon NPU

Dokumen ini menjelaskan arsitektur, profil warna, pipeline komputasi foto (CPU + Vulkan GPU + Qualcomm Hexagon NPU), serta seluruh model AI on-device yang diterapkan pada **OpenCamera OMT (Vivo V70 / Snapdragon 7 Gen 4)**.

---

## 1. Perbandingan Profil Warna & Akselerasi Hardware

Setiap profil memiliki karakteristik pemrosesan dan penggunaan hardware yang berbeda sesuai tujuan fotografinya:

| Profil | Pipeline Utama | Hexagon NPU (7 Model) | Ultra HDR Gain Map | Karakteristik Warna & Tone |
|---|---|---|---|---|
| **iPhone (`iphone`)** | Multi-Frame RAW (CPU + Vulkan GPU Adreno 722) | **Aktif Penuh** (Warna + Kecerdasan) | **Aktif** (`ISO 21496-1`) | Kalibrasi referensi iPhone 16: Natural Smart HDR, highlight padat natural, kulit halus, warna adaptif per objek |
| **ZEISS (`zeiss`)** | Multi-Frame RAW (CPU + Vulkan GPU Adreno 722) | **Aktif — Netral Warna** (`neutralColorOnly = true`) | **Aktif** (`ISO 21496-1`) | **100% warna asli vivo ZEISS CCM** (nol pergeseran warna/saturasi ala iPhone), Natural HDR, area gelap lebih terbuka natural, detail optik tajam |
| **Sony (`sony_standard`, `a6000_vivid`, dll.)** | Multi-Frame RAW (CPU + Vulkan GPU Adreno 722) | **Nonaktif (0 model)** | **Nonaktif** | **100% murni CPU + Vulkan GPU** tanpa pemrosesan NPU sama sekali |
| **Manual ISO/Shutter/EV** | Multi-Frame RAW (CPU + Vulkan GPU) | **Dilewati** | Mengikuti eksposur manual | Kecerahan dikunci 1:1 terhadap live preview |

---

## 2. Pipeline Ultra Detail Multi-Frame & Natural HDR (C++ / Vulkan)

Diimplementasikan pada `app/src/main/cpp/ultraraw/ultra_raw_jni.cpp` dan `app/src/main/cpp/ultraraw/ultra_raw_tone.cpp`:

- **Multi-Frame RAW Burst & Hybrid GPU Compute**:
  - Menangkap 12 frame ZSL RAW, melakukan seleksi frame terbaik, alignment sub-piksel, merge 2× super-resolution, koreksi aberasi kromatik (CA), Richardson-Lucy deconvolution di **Vulkan GPU (Adreno 722)**, dan tone mapping HDR.
- **Halo-Free Natural HDR (iPhone & ZEISS)**:
  - Menggunakan *bilateral edge-preserving regional shadow lift* (`useRegionalHdrShadow`) yang membuka bayangan/area gelap secara natural tanpa menimbulkan efek halo putih di tepi objek berkontras tinggi (seperti tepi bangunan, pintu, kasur, atau pucuk daun melawan langit terang).
  - *Perona-Malik edge damping* pada kontras lokal (`lc`) dan detail mikro (`gd`) mencegah oversharpening dan efek "cat air" (*watercolor*).
- **Backlit LoCA Blue/Purple Fringing Removal**:
  - Defringe otomatis untuk tepian gelap berkontras tinggi terhadap langit terang (seperti kabel listrik dan ranting pohon) untuk menghilangkan halo biru/ungu (*longitudinal chromatic aberration*) pada semua profil non-monokrom.
- **Detail Optik Tajam & Organik**:
  - `fineTextureStrength` (`0.17` iPhone / `0.18` ZEISS) tanpa *coarse blob clarity*, menghasilkan tekstur halus (daun, dinding, kain, paving) yang tajam namun tetap organik.

---

## 3. Suite 7 Model Flagship Qualcomm Hexagon NPU

Seluruh model disimpan di `app/src/main/assets/models/` (tanpa kompresi agar di-`mmap` langsung tanpa membebani heap Java) dan dieksekusi melalui **LiteRT / TensorFlow Lite + NNAPI Delegate (`NNAPI_NPU`)** dengan fallback otomatis ke `XNNPACK_CPU`.

Total ukuran 7 model: **~655 MB** (presisi `FLOAT32` kualitas tertinggi dari **Qualcomm AI Hub v0.68.0** & **Google MediaPipe**).

| No | File Model | Sumber | Ukuran | Input → Output | Fungsi di **iPhone** | Fungsi di **ZEISS** (`neutralColorOnly = true`) |
|---|---|---|---:|---|---|---|
| 1 | `real_esrgan_x4plus_float.tflite` | Qualcomm AI Hub (`Real-ESRGAN-x4plus`) | 63.9 MB | `[1, 128, 128, 3]` → `[1, 512, 512, 3]` | Super-Resolution 4× (*tiled*, 23-block RRDBNet) otomatis saat zoom `>= 4x`, dicampur 45% NPU + 55% Lanczos-3 optik | **Sama** — pemulihan detail optik zoom jauh `>= 4x` |
| 2 | `depth_anything_v2_float.tflite` | Qualcomm AI Hub (`Depth-Anything-V2`) | 94.3 MB | `[1, 518, 518, 3]` → `[1, 518, 518, 1]` | Peta kedalaman 3D (*monocular depth*) presisi tinggi untuk separasi dimensi subjek depan vs latar | **Sama** — separasi dimensi & kontras mikro subjek depan (murni luminans) |
| 3 | `segformer_base_float.tflite` | Qualcomm AI Hub (`Segformer-Base`) | 14.4 MB | `[1, 512, 512, 3]` → `[1, 128, 128, 150]` | Segmentasi Transformer 150 kelas ADE20K (langit, pohon/daun/rumput, air/laut/sungai, gunung/tanah, bangunan) + *joint-bilateral edge refinement* | **Luminans/HDR saja**: *highlight roll-off* langit & *haze anchor* gunung (warna asli ZEISS 100% dipertahankan) |
| 4 | `fcn_resnet50_float.tflite` | Qualcomm AI Hub (`FCN-ResNet50`) | 125.6 MB | `[1, 520, 520, 3]` → `[1, 520, 520]` (`UINT8`) | Segmentasi hewan/peliharaan PASCAL VOC (burung, kucing, anjing, sapi, kuda, domba): detail & *shadow lift* bulu | **Luminans saja**: *shadow lift* bulu hewan gelap tanpa ubah warna |
| 5 | `convnext_base_float.tflite` | Qualcomm AI Hub (`ConvNeXt-Base`) | 338.0 MB | `[1, 224, 224, 3]` → `[1, 1000]` | Klasifikasi 1000 kelas ImageNet untuk deteksi adegan makanan, bunga, sunset/golden hour, dan malam | **Malam saja**: deteksi adegan malam (*night black anchor*), melewati perubahan warna makanan/bunga/sunset |
| 6 | `selfie_multiclass_256x256.tflite` | Google MediaPipe | 16.0 MB | `[1, 256, 256, 3]` → 6 kelas | Segmentasi 6 kelas (latar, rambut, kulit tubuh, kulit wajah, pakaian, aksesori): *backlight fill* wajah (`<= +0.28 EV`, feather lebar), proteksi warna kulit & *skin polish* halus | *Backlight fill* wajah natural & proteksi warna kulit alami (tanpa efek stiker/tempelan) |
| 7 | `face_landmark_with_attention.tflite` | Google MediaPipe | 2.4 MB | `[1, 192, 192, 3]` → 478 titik wajah | *Catchlight* & ketajaman mata/iris + penyesuaian tone bibir/gigi | **Mata/iris saja**: *catchlight* & ketajaman mata tanpa ubah warna bibir/gigi |

### Catatan Normalisasi Tensor
- Seluruh 5 model **Qualcomm AI Hub** (`Real-ESRGAN-x4plus`, `Depth-Anything-V2`, `Segformer-Base`, `FCN-ResNet50`, `ConvNeXt-Base`) menggunakan konvensi I/O resmi `qai-hub-models`: **RGB `FLOAT32` dalam rentang `[0.0, 1.0]`** (normalisasi ImageNet sudah tertanam di dalam graf model).
- Semua masker segmentasi diperhalus dengan **Joint-Bilateral Filter** berbasis panduan luminans foto asli di C++ (`ultra_raw_jni.cpp`), sehingga tepi masker menempel akurat ke ranting pohon, rambut, dan tepi bangunan tanpa halo.

---

## 4. Android 14+ Ultra HDR Gain Map (`ISO 21496-1`)

Diimplementasikan pada `NpuIphoneIntelligence.attachUltraHdrGainMap()` dan `UltraRawProcessor.buildUltraHdrGainMap()`:

- Menghasilkan `android.graphics.Gainmap` (API 34+) dengan `ratioMax = 1.85f` (`+0.88 EV`) yang tertanam langsung di dalam JPEG hasil akhir.
- Membuat highlight cerah (pantulan matahari, awan, lampu kota) menyala autentik di layar AMOLED HDR, sementara midtone dan wajah tetap di referensi `1.0x SDR`.
- Aktif untuk profil **iPhone** dan **ZEISS**.

---

## 5. Pipeline Kamera Depan (Selfie)

Sensor kamera depan Vivo V70 mengemas `RAW_SENSOR` dalam format MIPI RAW10 di dalam buffer RAW16, sehingga Ultra Detail RAW burst tetap khusus kamera belakang (`FACING_BACK`). Untuk kamera depan:

- **Profil iPhone**: menggunakan ISP JPEG cepat + `nativeApplyIphoneJpegLook` (Smart HDR & skin tone iPhone) + seluruh suite NPU + Ultra HDR Gain Map.
- **Profil ZEISS**: melewati `nativeApplyIphoneJpegLook` (warna asli ZEISS terjaga) dan langsung menjalankan suite NPU mode netral warna + Ultra HDR Gain Map.
- **Profil Sony**: menggunakan ISP JPEG standar tanpa NPU.

---

## 6. Perbaikan Tap-to-Focus & Toggle Face Detection

- **Tap-to-Focus saat Face Detection ON**: ketika pengguna mengetuk layar untuk fokus manual, kamera secara otomatis menangguhkan sementara `CONTROL_SCENE_MODE_FACE_PRIORITY` dan `STATISTICS_FACE_DETECT_MODE` agar fokus benar-benar mengunci titik ketukan (tidak tertarik kembali ke wajah), lalu aktif kembali saat fokus di-reset (`clearFocusAreas()`).
- **UI Pengaturan**: tersedia switch **Face Detection** bergaya iOS di `IosSettingsUI.java`.

---

## 7. Peta File Sumber Utama

| Komponen | Lokasi File |
|---|---|
| Tone Mapping, Natural HDR, Anti-Halo & Defringe | `app/src/main/cpp/ultraraw/ultra_raw_tone.cpp` |
| JNI Bridge, Profile Config & NPU Refinement (C++) | `app/src/main/cpp/ultraraw/ultra_raw_jni.cpp` |
| Java Native Wrapper | `app/src/main/java/net/sourceforge/opencamera/ultraraw/UltraRawProcessor.java` |
| NPU Person/Face/Skin Masker | `app/src/main/java/net/sourceforge/opencamera/ultraraw/NpuSemanticMasker.java` |
| NPU Scene Masker (SegFormer ADE20K + FCN-ResNet50 VOC) | `app/src/main/java/net/sourceforge/opencamera/ultraraw/NpuSceneMasker.java` |
| NPU Intelligence Suite (ConvNeXt, Face 478-pt, Depth-Anything-V2, Real-ESRGAN-x4plus, Ultra HDR) | `app/src/main/java/net/sourceforge/opencamera/ultraraw/NpuIphoneIntelligence.java` |
| Orkestrasi Simpan Foto & Gating Profil | `app/src/main/java/net/sourceforge/opencamera/ImageSaver.java` |
| UI Pengaturan Face Detection | `app/src/main/java/net/sourceforge/opencamera/ui/IosSettingsUI.java` |
| Aset 7 Model TFLite | `app/src/main/assets/models/*.tflite` |

---

## 8. Cara Build & Verifikasi di Perangkat

### Build APK (JDK 17)
```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew :app:assembleDebug \
  -Porg.gradle.java.installations.auto-detect=false \
  -Porg.gradle.java.installations.paths=/opt/homebrew/opt/openjdk@17
```
Output APK: `app/build/outputs/apk/debug/OpenCameraOMT-debug.apk`

### Install & Cek Logcat Hexagon NPU
```bash
adb install -r app/build/outputs/apk/debug/OpenCameraOMT-debug.apk
adb logcat -d | grep -E "ULTRA_RAW|NPU_|NpuScene|NpuIphone"
```
Log sukses pada profil iPhone/ZEISS akan menampilkan `delegate=NNAPI_NPU`, `CONVNEXT_BASE_SCENE ready on NNAPI_NPU`, `DEPTH_ANYTHING_V2 ready on NNAPI_NPU`, `uhdr=true`, dan `ULTRA_RAW_SAVED`. Pada profil Sony, hanya `ULTRA_RAW_TIMING v3-GPU` dan `ULTRA_RAW_SAVED` yang muncul (tanpa log `NPU_*`).

> **Catatan GitHub**: File `convnext_base_float.tflite` (338 MB) dan `fcn_resnet50_float.tflite` (125.6 MB) melebihi batas 100 MB per file di GitHub reguler. Gunakan **Git LFS** atau kecualikan `app/src/main/assets/models/*.tflite` dari commit biasa saat push ke remote.
