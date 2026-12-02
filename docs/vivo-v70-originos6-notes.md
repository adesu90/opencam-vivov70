# Catatan Adaptasi, Analisis Hardware/Software, dan Rencana Pengembangan — Open Camera OMT untuk Vivo V70 (OriginOS 6)

> **Status Repository**: Seluruh perubahan dibiarkan di working tree tanpa `git add` maupun `git commit` (`HEAD` tetap di `6cc0b536`).  
> **Target Perangkat**: Vivo V70 5G (`V2538` / `PD2529`, OriginOS 6 berbasis Android 16 / API 36).

---

## 1. Apa yang Sudah Dilakukan

### 1.1 Perizinan & Kompatibilitas OriginOS 6 (Android 16 / API 36)
- **Foreground Service Kamera untuk OMT Streaming**:
  - Menambahkan deklarasi izin `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CAMERA`, dan `POST_NOTIFICATIONS` serta registrasi `OMTStreamingService` (`android:foregroundServiceType="camera"`, `exported="false"`) di `app/src/main/AndroidManifest.xml`.
  - Membuat `app/src/main/java/net/sourceforge/opencamera/OMTStreamingService.java` dengan notifikasi persisten (Android 8–16 compliant), tombol *Stop* (`FLAG_IMMUTABLE`), serta validasi izin `CAMERA` sebelum `startForeground()`.
  - Menghubungkan lifecycle start/stop `OMTStreamingService` di `app/src/main/java/net/sourceforge/opencamera/MainActivity.java` (`startOmtStreaming`, `stopOmtStreaming`, `onDestroy`, serta callback error/stop).
