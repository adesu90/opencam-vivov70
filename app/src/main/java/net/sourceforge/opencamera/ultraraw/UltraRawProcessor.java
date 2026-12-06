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

    public static int colorProfileFromPreference(String prefValue) {
        if (prefValue == null) return COLOR_PROFILE_SONY_STANDARD;
        switch (prefValue) {
            case "a6000_vivid":
                return COLOR_PROFILE_A6000_VIVID;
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
                outTimingsMs);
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
        if (!nativeLoaded || bitmap == null || bitmap.isRecycled() || !bitmap.isMutable()
                || subjectMask == null || skinMask == null || faceMask == null) {
            return 0f;
        }
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        int[] pixels = new int[w * h];
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
        float fillEv = nativeApplyNpuNaturalRefinement(
                pixels, w, h, subjectMask, skinMask, faceMask, maskW, maskH, colorProfile);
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
            double[] outTimingsMs);
    private static native int[] nativeCropUpscaleLanczos3(
            int[] srcArgb, int srcW, int srcH,
            int cropX, int cropY, int cropW, int cropH,
            int dstW, int dstH);
    private static native float nativeApplyNpuNaturalRefinement(
            int[] argbPixels, int width, int height,
            byte[] subjectMask, byte[] skinMask, byte[] faceMask, int maskW, int maskH,
            int colorProfile);
    private static native void nativeApplyIphoneJpegLook(
            int[] argbPixels, int width, int height);
    private static native void nativeReleaseBatch(long handle);
}
