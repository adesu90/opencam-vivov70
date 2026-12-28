# Dokumentasi Fitur Ultra Detail, Profil Vivid & AI On-Device (Vivo V70)

Dokumen ini menjelaskan arsitektur, profil warna, pipeline komputasi foto (CPU + Vulkan GPU + AI On-Device via LiteRT & Qualcomm QNN HTP), serta model AI aktif pada **OpenCamera OMT (Vivo V70 / Snapdragon 7 Gen 4)**.

---

## 1. Perbandingan Profil Warna & Akselerasi Hardware

| Profil | Pipeline Utama | AI On-Device (Kamera Belakang) | Ultra HDR Gain Map | Karakteristik Warna & Tone |
|---|---|---|---|---|
| **Vivid (`vivid`)** | Multi-Frame RAW (CPU + Vulkan GPU Adreno 722) | **Aktif — Netral Warna** (`neutralColorOnly = true`) + **YOLOX Subject-Tracking AF** di preview Foto | **Nonaktif** | Render dasar identik Sony Standard + *Shadow-Only Region Lift* (`+0.65 EV`) & *Shadow-Only Luma+Chroma Denoise* di Linear RAW, lalu **Vivid look** (`ultra_raw_vivid.cpp`): warna hasil kalibrasi Galeri vivo + tone lokal yang menjaga gradasi highlight dan membuka area gelap luas + AI *dark-subject lift* (`<= +0.30 EV`), mata, Portrait Bokeh 3D, & zoom `>= 4x`. Kamera depan menjalankan pipeline selfie iPhone utuh |
| **ZEISS (`zeiss`)** | Multi-Frame RAW (CPU + Vulkan GPU Adreno 722) | **Aktif — Netral Warna** (`neutralColorOnly = true`) | **Aktif** (`ISO 21496-1`, nonaktif di Portrait) | **100% warna asli vivo ZEISS CCM**, Natural HDR anti-halo, area gelap terbuka natural, detail optik tajam |
| **Sony (`sony_standard`, `classic_chrome`, `rich_warm`, `monochrome`)** | Multi-Frame RAW (CPU + Vulkan GPU Adreno 722) | **Nonaktif (0 model)** | **Nonaktif** | **100% murni CPU + Vulkan GPU** tanpa pemrosesan AI sama sekali |
| **Manual ISO/Shutter/EV** | Multi-Frame RAW (CPU + Vulkan GPU) | **Dilewati** | Mengikuti eksposur manual | Kecerahan dikunci 1:1 terhadap live preview |

---

## 2. Pipeline Ultra Detail Multi-Frame & Shadow-Only Vivid (C++ / Vulkan)

Diimplementasikan pada `app/src/main/cpp/ultraraw/ultra_raw_merge.cpp`, `ultra_raw_jni.cpp`, dan `ultra_raw_tone.cpp`:

- **Vulkan GPU Compute Penuh (~6–7 dtk total per foto, anti-panas)**:
  - Menangkap 8–12 frame ZSL RAW, alignment sub-piksel, dan menjalankan **seluruh tahap berat di Vulkan GPU (Adreno 722)**: 2× Anisotropic EWA Super-Resolution (`shaders/sr2x_ewa.comp`), Radial Damped RL (`shaders/rl_deconv.comp`), Vivid Tone-Map + Shadow Lift (`shaders/tone_map.comp`), serta 2-skala Shadow Denoise (`shaders/shadow_denoise_coarse.comp` + `shaders/shadow_denoise.comp`).
  - Worker thread dibatasi ke 4 core (`THREAD_PRIORITY_DEFAULT`) dan kualitas JPEG `96` untuk efisiensi termal & kecepatan simpan.
- **Vivid Shadow-Only Lift & 2-Scale High-ISO Denoise (Vulkan GPU Linear RAW)**:
  - **Coarse 1/2-Res 7×7 High-ISO Shadow Denoise** (`Step 2.65`, `shadow_denoise_coarse.comp`), **1/4-Grid Luma-Guided Chroma Denoise** (`Step 2.6`), dan **5×5 Edge-Preserving Bilateral Luma Denoise** (`Step 2.7`, `shadow_denoise.comp`) dijalankan **sebelum** shadow lift dan dibatasi ketat pada `lum < 0.28`.
  - **Region-Based Extra Shadow Lift (`+0.65 EV`)** di `tone_map.comp` dengan *grey-closing guard* (`regionLumHalf`) menjaga kabel/ranting tipis terhadap langit tetap gelap tajam, sementara piksel terang & langit (`lum >= 0.28`) menerima **tepat `0.0 EV`** (100% identik Sony Standard).
