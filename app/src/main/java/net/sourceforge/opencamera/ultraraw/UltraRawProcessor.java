package net.sourceforge.opencamera.ultraraw;

import android.graphics.Bitmap;
import android.util.Log;

import java.nio.ByteBuffer;

/**
 * JNI wrapper for libultraraw.so — Multi-frame Computational RAW alignment, robust pre-demosaic
 * Bayer merging, Hamilton-Adams demosaicing, anti-halo optical edge restoration, and filmic tone mapping.
 */
public final class UltraRawProcessor {
    private static final String TAG = "UltraRawProcessor";
    private static volatile boolean nativeLoaded = false;
    private static volatile boolean loadAttempted = false;

    public static synchronized boolean ensureNativeLoaded() {
        if (loadAttempted) {
            return nativeLoaded;
        }
        loadAttempted = true;
        try {
            System.loadLibrary("ultraraw");
            nativeLoaded = true;
            Log.i(TAG, "Loaded libultraraw.so successfully");
        } catch (UnsatisfiedLinkError e) {
            Log.e(TAG, "Failed to load libultraraw.so: " + e.getMessage());
            nativeLoaded = false;
        }
        return nativeLoaded;
    }

    public static long createBatch(int width, int height, int cfaPattern, int expectedFrames) {
        if (!ensureNativeLoaded()) return 0L;
        return nativeCreateBatch(width, height, cfaPattern, expectedFrames);
    }

    public static boolean addRawFrame(long handle, ByteBuffer directBuffer, int rowStrideBytes) {
        return addRawFrame(handle, directBuffer, rowStrideBytes, 0L, 0, 0.0f);
    }

    public static boolean addRawFrame(
            long handle,
            ByteBuffer directBuffer,
            int rowStrideBytes,
            long exposureTimeNs,
            int iso,
            float gyroRadPerSec) {
        if (handle == 0L || directBuffer == null || !nativeLoaded) return false;
        return nativeAddRawFrame(handle, directBuffer, rowStrideBytes, exposureTimeNs, iso, gyroRadPerSec);
    }

    public static int getFrameCount(long handle) {
        if (handle == 0L || !nativeLoaded) return 0;
        return nativeGetFrameCount(handle);
    }

    public static final int COLOR_PROFILE_SONY_STANDARD  = 0;
    public static final int COLOR_PROFILE_CLASSIC_CHROME = 1;
    public static final int COLOR_PROFILE_RICH_WARM      = 2;
    public static final int COLOR_PROFILE_MONOCHROME     = 3;
    public static final int COLOR_PROFILE_A6000_VIVID    = 4;
    public static final int COLOR_PROFILE_ZEISS          = 5;
    public static final int COLOR_PROFILE_IPHONE         = 6;
    public static final int COLOR_PROFILE_VIVID          = 7;

    public static int colorProfileFromPreference(String prefValue) {
        if (prefValue == null) return COLOR_PROFILE_SONY_STANDARD;
        switch (prefValue) {
            case "vivid":
                return COLOR_PROFILE_VIVID;
            case "a6000_vivid":
                return COLOR_PROFILE_SONY_STANDARD;
            case "classic_chrome":
                return COLOR_PROFILE_CLASSIC_CHROME;
            case "rich_warm":
                return COLOR_PROFILE_RICH_WARM;
            case "monochrome":
                return COLOR_PROFILE_MONOCHROME;
            case "zeiss":
                return COLOR_PROFILE_ZEISS;
            case "iphone":
                return COLOR_PROFILE_IPHONE;
            default:
                return COLOR_PROFILE_SONY_STANDARD;
        }
    }

    public static Bitmap processBatchToBitmap(long handle, UltraRawMetadata meta, double[] outTimingsMs) {
        return processBatchToBitmap(
                handle, meta, COLOR_PROFILE_SONY_STANDARD, 1,
                null, 0, null, null, null, outTimingsMs);
    }