- **Penanganan Izin Runtime Android 13–16**:
  - Menambahkan permintaan izin `POST_NOTIFICATIONS` (`MY_PERMISSIONS_REQUEST_POST_NOTIFICATIONS = 4`) dan dialog *permanent denial* (*Don't ask again*) yang mengarahkan langsung ke halaman *App Info* (`ACTION_APPLICATION_DETAILS_SETTINGS`) di `app/src/main/java/net/sourceforge/opencamera/PermissionHandler.java`.
  - Memperbaiki pemeriksaan izin `BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT` serta menambahkan penanganan *edge-to-edge* `WindowInsets` (`systemBars | displayCutout`) Android 15/16 di `app/src/main/java/net/sourceforge/opencamera/remotecontrol/DeviceScanner.java`.
- **Optimasi Baterai & Background OriginOS 6**:
  - Menambahkan menu **Battery & Background Settings** (`preference_battery_optimization`) di `app/src/main/res/xml/preferences_sub_video.xml` dan `app/src/main/java/net/sourceforge/opencamera/PreferenceSubVideo.java` untuk mengecek status `isIgnoringBatteryOptimizations` dan membuka pengaturan baterai/App Info OriginOS 6.
  - Menambahkan seluruh string UI terkait di `app/src/main/res/values/strings.xml`.

### 1.2 Profil Hardware Vivo V70, OIS, Galeri, & Perbaikan OMT
- **Deteksi & Default Khusus Vivo V70**:
  - Membuat `app/src/main/java/net/sourceforge/opencamera/VivoDeviceProfile.java` untuk mendeteksi Vivo/iQOO dan Vivo V70 (`V2538`, `PD2529`, `PD2592`, `V70`).
  - Menghubungkannya ke `MainActivity.setDeviceDefaults()` agar instalasi awal otomatis memakai:
    - **Camera2 API** (default)
    - **Kualitas JPEG 95%**
    - **Format Video MPEG4 HEVC (H.265)**
    - **Tombol Multi-Camera**, **tampilan Camera ID**, dan **Zoom Slider** aktif
- **Aktivasi Hardware OIS & Stabilisasi**:
  - Memperbarui `app/src/main/java/net/sourceforge/opencamera/cameracontroller/CameraController2.java` agar secara eksplisit menyalakan **Hardware OIS** (`LENS_OPTICAL_STABILIZATION_MODE_ON`) ketika EIS dimatikan, serta memprioritaskan `CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION` pada API 33+ bila didukung.
- **Klasifikasi Lensa Telefoto**:
  - Menyesuaikan ambang FOV lensa telefoto di `app/src/main/java/net/sourceforge/opencamera/cameracontroller/CameraControllerManager2.java` dari `< 29.5°` ke `< 32.0°`.
- **Perbaikan Galeri & Race Condition OMT**:
  - Menambahkan `Intent.FLAG_GRANT_READ_URI_PERMISSION` pada `MainActivity.openGallery()`.
  - Memperbaiki *race condition* `startOmtAnnouncement()` yang sebelumnya sempat mengumumkan stream `0x0@30fps` saat kamera sudah tertutup.
  - Menambahkan sinkronisasi `OmtStreamingEnabledKey` dan `OmtStreamingNameKey` pada `onSharedPreferenceChanged`.

### 1.3 Penambahan & Aktivasi 60 FPS Hardware Murni
- **Akar Masalah yang Ditemukan**:
  1. `android.control.aeAvailableTargetFpsRanges` dan `availableMinFrameDurations` standar pada Vivo V70 berhenti di **30 fps** (`33,33 ms`), sedangkan `availableHighSpeedVideoConfigurations` hanya mengekspos **120** dan **240 fps** (`min==max`).
  2. `characteristics.getKeys()` pada Camera2 Android hanya mengembalikan key standar `android.*` dan tidak menyertakan vendor tag Qualcomm (`org.quic.camera2.streamBasedFPS.info.StreamBasedFPSTable`).
  3. Sekalipun `CONTROL_AE_TARGET_FPS_RANGE = [60, 60]` dan `vivo.control.videoFrameRate = 60` dikirim, CamX HAL Vivo masih memilih sensor mode 30 fps (`4096×3072@30`, `rollingShutterSkew = 26,78 ms`) jika *sensor mode* 60 fps tidak dipilih pada parameter sesi.
- **Solusi yang Diimplementasikan di `CameraController2.java`**:
  - Membaca langsung `org.quic.camera2.streamBasedFPS.info.StreamBasedFPSTable` menggunakan public constructor `CameraCharacteristics.Key<int[]>(name, int[].class)` (API 29+), lalu menggabungkan rentang `[30, 60]` dan `[60, 60]` ke `ae_fps_ranges` serta menaikkan `max_fps` menjadi `60` pada resolusi yang didukung (4K 3840×2160, 1440p, 1080p, 720p, dll.).
  - Membaca secara dinamis `org.quic.camera2.sensormode.info.SensorModeTable` untuk menemukan indeks sensor mode 60 fps beresolusi tertinggi (indeks **`4`** = `3840×2160@60` pada kamera belakang; indeks **`3`** = `3840×2160@60` pada kamera depan).
  - Saat target normal FPS `> 30` (baik mode Auto maupun Manual ISO/Shutter):
    - Menghilangkan surface foto JPEG 4:3 dari capture session agar CamX tidak turun ke mode 30 fps.
    - Menggunakan `SessionConfiguration` dengan `setSessionParameters(...)` berisi `CONTROL_AE_TARGET_FPS_RANGE = [60, 60]`, `vivo.control.videoFrameRate = 60`, `vivo.control.forceSensorMode = <indeks 60fps>`, `org.quic.camera2.streamBasedFPS.info.VideoFPS = 60`, dan `PreviewFPS = 60`.
    - Mengatur `OutputConfiguration.setStreamUseCase()` (`PREVIEW` / `VIDEO_RECORD`) pada API 33+.

### 1.4 16 KB Page Alignment, Build, Uji Unit, & Verifikasi Live
- **Kompatibilitas 16 KB Page Size (Android 15/16)**:
  - Menambahkan `-Wl,-z,max-page-size=16384` untuk `vmx`, `omt`, dan `omtbridge` di `app/src/main/cpp/CMakeLists.txt`.
  - Menambahkan `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`, `packaging { jniLibs { useLegacyPackaging = false } }`, dan dukungan override `NDK_VERSION` di `app/build.gradle` (memakai NDK `28.0.13004108` di `local.properties`).
  - Terverifikasi dengan `zipalign -c -P 16 -v 4` -> **OK** untuk `libomt.so`, `libomtbridge.so`, dan `libvmx.so`.
- **Unit Test**:
  - Membuat `app/src/test/java/net/sourceforge/opencamera/VivoDeviceProfileTest.java` (**6/6 test lulus**, 0 gagal/error) mencakup deteksi Vivo V70, default Camera2/hardware, parsing `StreamBasedFPSTable`, dan parsing `SensorModeTable` kamera belakang & depan.
- **Troubleshooting ADB & Instalasi ke Vivo V70**:
  - Menyelesaikan masalah ADB yang tidak mendeteksi perangkat akibat daemon `adb fork-server` terisolasi sandbox memegang port `5037`; me-restart server ADB dengan binary SDK v37.0.1 di luar sandbox hingga perangkat `10DG2504PB0003G` (`vivo V2538`) terotorisasi.
  - Menginstal `app/build/outputs/apk/debug/OpenCameraOMT-debug.apk` (`9.193.619` byte) ke Vivo V70 dan melakukan pengujian live preview serta rekam 4K60 HEVC 100 Mbps (seluruh file video uji sementara sudah dihapus bersih dari perangkat).

### Ringkasan File yang Dimodifikasi / Ditambahkan

| File | Jenis | Ringkasan Perubahan |
|---|---|---|
| `app/src/main/AndroidManifest.xml` | Diubah | Izin FGS kamera, `POST_NOTIFICATIONS`, `<uses-feature>`, registrasi `OMTStreamingService` |
| `app/src/main/java/net/sourceforge/opencamera/OMTStreamingService.java` | Baru | Foreground Service `camera` Android 8–16 untuk OMT Streaming |
| `app/src/main/java/net/sourceforge/opencamera/VivoDeviceProfile.java` | Baru | Deteksi Vivo V70 (`V2538`/`PD2529`) & default hardware/OriginOS 6 |
| `app/src/main/java/net/sourceforge/opencamera/MainActivity.java` | Diubah | Integrasi `VivoDeviceProfile`, lifecycle `OMTStreamingService`, izin galeri, fix race OMT `0x0` |
| `app/src/main/java/net/sourceforge/opencamera/PermissionHandler.java` | Diubah | Izin `POST_NOTIFICATIONS` & dialog permanent denial ke App Info |
| `app/src/main/java/net/sourceforge/opencamera/PreferenceSubVideo.java` | Diubah | Handler menu *Battery & Background Settings* OriginOS 6 |
| `app/src/main/res/xml/preferences_sub_video.xml` | Diubah | Entri UI `preference_battery_optimization` |
| `app/src/main/res/values/strings.xml` | Diubah | String izin, notifikasi OMT, dan pengaturan baterai |
| `app/src/main/java/net/sourceforge/opencamera/remotecontrol/DeviceScanner.java` | Diubah | Edge-to-edge `WindowInsets` API 35/36 & cek izin Bluetooth lengkap |
| `app/src/main/java/net/sourceforge/opencamera/cameracontroller/CameraControllerManager2.java` | Diubah | Ambang FOV telefoto `< 32.0°` |
| `app/src/main/java/net/sourceforge/opencamera/cameracontroller/CameraController2.java` | Diubah | Aktivasi hardware OIS, deteksi 60 fps Qualcomm (`StreamBasedFPSTable`), pemilihan dinamis `SensorModeTable`, session parameters 60 fps, & `StreamUseCase` |
| `app/src/main/cpp/CMakeLists.txt` | Diubah | Linker flag 16 KB page alignment (`max-page-size=16384`) |
| `app/build.gradle` | Diubah | Flexible page sizes, packaging jniLibs, override `NDK_VERSION` |
| `app/src/test/java/net/sourceforge/opencamera/VivoDeviceProfileTest.java` | Baru | 6 unit test profil Vivo V70, `StreamBasedFPSTable`, dan `SensorModeTable` |

---

## 2. Informasi Hasil Pengecekan Hardware & Software Vivo V70

Seluruh data berikut diambil langsung dari perangkat Vivo V70 pengguna melalui `getprop`, `dumpsys media.camera`, `dumpsys media.metrics`, `/vendor/etc/media_codecs_kera_v1.xml`, `/vendor/etc/media_profiles_kera_v1.xml`, dan `/vendor/etc/media_kera_v1/video_system_specs.json`.

### 2.1 Identitas Perangkat, OS, & SoC
- **Model / Device**: `vivo` `V2538`
- **Build OriginOS 6**: `PD2529PF_EX_A_16.0.23.1.W20`
- **Android / SDK**: Android 16 (API 36)
- **SoC**: Qualcomm **`SM7750`** (Snapdragon 7 Gen 4), `ro.board.platform = sun`
- **Varian Konfigurasi Media Aktif**: `_kera_v1` (`ro.media.xml_variant.codecs = _kera_v1`)
- **Kernel Page Size**: `4096` byte (`.so` 16 KB aligned kompatibel penuh di kernel 4 KB maupun 16 KB)
- **CameraX Extensions**: `ro.camerax.extensions.enabled = true`
- **Ultra HDR HEIC**: `ro.camera.disableHeicUltraHDR = true`
- **Batas Base Layer FPS Recorder Sistem**: `ro.media.recorder-max-base-layer-fps = 60`

### 2.2 Konfigurasi 5 Camera HAL Device & Batasan Akses OEM

| Camera ID | Peran / Sensor | Spesifikasi Hardware HAL | Visibilitas Aplikasi Pihak Ketiga |
|---|---|---|---|
| **ID 0** | **Belakang Utama** — Sony **IMX766** (50MP Quad-Bayer) | Output Camera2 binned **`4096×3072`** (12,6MP), 23mm eq. (`f = 5,56 mm`), **f/1.88**, FOV `72,8° × 57,8°`, **`LEVEL_3`**, **OIS `[0, 1]`**, RAW DNG, Zoom `1x–10x`, 4K60 / 1080p240 | **Terlihat & Aktif** |
| **ID 1** | **Depan (Selfie)** — Samsung **S5KJN1** (50MP) | Output Camera2 binned **`4080×3072`**, 20,5mm eq., Autofocus, FOV `80,4° × 64,9°`, **`LEVEL_3`**, tanpa OIS, RAW DNG, Zoom `1x–10x`, 4K60 | **Terlihat & Aktif** |
| **ID 2** | **Belakang Logical Multi-Cam** (`[3, 0, 4]`) | Switching 0,6x–100x, `LEVEL_3` | **Disembunyikan OEM** |
| **ID 3** | **Belakang Ultra-Wide** — OV08F10 (8MP) | FOV `96,5°`, 1080p30, `LEVEL_3` | **Disembunyikan OEM** |
| **ID 4** | **Belakang 3x Periscope Telefoto** — Sony **IMX882** (50MP) | 73mm eq., FOV `26,6°`, OIS, 4K60, `LEVEL_3` | **Disembunyikan OEM** |

> **Catatan Batasan OEM OriginOS 6**: CameraService melaporkan `Number of normal camera devices: 2` dengan whitelist `persist.camera.privapp.list = org.codeaurora.snapcam,com.android.camera`. Oleh karena itu, aplikasi pihak ketiga hanya memperoleh ID `"0"` dan `"1"` dari `CameraManager.getCameraIdList()`.

### 2.3 Detail Kemampuan Kamera Belakang Utama (ID 0 — Sony IMX766)
- **Kontrol Eksposur & Fokus Manual**:
  - Rentang ISO: `50 – 3200` (dengan `postRawSensitivityBoostRange = [100, 3199]`)
  - Rentang Shutter Speed: `72.208 ns` (~`1/13.849 s`) hingga `31,97 detik`
  - Exposure Compensation: `-40` s.d. `+40` dengan langkah `1/10 EV` (`-4,0 EV` s.d. `+4,0 EV`)
  - Manual Focus: `0,10` s.d. `10,0` diopter (`focusDistanceCalibration = APPROXIMATE`)
  - Manual WB Kelvin range (vendor): `1500K – 10000K`
- **Pipeline ISP & Warna**:
  - `android.edge.availableEdgeModes`: `[0 (OFF), 1 (FAST), 2 (HIGH_QUALITY), 3 (ZERO_SHUTTER_LAG)]`
  - `android.noiseReduction.availableNoiseReductionModes`: `[0 (OFF), 1 (FAST), 2 (HIGH_QUALITY), 3 (MINIMAL), 4 (ZERO_SHUTTER_LAG)]`
  - `android.tonemap.availableToneMapModes`: `[0 (CONTRAST_CURVE), 1 (FAST), 2 (HIGH_QUALITY)]`, **`maxCurvePoints = 512`**
  - `android.request.availableDynamicRangeProfilesMap`: **`HLG10 (2)`** dan **`HDR10 (4)`** (`recommendedTenBitDynamicRangeProfile = 2 / HLG10`)
  - `android.request.availableColorSpaceProfilesMap`: mendukung **`BT2020_HLG (16)`** dan **`DISPLAY_P3 (7)`**
  - `android.scaler.availableStreamUseCases`: mendukung `DEFAULT (0)`, `PREVIEW (1)`, `STILL_CAPTURE (2)`, `VIDEO_RECORD (3)`, `PREVIEW_VIDEO_STILL (4)`, `VIDEO_CALL (5)`, `CROPPED_RAW (6)`
  - `org.codeaurora.qcamera3.available_video_hdr_modes.video_hdr_modes`: `[0, 1, 2]` (dukungan in-sensor video HDR / SHDR pada level HAL)
- **Stabilisasi**:
  - **OIS Hardware**: `android.lens.info.availableOpticalStabilization = [0, 1]` (**Aktif `ON`** di Open Camera)
  - **EIS Standar Camera2**: `android.control.availableVideoStabilizationModes = [0]` (EIS Vivo disimpan di tag vendor privat `com.vivo.EisConfigs` / `vivo.control.eis.config.enable`)
- **Sensor Mode Table (`org.quic.camera2.sensormode.info.SensorModeTable`, Camera 0)**:
  - Mode `0`: `8192×6144 @ 15 fps` (full 50MP)
  - Mode `1, 2, 11`: `4096×3072 @ 30 fps` (4:3 12,6MP)
  - Mode `3, 9`: `4096×2304 @ 30 fps` (16:9 30 fps)
  - Mode **`4, 5`**: **`3840×2160 @ 60 fps`** (mode readout 4K60 murni, `rollingShutterSkew = 9,60 ms`)
  - Mode `6, 10`: `1920×1080 @ 120 fps`
  - Mode `7`: `1920×1080 @ 240 fps`
  - Mode `8`: `1920×1440 @ 30 fps`
- **Tabel FPS Video**:
  - Normal (via `StreamBasedFPSTable`, 312 entri): `[30, 60]` dan `[60, 60]` untuk 4K (`3840×2160`), 1440p (`2560×1440`), 1080p (`1920×1080`), 720p (`1280×720`), dll.
  - Constrained High-Speed: `1920×1080` & `1280×720` pada `120 fps` & `240 fps` (`1920×864`, `1216×1080`, `1080×1080` pada `120 fps`).

### 2.4 Spesifikasi Hardware Video & Audio Encoder (`_kera_v1`)
- **Video Encoder (`media_codecs_kera_v1.xml`)**:
  - **`c2.qti.hevc.encoder` (`video/hevc`)**:
    - Bitrate resmi: **`1 – 100.000.000 bps` (100 Mbps)**
    - Resolusi: `96×96` – `4096×4096`, frame rate `1 – 240 fps`
    - Mode bitrate: **`VBR`, `CBR`**
    - Fitur hardware: **`hlg-editing` (10-bit HEVC Main10)**, `intra-refresh`, `encoding-statistics`, `video-minimum-quality`
  - **`c2.qti.avc.encoder` (`video/avc`)**:
    - Bitrate resmi: **`1 – 100.000.000 bps` (100 Mbps)**
    - Resolusi: `128×128` – `4096×4096`, frame rate `1 – 240 fps`, mode `VBR`, `CBR`
  - **Konfigurasi Preset Driver (`video_system_specs.json`)**:
    - `enc_bitrate_savings = 3` (Content Adaptive Coding / bitrate savings aktif untuk 8-bit & 10-bit)
    - `enc_linear_color_format = 0`, `default_primaries_override = 1`
- **Profil Bawaan & Audio Encoder (`media_profiles_kera_v1.xml`)**:
  - Profil 4K (`2160p`) bawaan pabrik: `50 Mbps`, `30 fps`, audio AAC `256 kbps` 48 kHz stereo
  - **`aac`**: `8 – 288 kbps`, `8 – 48 kHz`, `1 – 6` kanal
  - **`lpcm` (Uncompressed PCM)**: `768 kbps – 4,608 Mbps`, `8 – 48 kHz`, `1 – 6` kanal

### 2.5 Hasil Pengukuran Telemetri Live Perekaman 4K60 100 Mbps (`dumpsys media.metrics` & `dumpsys media.camera`)

| Parameter | Nilai Terukur Langsung di Vivo V70 | Keterangan |
|---|---|---|
| Resolusi & Codec | `3840×2160`, `c2.qti.hevc.encoder` (`video/hevc`) | HEVC hardware aktif |
| Profile & Bit Depth | `profile = 1` (HEVC Main), `pixel-format = 35` | **Masih 8-bit SDR** (`hdr-format = 0`) |
| Frame Duration Sensor | **`16,668 ms`** (`16.668.335 ns`) | Mode readout 60 fps murni |
| Rolling Shutter Skew | **`9,60 ms`** (`9.603.522 ns`) | Turun dari `26,78 ms` (mode 30 fps) |
| FPS Aktual Terekam | **`60,05 fps`** (`1.628 frame / 27,112 dtk`) | 0 frame drop |
| Bitrate Target vs Aktual | Target `100 Mbps` → Aktual **`~125,15 Mbps`** (`424,13 MB / 27,112 dtk`) | Mode VBR + `shaped = 1` |
| Color Standard Tercatat | `parsed-color-standard = 2` (**BT.601**), `transfer = 3` (SDR), `range = 2` (Limited) | Idealnya BT.709 / BT.2020 |
| Hardware OIS | `opticalStabilizationMode = ON` | Aktif saat 4K60 |
| ISP Mode Saat Ini | `edge.mode = FAST`, `noiseReduction.mode = FAST` | Masih default, bisa dinaikkan |
| Audio | `c2.android.aac.encoder`, `256 kbps`, `48 kHz`, stereo 2ch, `PCM_16_BIT` | `AUDIO_SOURCE_CAMCORDER` |

---

## 3. Pengembangan yang Mungkin Bisa Dilakukan (Fokus Kamera Belakang)

### 3.1 Maksimalkan Kualitas Sekarang (Tanpa Ubah Kode — Lewat Settings)
1. **Processing Settings (`Settings → Processing settings`)**:
   - Untuk hasil langsung pakai maksimal: ubah **Edge mode** dan **Noise reduction** dari `FAST` ke **`HIGH_QUALITY`**.
   - Untuk *color grading* di PC (tanpa *oversharpening* dan *waxy denoise*): set **Edge mode = `OFF`** dan **Noise reduction = `MINIMAL` / `OFF`**.
2. **Video Log / Flat Profile (`Settings → Video settings → Video Log Profile`)**:
   - Gunakan **`Low`**, **`Medium`**, atau **`JTLog`** (memanfaatkan 512-point tonemap curve) untuk *dynamic range* lebih lebar di 100 Mbps HEVC (hindari `Extra Strong` di 8-bit agar tidak *banding*). Pilih **`Rec.709`** untuk warna natural siap pakai.
3. **Audio Mentah (`Audio source → Unprocessed`)**:
   - Menghilangkan AGC/kompresor/noise suppression bawaan Android pada rekaman stereo 48 kHz 256 kbps.
4. **Manual Eksposur 4K60**:
   - Kunci **Shutter Speed = `1/120 s`** (aturan 180° shutter untuk 60 fps), kunci **WB Kelvin**, dan aktifkan **Zebra Stripes + Histogram** untuk menjaga *highlight*.
5. **Efisiensi Termal & Resource saat Rekam Lokal**:
   - Matikan **Enable OMT Streaming** saat tidak live ke jaringan, serta matikan **Critical battery check** bila ingin merekam tanpa batas baterai rendah.

### 3.2 Pengembangan Kode yang Direkomendasikan (Urutan Dampak Tertinggi)

1. **Video 10-bit HDR (`HLG10` / `HDR10` + `HEVC Main10`) — Prioritas #1**
   - **Dasar Hardware**: Camera 0 mendukung `DynamicRangeProfiles.HLG10` & `HDR10`, gamut `BT2020_HLG`, dan `c2.qti.hevc.encoder` mendukung `hlg-editing` (Main10).
   - **Implementasi**: Menambahkan opsi *10-bit HLG10 / HDR10* di *Video settings*, menyetel `OutputConfiguration.setDynamicRangeProfile(DynamicRangeProfiles.HLG10)` (API 33+) untuk surface preview & video, serta `MediaRecorder.setVideoEncodingProfileLevel(HEVCProfileMain10, ...)` (atau `MediaCodec` Main10).
   - **Manfaat**: 64× lebih banyak gradasi warna (1.024 vs 256 level/kanal), *dynamic range* jauh lebih luas, bebas *color banding* pada langit/kulit, dan sangat kuat untuk *color grading*.

2. **Perbaikan & Pemilihan Color Space Eksplisit (`BT.709` / `Display P3` / `BT.2020`) — Prioritas #2**
   - **Dasar Temuan**: Rekaman 4K SDR saat ini ditandai `BT.601` (`parsed-color-standard = 2`) di bitstream encoder.
   - **Implementasi**: Menggunakan `SessionConfiguration.setColorSpace(...)` (API 34+) dengan `DISPLAY_P3` / `BT2020_HLG` / `BT709` serta menyetel *color aspects* eksplisit pada encoder agar akurasi warna di editor PC (DaVinci Resolve / Premiere) konsisten.

3. **Upgrade Pipeline Perekaman ke `MediaCodec` + `MediaMuxer` Langsung (Pro Video Mode) — Prioritas #3**
   - **Batasan `MediaRecorder` Saat Ini**: Tidak bisa mengatur I-frame/keyframe interval rapat, tidak bisa menonaktifkan bitrate shaping (`shaped=1`), tidak bisa memilih mode `CBR` vs `VBR`, dan terbatas pada audio terkompresi AAC.
   - **Fitur yang Terbuka dengan `MediaCodec` Langsung**:
     - Kontrol **Keyframe / I-frame interval** (mis. `0,5 – 1 detik` atau **All-I / Intra-only**) untuk ketajaman detail maksimum pada gerakan cepat dan *scrubbing* timeline editing yang ringan.
     - Opsi **Bitrate Mode (`VBR` vs `CBR`)** dan kontrol **`video-minimum-quality`** / **nonaktifkan bitrate shaping**.
     - Perekaman **Audio Uncompressed LPCM 48 kHz 16/24-bit** (`1,536 – 2,304 Mbps`, didukung penuh oleh `AudioEncoderCap lpcm` hingga `4,6 Mbps`) atau peningkatan **AAC hingga `288 kbps`** (batas maksimal `AudioEncoderCap aac`).

4. **Preset "Pro Video / Max Quality" untuk ISP & In-Sensor Video HDR — Prioritas #4**
   - Menambahkan preset cepat satu tombol (*Ready-to-Use Max* = Edge `HIGH_QUALITY` + NR `HIGH_QUALITY` + `Rec.709` vs *Pro Grading* = Edge `OFF` + NR `MINIMAL` + `10-bit HLG10` / `JTLog`).
   - Menguji aktivasi vendor tag in-sensor Video HDR Qualcomm (`org.codeaurora.qcamera3.available_video_hdr_modes` / `HDRVideoMode` / `EnableSHDR`) yang terdaftar di `availableSessionKeys` Camera 0.

5. **Pencatatan Metadata Giroskop Sinkron (Format `.gcsv` untuk Gyroflow) — Prioritas #5**
   - Karena EIS standar Camera2 ditutup OEM Vivo (`availableVideoStabilizationModes = [0]`), merekam log giroskop `TYPE_GYROSCOPE_UNCALIBRATED` yang tersinkronisasi dengan `SENSOR_TIMESTAMP` setiap frame video memungkinkan stabilisasi pasca-produksi (*Gyroflow*) dengan ketajaman penuh tanpa *crop* dan artefak EIS bawaan HP.

6. **Eksperimen Batas Riil Bitrate > 100 Mbps & Pemantauan Termal di OSD — Prioritas #6**
   - Melakukan uji coba langsung saat layar menyala pada `120 Mbps`, `150 Mbps`, dan `200 Mbps` (baik HEVC maupun H.264) untuk memastikan apakah driver `c2.qti.hevc.encoder` di `SM7750` secara keras memotong di 100 Mbps atau menerima nilai lebih tinggi.
   - Menambahkan indikator suhu baterai/SoC dan estimasi bitrate real-time di OSD layar agar aman saat merekam 4K60 durasi panjang.

7. **Pengembangan OMT Streaming 60 FPS**
   - Menambahkan opsi pemilihan profil resolusi & FPS OMT terpisah (mis. rekam lokal 4K60 100 Mbps sambil streaming OMT 1080p60) serta opsi kualitas/latensi jaringan.

---

## 4. Optimasi Anti-Patah & Termal 4K60 10-bit (Terverifikasi Live)

### 4.1 Akar Penyebab Video Terasa Patah-Patah (Sebelum Optimasi)
Dari analisis 5 file MP4 rekaman langsung (`VID_20261201_115301.mp4` s.d. `132234.mp4`), `dumpsys media.metrics`, dan `dumpsys thermalservice`:
1. **B-frame reordering (`ctts`) pada `MediaRecorder`**: Menghasilkan `14 – 517` frame B-reordered yang memicu lonjakan latensi decoder saat playback di Galeri.
2. **Lonjakan VBR melebihi batas hardware `100 Mbps`**: Target `100 Mbps` di `c2.qti.hevc.encoder` menghasilkan aktual `124,4 – 126,9 Mbps` sehingga `c2.qti.hevc.decoder` mengalami stall hingga **`1.385 ms`** (`latency.avg = 190,5 ms`).
3. **Beban termal & ISP multi-pass**: Kombinasi `edge.mode = HIGH_QUALITY` + `noiseReduction.mode = HIGH_QUALITY` + preview 10-bit 1080p mendorong `Thermal Status: 3` (SEVERE, `skin 43–45 °C`) dan drop frame hingga 26 frame pada klip awal.

### 4.2 Perubahan Kode yang Diterapkan
1. **Pipeline `MediaCodec` + `MediaMuxer` + `AudioRecord` Langsung (`ProMediaCodecVideoRecorder.java`)** untuk rekaman Camera2 MP4 >30fps dan/atau 10-bit HDR (dengan fallback otomatis ke `MediaRecorder` bila gagal prepare):
   - `KEY_MAX_B_FRAMES = 0` (nol B-frame reordering / nol `ctts`).
   - `KEY_OPERATING_RATE = fps` & `KEY_PRIORITY = 0` (prioritas realtime VPU).
   - Batas aman target VBR **`72%` dari limit hardware** (`72 Mbps` pada limit `100 Mbps` SM7750) agar overshoot VBR +25% tetap berada di kisaran `~90 Mbps` rata-rata.
   - `HEVCHighTierLevel51` + metadata warna eksplisit (`BT.2020 HLG` / `BT.2020 PQ` / `BT.709`).
   - Audio AAC-LC stereo `48 kHz` hingga **`288 kbps`** (sesuai `AudioEncoderCap aac maxBitRate`).
2. **Batas Preview 10-bit ke 720p (`MAX_PREVIEW_HEIGHT_10BIT = 720` di `Preview.java`)** — menurunkan beban GPU/ISP viewfinder tanpa mengurangi kualitas rekaman 4K60 10-bit.
3. **Mode Kinerja Stabil (`Window.setSustainedPerformanceMode(true)` di `MainActivity.java` & `MyApplicationInterface.java`)** — aktif saat rekam video, nonaktif saat berhenti / `onPause`.
4. **Step-Down ISP Otomatis `HIGH_QUALITY -> FAST` (`CameraController2.java`)** — khusus saat mode >30fps + 10-bit aktif (preview & rekaman), sementara `OFF`/`MINIMAL` maupun mode foto/30fps tetap tidak diubah.

### 4.3 Hasil Perbandingan Live di Vivo V70 (`10DG2504PB0003G`)

| Metrik | Sebelum (`MediaRecorder`) | Sesudah (`ProMediaCodecVideoRecorder`) |
|---|---|---|
| B-frame Reordered (`ctts`) | `14 – 517` frame | **`0`** (`ctts_entries = 0`) |
| Frame Drop (>33 ms) | `0 – 26` frame | **`0` frame** (uji 37,68 dtk & 16,27 dtk @ `Thermal Status 3`) |
| FPS Aktual & Pacing | `58,5 – 60,16 fps` | **`60,03 – 60,05 fps`** (`p50 = 16,67 ms`, `p99 = 16,77 ms`) |
| Bitrate Aktual Rata-Rata | `124,4 – 126,9 Mbps` (di atas limit 100 Mbps) | **`89,47 Mbps`** (target `72 Mbps`, aman untuk decoder) |
| Profile / Level / Color | `Main10`, `Level 5.2` | **`Main10`, `High Tier Level 5.1`, `nclx BT.2020 HLG`** |
| Audio | `256 kbps` 48 kHz stereo | **`288,0 kbps`** 48 kHz stereo (`UNPROCESSED`, sinkron) |
| Preview & ISP (4K60 10-bit) | `1920×1080`, `HIGH_QUALITY` | **`1280×720`**, `edge=FAST`, `nr=FAST`, `OIS=ON` |