- **Mode Gelap Otomatis** (`DarkSceneExposure.java`, `CameraController2.java`):
  - Pemicu: kamera belakang, foto, flash mati, tanpa ISO manual / kompensasi EV, preview `ISO >= 3200` **dan** `postRawSensitivityBoost >= 200`. ISO saja tidak cukup: jemuran berlampu bisa `ISO 3080` padahal pencahayaannya sudah benar.
  - Bukaan dasar hingga `125 ms`, dibatasi goyangan tangan (`MAX_ROTATION_RAD`) × zoom. Giroskop disampel 200 Hz, karena `SENSOR_DELAY_FASTEST` ditolak Android 12+ tanpa izin `HIGH_SAMPLING_RATE_SENSORS`.
  - *Merge* memakai black level yang diturunkan 20 ADU (`kDarkPedestalAdu`), lalu `removeDarkPedestal` mengembalikannya. Noise di bawah hitam dirata-rata, bukan dipotong, sehingga bayangan tidak menjadi ungu.
  - Kurva bayangan (`kToneOpenDark`) dan pengurangan bintik halus (`DARK_FINE_KEEP`) sendiri; campuran NAFNet tetap 70%.
- **Mode Redup (kamera belakang, tanpa ISO/EV/flash manual)**: aktif bila ISO preview `>= 1000` dan median luma preview `<= 75` (`DarkSceneExposure.isDim`), dan bukan mode gelap. Tempat terang tidak melewati jalur ini.
  - **Bukaan lebih lama**: sampai `2x` (mis. `0.03 -> 0.06 s`) dengan ISO turun setara (tidak di bawah 700), dibatasi goyangan giroskop.
  - **Tunggu fokus** (`STATE_WAITING_DIM_FOCUS`, juga untuk mode gelap): bila AF masih memindai saat tombol ditekan, bidikan ditahan paling lama 1 detik lagi. Bila fokus sudah terkunci, tidak ada jeda.
  - **Penyelarasan tahan bintik** (`robustMotion`, flag `0x800`): gerak tangan dihitung dari petak yang benar-benar berstruktur; petak polos mengikuti tetangganya. Pada data yang digelapkan 10x hasilnya masih sering meleset, jadi mode gelap tetap memakai cara lama.
  - **Pembatas luberan warna** (`colourBleed` di `ultra_raw_denoise.cpp`): NAFNet boleh membersihkan bintik, tetapi rata-rata warna satu bidang hanya boleh bergeser `<= 6` tingkat. Tanpa ini, kuning masuk ke pita toska.
  - **Tuning `LONGER_EXPOSURE`**: detail halus dipertahankan lebih banyak karena data masuknya lebih bersih.
- **Koreksi Cahaya Campuran** (`ultra_raw_lamp.cpp`, `Vivid` belakang, bukan mode gelap): bila sebagian adegan disinari lampu hangat dan sebagian layar, keseimbangan putih digeser di RGB sensor hasil gabungan. Kekuatan `0` (bit-identik) untuk cahaya tunggal.
- **Siang hari di luar ruangan** (`ultra_raw_daylight.cpp`): langit, awan, dan bayangan diseimbangkan di cahaya linear sebelum tone-map. Kekuatannya mengikuti cahaya adegan yang terukur (`daylight`); ruangan dengan pintu terbuka memakai `doorway`. Ruangan biasa bernilai `0`, jadi tidak ikut berubah.
  - **Awan terlalu terang**: hijau sensor mentok lebih dulu sehingga awan menjadi ungu; hijau dikembalikan ke tengah merah dan biru.
  - **Kulit dan kayu**: kulit (masker `selfie_multiclass`, hanya bila `>= 3%` foto) sedikit lebih merah dan lebih ringan; kayu di tempat teduh digeser ke jingga kemerahan, pada kecerahan yang sama.
