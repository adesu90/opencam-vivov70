package net.sourceforge.opencamera.ultraraw;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.BlackLevelPattern;
import android.hardware.camera2.params.ColorSpaceTransform;
import android.hardware.camera2.params.LensShadingMap;
import android.hardware.camera2.params.RggbChannelVector;
import android.os.Build;
import android.util.Pair;
import android.util.Rational;

import androidx.annotation.RequiresApi;

/**
 * Sensor calibration & capture metadata extracted from CameraCharacteristics + CaptureResult
 * for the Ultra Detail Computational RAW pipeline.
 */
public final class UltraRawMetadata {
    public final int width;
    public final int height;
    public final int cfaPattern;
    public final float[] blackLevel;    // length 4: R, Gr, Gb, B
    public final float whiteLevel;
    public final float[] wbGains;       // length 4: R, Gr, Gb, B
    public final float[] sensorToSrgb;  // length 9: 3x3 row-major linear camera -> linear sRGB
    public final float[] noiseS;        // length 4
    public final float[] noiseO;        // length 4
    public final float[] lscMap;        // nullable, length lscWidth * lscHeight * 4
    public final int lscWidth;
    public final int lscHeight;
    public final int iso;
    public final long exposureTimeNs;
    public final float aperture;
    public final float focalLength;
    public final int jpegOrientation;
    public final float postRawSensitivityBoost;
    public final float digitalZoomCropFactor;
    /** Set when the burst used the longer {@link DarkSceneExposure}. */
    public volatile boolean darkScene;
    /** How far the photo was rendered as daylight (0..1), set by the native processing. */
    public volatile float daylight;
    /** Dim scene whose exposure was really lengthened (steady hands), at equal brightness. */
    public volatile boolean longerExposure;
    /** The preview was dim; frames are aligned with the grain-proof method. */
    public volatile boolean dimScene;
    /** Time the photo waited for the lens to stop searching (debug information). */
    public volatile long focusWaitMs;
    /** Time from the shutter press being sent to the camera until the last frame was copied. */
    public volatile long captureMs;
    /** Median luma of the preview when the picture was taken, -1 if unknown; for the debug dump. */
    public volatile int previewMedian = -1;
    /** Focus of the burst (dioptres = 1/metres, state, regions); for the debug dump. */
    public volatile String focusInfo = "";

    public UltraRawMetadata(
            int width,
            int height,
            int cfaPattern,
            float[] blackLevel,
            float whiteLevel,
            float[] wbGains,
            float[] sensorToSrgb,
            float[] noiseS,
            float[] noiseO,
            float[] lscMap,
            int lscWidth,
            int lscHeight,
            int iso,
            long exposureTimeNs,
            float aperture,
            float focalLength,
            int jpegOrientation) {
        this(width, height, cfaPattern, blackLevel, whiteLevel, wbGains, sensorToSrgb,
                noiseS, noiseO, lscMap, lscWidth, lscHeight, iso, exposureTimeNs,
                aperture, focalLength, jpegOrientation, 1.0f, 1.0f);
    }

    public UltraRawMetadata(
            int width,
            int height,
            int cfaPattern,
            float[] blackLevel,
            float whiteLevel,
            float[] wbGains,
            float[] sensorToSrgb,
            float[] noiseS,
            float[] noiseO,
            float[] lscMap,
            int lscWidth,
            int lscHeight,
            int iso,
            long exposureTimeNs,
            float aperture,
            float focalLength,
            int jpegOrientation,
            float postRawSensitivityBoost) {
        this(width, height, cfaPattern, blackLevel, whiteLevel, wbGains, sensorToSrgb,
                noiseS, noiseO, lscMap, lscWidth, lscHeight, iso, exposureTimeNs,
                aperture, focalLength, jpegOrientation, postRawSensitivityBoost, 1.0f);
    }