    public static Bitmap processBatchToBitmap(
            long handle,
            UltraRawMetadata meta,
            int colorProfile,
            int zoomSrScale,
            String dngOutputPath,
            int orientationDegrees,
            String make,
            String model,
            String dateTimeOriginal,
            double[] outTimingsMs) {
        if (handle == 0L || meta == null || !nativeLoaded) return null;
        float[] daylight = new float[1];
        int[] argb = nativeProcessBatch(
                handle,
                meta.blackLevel,
                meta.whiteLevel,
                meta.wbGains,
                meta.sensorToSrgb,
                meta.noiseS,
                meta.noiseO,
                meta.lscMap,
                meta.lscWidth,
                meta.lscHeight,
                meta.iso,
                meta.exposureTimeNs,
                meta.postRawSensitivityBoost,
                colorProfile,
                zoomSrScale,
                dngOutputPath,
                orientationDegrees,
                make,
                model,
                dateTimeOriginal,
                meta.focalLength,
                meta.aperture,
                daylight,
                outTimingsMs);
        meta.daylight = daylight[0];
        if (argb == null || argb.length != meta.width * meta.height) {
            Log.e(TAG, "nativeProcessBatch returned null or mismatched pixel count");
            return null;
        }
        return Bitmap.createBitmap(argb, meta.width, meta.height, Bitmap.Config.ARGB_8888);
    }

    public static Bitmap cropAndUpscaleLanczos3(
            Bitmap src, int cropX, int cropY, int cropW, int cropH, int dstW, int dstH) {
        if (src == null || !nativeLoaded || cropW <= 0 || cropH <= 0 || dstW <= 0 || dstH <= 0) {
            return null;
        }
        int srcW = src.getWidth();
        int srcH = src.getHeight();
        int[] srcPixels = new int[srcW * srcH];
        src.getPixels(srcPixels, 0, srcW, 0, 0, srcW, srcH);
        int[] dstPixels = nativeCropUpscaleLanczos3(srcPixels, srcW, srcH, cropX, cropY, cropW, cropH, dstW, dstH);
        if (dstPixels == null || dstPixels.length != dstW * dstH) {
            return null;
        }
        return Bitmap.createBitmap(dstPixels, dstW, dstH, Bitmap.Config.ARGB_8888);
    }

    /**
     * Applies zero-texture-alteration optical fill light & true skin-tone protection
     * guided by Hexagon NPU semantic masks (subjectMask & skinMask).
     * Returns applied subject backlight fill EV (0.0 if scene was not backlit).
     */
    public static float applyNpuNaturalRefinement(
            Bitmap bitmap,
            byte[] subjectMask,
            byte[] skinMask,
            byte[] faceMask,
            int maskW,
            int maskH,
            int colorProfile) {
        return applyNpuNaturalRefinement(bitmap, subjectMask, skinMask, faceMask, maskW, maskH, colorProfile, false);
    }