- **Pembersih bintik NAFNet** (`Vivid` belakang, ISO `>= 250`): dijalankan pada ukuran `1/4.2` (12 petak untuk 12MP). Perhitungan sebelum dan sesudah jaringan ada di kode asli (`ultra_raw_denoise.cpp`); Java hanya memotong petak. Masker kulit dihitung bersamaan dengan langkah ini.
- **Waktu dari tombol sampai tersimpan** (V70, 28 Des 2026, satu foto per kondisi): luar ruangan `5.3 s`, ruangan redup `5.9 s` (ISO 445) dan `7.1 s` (ISO 643). Bila aplikasi ditinggalkan saat memproses, vivo memindahkannya ke inti prosesor 0-4 walaupun layanan latar depan aktif: `8.1 s`.
- **Pencatat waktu** (hanya bila berkas `debug_time` ada di folder `files` aplikasi): lama tiap tahap ditulis ke `times.txt`.
- **Rekaman uji** (hanya bila berkas `debug_rear` ada di folder `files` aplikasi): menyimpan semua bidikan RAW, masukan penggabungan, status fokus, dan hasil tiap tahap; `~350 MB` per foto, jadi matikan setelah selesai.
- **Setelan Malam Redup di Vivid look** (`ultra_raw_vivid.cpp`, bukan untuk mode gelap):
  - Menyala menurut median luma adegan sebelum Vivid: penuh pada `<= 66`, mati pada `>= 82` (`kNightMedianFull/None`), dan tidak dipakai bila area gelap luas sedang dibuka (`shadowOpening`). Rentang yang lebih sempit membuat hasil berubah hanya karena bingkai bergeser.
  - Kurva `kToneNight` tidak mengangkat nada tengah. Warna dipertebal dan sedikit diperdalam (`kNightColourCut`, `kNightDepth`); pada foto uji pergeseran rona median `<= 0,4°`. Warna hampir abu-abu tidak ikut dipertebal, supaya putih kebiruan tidak bertambah.
  - Pembersih kabut (`veilLevel`/`unveil`): bila 1% area tergelap berada di atas `12`, kelebihannya (maks. `12`) dikurangi dari bayangan.
  - Batas saat ini: sekitar 4–5% piksel berwarna pada foto daun sudah mentok, jadi saturasi sebaiknya tidak ditambah. Putih masih sedikit kebiruan.
- **Mode Portrait (Depan & Belakang) — HDR Dinonaktifkan Total**:
  - Ultra HDR Gain Map (`has_gain_map = 0`), Camera2 `JPEG_R`, Natural HDR, dual-exposure `-EV` RAW, dan fusi `-2 EV` depan dinonaktifkan saat mode Portrait aktif agar latar belakang tidak menyilaukan.
- **Backlit LoCA Defringe & Radial RL Deconvolution**:
  - Defringe otomatis tepian gelap terhadap langit cerah + 7-iterasi Radial Damped Richardson-Lucy di Vulkan GPU.

---

## 3. Model AI On-Device Aktif (`app/src/main/assets/models/`)

Tiga model AI berat (`YOLOX`, `Real-ESRGAN-x4plus`, dan `MiDaS-V2`) telah dimigrasi penuh dari TFLite CPU ke **Qualcomm Hexagon HTP (NPU) native** via `HexagonQnnRunner.java` + **ONNX Runtime QNN 1.29.0** (`session.disable_cpu_ep_fallback = 1`, *zero CPU fallback*) dengan **persistent HTP context binary caching** (`files/qnn_cache/*_htp_ctx.onnx`). Model `.tflite` CPU lama (`depth_anything_v2_float.tflite`, `real_esrgan_x4plus_float.tflite`, `nafnet_deblur_w8a8.tflite`) telah dihapus (ukuran APK turun dari ~1.32 GB menjadi ~790 MB).