    public UltraRawMetadata(
            int width,
            int height,
            int cfaPattern,
            float[] blackLevel,
            float whiteLevel,
            float[] wbGains,
            float[] sensorToSrgb,
            float[] noiseS,
            float[] noiseO,
            float[] lscMap,
            int lscWidth,
            int lscHeight,
            int iso,
            long exposureTimeNs,
            float aperture,
            float focalLength,
            int jpegOrientation,
            float postRawSensitivityBoost,
            float digitalZoomCropFactor) {
        this.width = width;
        this.height = height;
        this.cfaPattern = cfaPattern;
        this.blackLevel = blackLevel;
        this.whiteLevel = whiteLevel;
        this.wbGains = wbGains;
        this.sensorToSrgb = sensorToSrgb;
        this.noiseS = noiseS;
        this.noiseO = noiseO;
        this.lscMap = lscMap;
        this.lscWidth = lscWidth;
        this.lscHeight = lscHeight;
        this.iso = iso;
        this.exposureTimeNs = exposureTimeNs;
        this.aperture = aperture;
        this.focalLength = focalLength;
        this.jpegOrientation = jpegOrientation;
        this.postRawSensitivityBoost = Math.max(0.5f, Math.min(8.0f, postRawSensitivityBoost));
        this.digitalZoomCropFactor = Math.max(1.0f, Math.min(100.0f, digitalZoomCropFactor));
    }