    public static float applyNpuNaturalRefinement(
            Bitmap bitmap,
            byte[] subjectMask,
            byte[] skinMask,
            byte[] faceMask,
            int maskW,
            int maskH,
            int colorProfile,
            boolean isFrontSelfie) {
        if (!nativeLoaded || bitmap == null || bitmap.isRecycled() || !bitmap.isMutable()
                || subjectMask == null || skinMask == null || faceMask == null) {
            return 0f;
        }
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        int[] pixels = new int[w * h];
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
        float fillEv = nativeApplyNpuNaturalRefinement(
                pixels, w, h, subjectMask, skinMask, faceMask, maskW, maskH, colorProfile, isFrontSelfie);
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h);
        return fillEv;
    }

    /**
     * Fast native iPhone 16 Smart HDR 5 lighting & color science pass for front-camera ISP JPEGs
     * (runs before Hexagon NPU face/skin refinement for instant, corruption-free selfies).
     */
    public static boolean applyIphoneJpegLook(Bitmap bitmap) {
        if (!nativeLoaded || bitmap == null || bitmap.isRecycled() || !bitmap.isMutable()) {
            return false;
        }
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        int[] pixels = new int[w * h];
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
        nativeApplyIphoneJpegLook(pixels, w, h);
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h);
        return true;
    }

    /**
     * Applies NPU Intelligence refinements: Scene Classifier, 478-pt Face Landmarker (Eye/Iris
     * catchlight & clarity), and MiDaS 3D Depth. When neutralColorOnly=true (ZEISS mode),
     * skips color/tint shifts so authentic ZEISS color science is 100% preserved.
     */
    public static boolean applyNpuIntelligenceRefinement(
            Bitmap bitmap,
            NpuIphoneIntelligence.SceneContext scene,
            NpuIphoneIntelligence.FaceFeatures face,
            NpuIphoneIntelligence.DepthResult depth,
            boolean neutralColorOnly) {
        if (!nativeLoaded || bitmap == null || bitmap.isRecycled() || !bitmap.isMutable()) {
            return false;
        }
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        int[] pixels = new int[w * h];
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
        nativeApplyNpuIntelligenceRefinement(
                pixels, w, h,
                scene != null ? scene.foodScore : 0f,
                scene != null ? scene.flowerScore : 0f,
                scene != null ? scene.sunsetScore : 0f,
                scene != null ? scene.nightScore : 0f,
                face != null,
                face != null ? face.leftEyeX : 0f,
                face != null ? face.leftEyeY : 0f,
                face != null ? face.leftEyeR : 0f,
                face != null ? face.rightEyeX : 0f,
                face != null ? face.rightEyeY : 0f,
                face != null ? face.rightEyeR : 0f,
                face != null ? face.mouthX0 : 0f,
                face != null ? face.mouthY0 : 0f,
                face != null ? face.mouthX1 : 0f,
                face != null ? face.mouthY1 : 0f,
                depth != null ? depth.depthMap : null,
                depth != null ? depth.width : 0,
                depth != null ? depth.height : 0,
                neutralColorOnly);
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h);
        return true;
    }

    /** Builds a smooth 1/4-res ALPHA_8 Ultra HDR Gainmap for Android 14+ AMOLED HDR displays. */
    public static byte[] buildUltraHdrGainMap(Bitmap bitmap, int gw, int gh) {
        if (!nativeLoaded || bitmap == null || bitmap.isRecycled()) {
            return null;
        }
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        int[] pixels = new int[w * h];
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
        return nativeBuildUltraHdrGainMap(pixels, w, h, gw, gh);
    }

    /**
     * Applies 3D Depth-Graduated Optical Portrait Bokeh (Vogel circular disc blur + specular orb bloom
     * + foreground hair/shoulder occlusion guard) using Depth-Anything-V2 and Selfie Multiclass masks.
     */
    public static boolean applyPortraitBokeh3D(
            Bitmap bitmap,
            NpuIphoneIntelligence.DepthResult depthRes,
            NpuSemanticMasker.SemanticMasks personMasks,
            float bokehStrength) {
        if (!nativeLoaded || bitmap == null || bitmap.isRecycled() || !bitmap.isMutable()
                || depthRes == null || depthRes.depthMap == null) {
            return false;
        }
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        int[] pixels = new int[w * h];
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
        nativeApplyPortraitBokeh3D(
                pixels, w, h,
                depthRes.depthMap, depthRes.width, depthRes.height,
                personMasks != null ? personMasks.subjectMask : null,
                personMasks != null ? personMasks.hairMask : null,
                personMasks != null ? personMasks.width : 0,
                personMasks != null ? personMasks.height : 0,
                bokehStrength);
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h);
        return true;
    }

    /**
     * Multi-Frame Temporal MFNR + Edge-Preserving 5x5 YCbCr Joint-Bilateral Denoise for Front Smart HDR.
     * Aligns and averages extra 0 EV frames (ghost-rejected) to cut noise variance by up to 4x (-6 dB),
     * then cleans residual chroma blotches and flat-wall grain while preserving eye/lash/hair sharpness.
     */
    /**
     * Front selfie structure sharpening: soft-cored fine unsharp mask (sigma 1) plus mid-scale
     * local contrast (sigma ~4), luma only, clamped against halos. Makes lashes, brows, pores and
     * stubble crisp without bringing back noise on flat skin.
     */
    /**
     * Vivid look: vivo Gallery colour and local tone on the Sony rendering, applied to the final image.
     * masks (may be null) tells where human skin is, which gets its own colour.
     */
    public static boolean applyVividLook(Bitmap bitmap, int iso, boolean darkScene, float daylight,
                                         NpuSemanticMasker.SemanticMasks masks) {
        if (!nativeLoaded || bitmap == null || bitmap.isRecycled() || !bitmap.isMutable()) {
            return false;
        }
        return nativeApplyVividLook(bitmap, iso, darkScene, daylight,
                masks != null ? masks.skinMask : null, masks != null ? masks.width : 0, masks != null ? masks.height : 0);
    }

    /** Area average of a photo as planar RGB (0..255), w x h; null when that is not possible. */
    static float[] shrink(Bitmap bitmap, int w, int h) {
        return nativeLoaded && bitmap != null && !bitmap.isRecycled() ? nativeShrink(bitmap, w, h) : null;
    }

    /** Puts the network's output for shrink(bitmap, w, h) back into the photo. */
    static boolean applyDenoised(Bitmap bitmap, float[] low, float[] clean, int w, int h,
                                 boolean darkScene, boolean longerExposure, boolean keepColour) {
        return nativeLoaded && nativeApplyDenoised(bitmap, low, clean, w, h, darkScene, longerExposure, keepColour);
    }

    public static boolean sharpenFrontStructure(Bitmap bitmap) {
        if (!nativeLoaded || bitmap == null || bitmap.isRecycled() || !bitmap.isMutable()) {
            return false;
        }
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        int[] pixels = new int[w * h];
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
        nativeSharpenFrontStructure(pixels, w, h, 0.65f, 2.0f, 0.20f);
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h);
        return true;
    }

    public static boolean denoiseFrontBurst(Bitmap baseBitmap, java.util.List<Bitmap> extraBaseBitmaps) {
        if (!nativeLoaded || baseBitmap == null || baseBitmap.isRecycled() || !baseBitmap.isMutable()) {
            return false;
        }
        int w = baseBitmap.getWidth();
        int h = baseBitmap.getHeight();
        int[] basePx = new int[w * h];
        baseBitmap.getPixels(basePx, 0, w, 0, 0, w, h);

        int[][] extraPx = null;
        if (extraBaseBitmaps != null && !extraBaseBitmaps.isEmpty()) {
            java.util.ArrayList<int[]> valid = new java.util.ArrayList<>(extraBaseBitmaps.size());
            for (Bitmap eb : extraBaseBitmaps) {
                if (eb != null && !eb.isRecycled() && eb.getWidth() == w && eb.getHeight() == h) {
                    int[] px = new int[w * h];
                    eb.getPixels(px, 0, w, 0, 0, w, h);
                    valid.add(px);
                }
            }
            if (!valid.isEmpty()) {
                extraPx = valid.toArray(new int[0][]);
            }
        }
        nativeDenoiseFrontBurst(basePx, extraPx, w, h);
        baseBitmap.setPixels(basePx, 0, w, 0, 0, w, h);
        return true;
    }

    /**
     * Zero-ghosting Highlight-Only Front HDR Fusion: keeps 100% of the base (0 EV) frame on faces,
     * eyes, and midtones, and cleanly blends unclipped highlights (screens, windows, clouds) from
     * the dark (-2 EV) bracket frame.
     */
    public static boolean fuseFrontHdrJpeg(Bitmap baseBitmap, Bitmap darkBitmap) {
        if (!nativeLoaded || baseBitmap == null || darkBitmap == null
                || baseBitmap.isRecycled() || darkBitmap.isRecycled() || !baseBitmap.isMutable()) {
            return false;
        }
        int w = baseBitmap.getWidth();
        int h = baseBitmap.getHeight();
        if (darkBitmap.getWidth() != w || darkBitmap.getHeight() != h) {
            return false;
        }
        int[] basePx = new int[w * h];
        int[] darkPx = new int[w * h];
        baseBitmap.getPixels(basePx, 0, w, 0, 0, w, h);
        darkBitmap.getPixels(darkPx, 0, w, 0, 0, w, h);
        nativeFuseFrontHdrJpeg(basePx, darkPx, w, h);
        baseBitmap.setPixels(basePx, 0, w, 0, 0, w, h);
        return true;
    }

    public static void releaseBatch(long handle) {
        if (handle == 0L || !nativeLoaded) return;
        nativeReleaseBatch(handle);
    }

    private static native long nativeCreateBatch(int width, int height, int cfaPattern, int expectedFrames);
    private static native boolean nativeAddRawFrame(
            long handle,
            ByteBuffer rawDirectBuffer,
            int rowStrideBytes,
            long exposureTimeNs,
            int iso,
            float gyroRadPerSec);
    private static native int nativeGetFrameCount(long handle);
    private static native int[] nativeProcessBatch(
            long handle,
            float[] blackLevel,
            float whiteLevel,
            float[] wbGains,
            float[] ccm,
            float[] noiseS,
            float[] noiseO,
            float[] lscMap,
            int lscWidth,
            int lscHeight,
            int iso,
            long exposureTimeNs,
            float postRawSensitivityBoost,
            int colorProfile,
            int zoomSrScale,
            String dngOutputPath,
            int orientationDegrees,
            String make,
            String model,
            String dateTimeOriginal,
            float focalLengthMm,
            float fNumber,
            float[] outDaylight,
            double[] outTimingsMs);
    private static native int[] nativeCropUpscaleLanczos3(
            int[] srcArgb, int srcW, int srcH,
            int cropX, int cropY, int cropW, int cropH,
            int dstW, int dstH);
    private static native float nativeApplyNpuNaturalRefinement(
            int[] argbPixels, int width, int height,
            byte[] subjectMask, byte[] skinMask, byte[] faceMask, int maskW, int maskH,
            int colorProfile, boolean isFrontSelfie);
    private static native void nativeApplyIphoneJpegLook(
            int[] argbPixels, int width, int height);
    private static native void nativeApplyNpuIntelligenceRefinement(
            int[] argbPixels, int width, int height,
            float foodScore, float flowerScore, float sunsetScore, float nightScore,
            boolean hasFaceFeatures,
            float lEx, float lEy, float lEr,
            float rEx, float rEy, float rEr,
            float mX0, float mY0, float mX1, float mY1,
            byte[] depthMap, int depthW, int depthH,
            boolean neutralColorOnly);
    private static native byte[] nativeBuildUltraHdrGainMap(
            int[] argbPixels, int width, int height, int gw, int gh);
    private static native void nativeApplyPortraitBokeh3D(
            int[] argbPixels, int width, int height,
            byte[] depthMap, int depthW, int depthH,
            byte[] subjectMask, byte[] hairMask, int maskW, int maskH,
            float bokehStrength);
    private static native boolean nativeApplyVividLook(Bitmap bitmap, int iso, boolean darkScene, float daylight,
                                                       byte[] skinMask, int skinWidth, int skinHeight);
    private static native float[] nativeShrink(Bitmap bitmap, int w, int h);
    private static native boolean nativeApplyDenoised(Bitmap bitmap, float[] low, float[] clean, int w, int h,
                                                      boolean darkScene, boolean longerExposure, boolean keepColour);
    private static native void nativeSharpenFrontStructure(
            int[] argbPixels, int width, int height, float fineAmount, float coring, float clarity);
    private static native void nativeDenoiseFrontBurst(
            int[] baseArgb,
            int[][] extraBaseArgbs,
            int width,
            int height);

    private static native void nativeFuseFrontHdrJpeg(
            int[] baseArgb, int[] darkArgb, int width, int height);
    private static native void nativeReleaseBatch(long handle);
    private static native void nativeSetDebugCapture(boolean on, String dir);
    private static native int[] nativeGetDebugBuffer(int which);

    /** Debug only: capture the after-CCM and before-colour-profile images during the next process. */
    public static void setDebugCapture(boolean on) {
        setDebugCapture(on, null);
    }

    /** dir: when non-null, the pre-tone linear image and tone stats are also written there. */
    public static void setDebugCapture(boolean on, String dir) {
        if (nativeLoaded) nativeSetDebugCapture(on, dir);
    }

    /** which: 0 = after CCM (plain sRGB, no tone curve), 1 = before the colour profile. */
    public static Bitmap getDebugBitmap(int which, int width, int height) {
        if (!nativeLoaded) return null;
        int[] px = nativeGetDebugBuffer(which);
        if (px == null || px.length != width * height) return null;
        return Bitmap.createBitmap(px, width, height, Bitmap.Config.ARGB_8888);
    }
}