| No | File Model | Runtime & Akselerator | Ukuran | Input → Output | Status & Performa Terverifikasi (Vivo V70) |
|---|---|---|---:|---|---|
| 1 | `yolox_qnn/` (`w8a8` ONNX) | **Hexagon HTP (`QNN_HTP`)** | 34.0 MB | `[1, 3, 640, 640]` UINT8 → 80 kelas COCO | **Aktif** — `init=243ms` (cache). **Video Object-Tracking AF** (~5,5 Hz) & **Vivid Photo Subject-Tracking AF** (~1,3 Hz, jeda otomatis saat saving / *Tap-to-Focus* / *Manual Focus*) |
| 2 | `real_esrgan_qnn/` (`w8a8` ONNX) | **Hexagon HTP (`QNN_HTP`)** | 65.0 MB | `[1, 3, 128, 128]` → `[1, 3, 512, 512]` UINT8 | **Aktif (zoom `>= 4x`)** — `init=128ms` (cache), 30 tile `576×688` + 8px overlap = **`2.05s`** (total foto 20× = **`9.24s`**), *edge-protected blend* `8–20%` anti-halusinasi huruf |
| 3 | `midas_qnn/` (`w8a8` ONNX) | **Hexagon HTP (`QNN_HTP`)** | 64.0 MB | `[1, 3, 256, 256]` → `[1, 1, 256, 256]` UINT8 | **Aktif (Portrait only)** — compile 1× `2.63s` lalu cache, inferensi **`11.5 ms`** untuk **Portrait Bokeh 3D** (`applied=true`, total foto `8.50s`) |
| 4 | `selfie_multiclass_256x256.tflite` | Google MediaPipe (LiteRT) | 16.0 MB | `[1, 256, 256, 3]` → 6 kelas | **Aktif** — *dark-subject / backlit lift* netral-warna (`<= +0.30 EV` di `Vivid` belakang, 0% geser warna/langit), *skin polish* selfie depan, dan guard tepi rambut Portrait Bokeh 3D |
| 5 | `face_landmark_with_attention.tflite` | Google MediaPipe (LiteRT) | 2.4 MB | `[1, 192, 192, 3]` → 478 titik | **Aktif (on-demand saat wajah terdeteksi)** — *catchlight* mata & *under-eye soft lift* netral-warna |
| 6 | `yolox_w8a8.tflite` | LiteRT (fallback cadangan) | 9.0 MB | `[1, 640, 640, 3]` → 80 kelas COCO | **Fallback** — hanya dipakai jika Hexagon QNN HTP tidak tersedia |
| 7 | `nafnet_denoise/*.onnx`* | **Hexagon HTP (`QNN_HTP`)** | 444 MB | `[1, 3, 256, 256]` FP32-IO (`w8a16` HTP) | **Aktif (`ISO >= 250`, `Vivid`/`ZEISS`)** — `init=1.0s` (cache, *prewarm* saat buka app), 35 tiles `1536×1152` = **`3.3–4.0s`**, **Edge-Guarded Chroma/Luma Residual Transfer** (`chromaMix 70–85%`, `lumaMix 55–75%` di area datar → `~5%` di tepi tajam). `Vivid`: seluruh foto pada 1/2 resolusi (`2048×1536`, 63 tiles, ~5–6 s) + grain 1–2 px dikurangi sebagian (`HalfResDenoise.java`) |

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
| Vulkan GPU Merge, RL, Tone & Shadow Denoise Shaders | `app/src/main/cpp/ultraraw/ultra_raw_merge.cpp`, `shaders/{sr2x_ewa,rl_deconv,tone_map,shadow_denoise,shadow_denoise_coarse}.comp` |
| Tone Mapping, Vivid Shadow-Only Lift & Denoise | `app/src/main/cpp/ultraraw/ultra_raw_tone.cpp` |
| Koreksi Cahaya Campuran (lampu + layar) | `app/src/main/cpp/ultraraw/ultra_raw_lamp.cpp` |
| Layar TV/Laptop di Dalam Foto (`screenRoom`, `holdScreens`) | `app/src/main/cpp/ultraraw/ultra_raw_tone.cpp` |
| Siang Hari: Langit, Awan & Bayangan | `app/src/main/cpp/ultraraw/ultra_raw_daylight.cpp` |
| Perhitungan Pembersih Bintik | `app/src/main/cpp/ultraraw/ultra_raw_denoise.cpp`, `app/src/main/java/net/sourceforge/opencamera/ultraraw/HalfResDenoise.java` |
| Penyelarasan Bidikan | `app/src/main/cpp/ultraraw/ultra_raw_align.cpp` |
| Vivid Look: Warna, Tone Lokal & Setelan Malam Redup | `app/src/main/cpp/ultraraw/ultra_raw_vivid.cpp` |
| Mode Gelap Otomatis (pemicu & lama bukaan) | `app/src/main/java/net/sourceforge/opencamera/ultraraw/DarkSceneExposure.java` |
| JNI Bridge, Profile Config & AI Refinement (C++) | `app/src/main/cpp/ultraraw/ultra_raw_jni.cpp` |
| Shared Qualcomm Hexagon HTP QNN Loader & Cache | `app/src/main/java/net/sourceforge/opencamera/ultraraw/HexagonQnnRunner.java` |
| Java Native Wrapper | `app/src/main/java/net/sourceforge/opencamera/ultraraw/UltraRawProcessor.java` |
| Person/Face/Skin Masker | `app/src/main/java/net/sourceforge/opencamera/ultraraw/NpuSemanticMasker.java` |
| Face 478-pt, MiDaS-V2 Depth (QNN HTP), Real-ESRGAN (QNN HTP), Ultra HDR | `app/src/main/java/net/sourceforge/opencamera/ultraraw/NpuIphoneIntelligence.java` |
| Qualcomm QNN HTP Restoration Engine & Benchmark | `app/src/main/java/net/sourceforge/opencamera/ultraraw/NpuRestorationEngine.java`, `NpuBenchmark.java` |
| YOLOX Subject-Tracking AF (QNN HTP — Video & Vivid Photo) | `app/src/main/java/net/sourceforge/opencamera/ultraraw/NpuVideoObjectTracker.java`, `preview/Preview.java` |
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
adb logcat -d | grep -E "HexagonQnn|NAFNET_DENOISE|ULTRA_RAW|MIDAS_V2|ESRGAN_ZOOM_SR|NPU_|FRONT_SMART_HDR|NpuVideoTrack"
```
> **Catatan GitHub**: Folder `app/src/main/assets/models/nafnet_denoise/` (>100 MB) dikecualikan via `.gitignore`.