    @RequiresApi(api = Build.VERSION_CODES.LOLLIPOP)
    public static UltraRawMetadata fromCamera2(
            int width,
            int height,
            CameraCharacteristics chars,
            CaptureResult result,
            int jpegOrientation) {
        int cfa = CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB;
        Integer cfaObj = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
        if (cfaObj != null) {
            cfa = cfaObj;
        }

        // Black level (prefer dynamic per-frame black level on API 24+)
        float[] black = new float[] {64f, 64f, 64f, 64f};
        boolean gotBlack = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && result != null) {
            float[] dyn = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL);
            if (dyn != null && dyn.length >= 4) {
                System.arraycopy(dyn, 0, black, 0, 4);
                gotBlack = true;
            }
        }
        if (!gotBlack) {
            BlackLevelPattern blp = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
            if (blp != null) {
                int[] tmp = new int[4];
                blp.copyTo(tmp, 0);
                for (int i = 0; i < 4; i++) {
                    black[i] = tmp[i];
                }
            }
        }

        float white = 1023f;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && result != null) {
            Integer dynW = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
            if (dynW != null && dynW > 0) {
                white = dynW;
            }
        }
        if (white <= 0f || white == 1023f) {
            Integer statW = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
            if (statW != null && statW > 0) {
                white = statW;
            }
        }

        // White balance gains (prefer neutral color point for raw accuracy, fallback to CC gains)
        float[] wb = new float[] {1.0f, 1.0f, 1.0f, 1.0f};
        boolean gotWb = false;
        if (result != null) {
            Rational[] neutral = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT);
            if (neutral != null && neutral.length >= 3) {
                float nr = neutral[0].floatValue();
                float ng = neutral[1].floatValue();
                float nb = neutral[2].floatValue();
                if (nr > 1e-4f && ng > 1e-4f && nb > 1e-4f) {
                    wb[0] = ng / nr;
                    wb[1] = 1.0f;
                    wb[2] = 1.0f;
                    wb[3] = ng / nb;
                    gotWb = true;
                }
            }
            if (!gotWb) {
                RggbChannelVector gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS);
                if (gains != null) {
                    float gAvg = 0.5f * (gains.getGreenEven() + gains.getGreenOdd());
                    if (gAvg > 1e-4f) {
                        wb[0] = gains.getRed() / gAvg;
                        wb[1] = gains.getGreenEven() / gAvg;
                        wb[2] = gains.getGreenOdd() / gAvg;
                        wb[3] = gains.getBlue() / gAvg;
                        gotWb = true;
                    }
                }
            }
        }

        // Sensor-to-sRGB 3x3 matrix: prefer official DNG ForwardMatrix/ColorTransform -> XYZ -> sRGB,
        // fallback to CaptureResult.COLOR_CORRECTION_TRANSFORM.
        float[] ccm = computeSensorToSrgbMatrix(chars, result);

        // Noise profile (S = shot noise slope, O = read noise offset)
        float[] noiseS = new float[] {1e-4f, 1e-4f, 1e-4f, 1e-4f};
        float[] noiseO = new float[] {1e-6f, 1e-6f, 1e-6f, 1e-6f};
        if (result != null) {
            Pair<Double, Double>[] np = result.get(CaptureResult.SENSOR_NOISE_PROFILE);
            if (np != null && np.length > 0) {
                for (int i = 0; i < 4; i++) {
                    Pair<Double, Double> p = np[Math.min(i, np.length - 1)];
                    if (p != null && p.first != null && p.second != null) {
                        noiseS[i] = Math.max(1e-7f, p.first.floatValue());
                        noiseO[i] = Math.max(1e-8f, p.second.floatValue());
                    }
                }
            }
        }

        // Lens shading map
        float[] lscArr = null;
        int lscW = 0;
        int lscH = 0;
        if (result != null) {
            LensShadingMap lsc = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP);
            if (lsc != null && lsc.getColumnCount() > 1 && lsc.getRowCount() > 1) {
                lscW = lsc.getColumnCount();
                lscH = lsc.getRowCount();
                lscArr = new float[lscW * lscH * 4];
                lsc.copyGainFactors(lscArr, 0);
            }
        }

        int iso = 100;
        long expNs = 10_000_000L;
        float aperture = 1.88f;
        float focalLen = 5.56f;
        float postRawBoost = 1.0f;
        if (result != null) {
            Integer isoObj = result.get(CaptureResult.SENSOR_SENSITIVITY);
            if (isoObj != null && isoObj > 0) iso = isoObj;
            Long expObj = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            if (expObj != null && expObj > 0) expNs = expObj;
            Float apObj = result.get(CaptureResult.LENS_APERTURE);
            if (apObj != null && apObj > 0f) aperture = apObj;
            Float flObj = result.get(CaptureResult.LENS_FOCAL_LENGTH);
            if (flObj != null && flObj > 0f) focalLen = flObj;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                Integer boostObj = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST);
                if (boostObj != null && boostObj > 0) {
                    postRawBoost = Math.max(0.5f, Math.min(8.0f, boostObj / 100.0f));
                }
            }
        }

        float digitalCrop = 1.0f;
        if (result != null) {
            float requestedZoom = 1.0f;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Float zr = result.get(CaptureResult.CONTROL_ZOOM_RATIO);
                if (zr != null && zr > 0f) {
                    requestedZoom = zr;
                }
            }
            if (requestedZoom == 1.0f) {
                android.graphics.Rect active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                android.graphics.Rect crop = result.get(CaptureResult.SCALER_CROP_REGION);
                if (active != null && crop != null && crop.width() > 0 && active.width() > crop.width()) {
                    requestedZoom = (float) active.width() / (float) crop.width();
                }
            }
            // Determine the optical zoom factor of the actual physical sensor that delivered RAW_SENSOR
            float sensorOpticalZoom = 1.0f;
            float[] baseFls = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            float baseFl = (baseFls != null && baseFls.length > 0 && baseFls[0] > 0f) ? baseFls[0] : 5.56f;
            if (focalLen < baseFl * 0.60f) {
                sensorOpticalZoom = 0.6f; // Ultrawide physical sensor
            } else if (focalLen > baseFl * 1.80f) {
                sensorOpticalZoom = 3.0f; // Telephoto 3x physical sensor
            }
            if (requestedZoom > sensorOpticalZoom * 1.03f) {
                digitalCrop = Math.max(1.0f, Math.min(100.0f, requestedZoom / sensorOpticalZoom));
            }
            android.util.Log.i("UltraRawMetadata", "ULTRA_RAW_ZOOM requested=" + requestedZoom + "x focal=" + focalLen
                    + "mm (base=" + baseFl + "mm) sensorOpt=" + sensorOpticalZoom
                    + "x -> digitalCrop=" + digitalCrop + "x");
        }

        return new UltraRawMetadata(
                width, height, cfa, black, white, wb, ccm,
                noiseS, noiseO, lscArr, lscW, lscH,
                iso, expNs, aperture, focalLen, jpegOrientation, postRawBoost, digitalCrop);
    }

    @RequiresApi(api = Build.VERSION_CODES.LOLLIPOP)
    private static float[] computeSensorToSrgbMatrix(CameraCharacteristics chars, CaptureResult result) {
        // Exact DNG XYZ (D50) -> Bradford D50-to-D65 -> linear sRGB matrix
        // (eliminates warm/muddy D50 cast on clouds & whites, giving clean Sony-style neutral white)
        final float[] xyzD50ToSrgb = new float[] {
                 3.1338561f, -1.6168667f, -0.4906146f,
                -0.9787684f,  1.9161415f,  0.0334540f,
                 0.0719453f, -0.2289914f,  1.4052427f
        };

        // Try ForwardMatrix2 (D65) or ForwardMatrix1 first (directly maps WB'd camera RGB -> XYZ D50)
        ColorSpaceTransform fm = chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2);
        if (fm == null) {
            fm = chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1);
        }
        if (fm != null) {
            float[] fmArr = toFloat3x3(fm);
            if (isValidMatrix(fmArr)) {
                return normalizeRowsToOne(mul3x3(xyzD50ToSrgb, fmArr));
            }
        }

        // Next try CaptureResult.COLOR_CORRECTION_TRANSFORM.
        // NOTE: this matrix maps (WB'd) camera RGB -> XYZ (D50), NOT directly to sRGB. Using it
        // verbatim as sensorToSrgb (as the old code did) gives a strong magenta/purple cast on
        // cameras that lack SENSOR_FORWARD_MATRIX (typical of front sensors). Convert through the
        // same XYZ(D50)->sRGB matrix as the forward-matrix path.
        if (result != null) {
            ColorSpaceTransform cct = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
            if (cct != null) {
                float[] cctArr = toFloat3x3(cct);
                if (isValidMatrix(cctArr)) {
                    return normalizeRowsToOne(mul3x3(xyzD50ToSrgb, cctArr));
                }
            }
        }

        // Next try inverting SENSOR_COLOR_TRANSFORM2 / 1 (XYZ D50 -> Camera)
        ColorSpaceTransform ct = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2);
        if (ct == null) {
            ct = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1);
        }
        if (ct != null) {
            float[] ctArr = toFloat3x3(ct);
            float[] inv = invert3x3(ctArr);
            if (inv != null && isValidMatrix(inv)) {
                return normalizeRowsToOne(mul3x3(xyzD50ToSrgb, inv));
            }
        }

        return new float[] {
                1f, 0f, 0f,
                0f, 1f, 0f,
                0f, 0f, 1f
        };
    }

    @RequiresApi(api = Build.VERSION_CODES.LOLLIPOP)
    private static float[] toFloat3x3(ColorSpaceTransform t) {
        float[] m = new float[9];
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) {
                Rational rat = t.getElement(c, r);
                m[r * 3 + c] = rat != null ? rat.floatValue() : (r == c ? 1f : 0f);
            }
        }
        return m;
    }

    private static boolean isValidMatrix(float[] m) {
        if (m == null || m.length != 9) return false;
        float sumAbs = 0f;
        for (float v : m) {
            if (Float.isNaN(v) || Float.isInfinite(v)) return false;
            sumAbs += Math.abs(v);
        }
        return sumAbs > 0.1f;
    }

    private static float[] mul3x3(float[] a, float[] b) {
        float[] out = new float[9];
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) {
                out[r * 3 + c] = a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c];
            }
        }
        return out;
    }

    private static float[] invert3x3(float[] m) {
        float a = m[0], b = m[1], c = m[2];
        float d = m[3], e = m[4], f = m[5];
        float g = m[6], h = m[7], i = m[8];
        float det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g);
        if (Math.abs(det) < 1e-6f) return null;
        float invDet = 1f / det;
        return new float[] {
                (e * i - f * h) * invDet, (c * h - b * i) * invDet, (b * f - c * e) * invDet,
                (f * g - d * i) * invDet, (a * i - c * g) * invDet, (c * d - a * f) * invDet,
                (d * h - e * g) * invDet, (b * g - a * h) * invDet, (a * e - b * d) * invDet
        };
    }

    private static float[] normalizeRowsToOne(float[] m) {
        float[] out = new float[9];
        for (int r = 0; r < 3; r++) {
            float rowSum = m[r * 3] + m[r * 3 + 1] + m[r * 3 + 2];
            float inv = Math.abs(rowSum) > 1e-4f ? (1.0f / rowSum) : 1.0f;
            out[r * 3] = m[r * 3] * inv;
            out[r * 3 + 1] = m[r * 3 + 1] * inv;
            out[r * 3 + 2] = m[r * 3 + 2] * inv;
        }
        return out;
    }
}
