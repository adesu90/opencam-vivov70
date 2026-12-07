package net.sourceforge.opencamera.ultraraw;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.os.Build;
import android.util.Log;

import org.tensorflow.lite.DataType;
import org.tensorflow.lite.Delegate;
import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.Tensor;
import org.tensorflow.lite.nnapi.NnApiDelegate;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;

import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;

/**
 * Qualcomm AI Hub On-Demand Image Restoration Engine:
 *   1. NAFNet-DeBlur (TFLite w8a8 INT8, 69.3 MB, NNAPI Hexagon NPU):
 *        Runs on-demand ONLY for high zoom (>= 6x) or slow shutter (>= 1/30s) motion blur recovery.
 *   2. NAFNet-DeNoise (ONNX w8a16, ONNX Runtime + NNAPI EP):
 *        Runs on-demand ONLY for night / high-ISO (>= 800) noise cleanup.
 *
 * Neither model is loaded into memory until its trigger condition is actually met.
 */
public final class NpuRestorationEngine {
    private static final String TAG = "NpuRestore";
    private static final String DEBLUR_ASSET = "models/nafnet_deblur_w8a8.tflite";
    private static final String DENOISE_ASSET_DIR = "models/nafnet_denoise";

    private static final Object DEBLUR_LOCK = new Object();
    private static Interpreter deblurInterp = null;
    private static Delegate deblurDelegate = null;
    private static String deblurDelegateName = "NONE";
    private static boolean deblurInitAttempted = false;

    private static final Object DENOISE_LOCK = new Object();
    private static OrtEnvironment ortEnv = null;
    private static OrtSession denoiseSession = null;
    private static String denoiseProvider = "NONE";
    private static String denoiseInputName = null;
    private static int denoiseInC = 3, denoiseInH = 256, denoiseInW = 256;
    private static boolean denoiseIsNchw = true;
    private static boolean denoiseInitAttempted = false;

    private NpuRestorationEngine() {}

    // ---------------------------------------------------------------- 1. NAFNet-DeBlur (TFLite w8a8)

    private static MappedByteBuffer loadAssetMmap(Context context, String assetPath) {
        try (AssetFileDescriptor afd = context.getAssets().openFd(assetPath);
             FileInputStream fis = new FileInputStream(afd.getFileDescriptor())) {
            FileChannel fc = fis.getChannel();
            return fc.map(FileChannel.MapMode.READ_ONLY, afd.getStartOffset(), afd.getDeclaredLength());
        } catch (Throwable e) {
            Log.w(TAG, "Unable to mmap " + assetPath + ": " + e.getMessage());
            return null;
        }
    }

    private static void ensureDeblurInit(Context context) {
        if (deblurInitAttempted) return;
        deblurInitAttempted = true;
        MappedByteBuffer buf = loadAssetMmap(context.getApplicationContext(), DEBLUR_ASSET);
        if (buf == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                NnApiDelegate.Options nnOpts = new NnApiDelegate.Options();
                nnOpts.setExecutionPreference(NnApiDelegate.Options.EXECUTION_PREFERENCE_SUSTAINED_SPEED);
                nnOpts.setAllowFp16(true);
                nnOpts.setUseNnapiCpu(false);
                NnApiDelegate nn = new NnApiDelegate(nnOpts);
                Interpreter.Options opts = new Interpreter.Options();
                opts.addDelegate(nn);
                opts.setNumThreads(4);
                deblurInterp = new Interpreter(buf, opts);
                deblurDelegate = nn;
                deblurDelegateName = "NNAPI_NPU";
                Log.i(TAG, "NAFNET_DEBLUR ready on NNAPI_NPU in="
                        + Arrays.toString(deblurInterp.getInputTensor(0).shape())
                        + " (" + deblurInterp.getInputTensor(0).dataType() + ")");
                return;
            } catch (Throwable nnErr) {
                Log.w(TAG, "NAFNet-DeBlur NNAPI fallback to XNNPACK_CPU: " + nnErr.getMessage());
            }
        }
        try {
            Interpreter.Options cpuOpts = new Interpreter.Options();
            cpuOpts.setNumThreads(4);
            cpuOpts.setUseXNNPACK(true);
            deblurInterp = new Interpreter(buf, cpuOpts);
            deblurDelegate = null;
            deblurDelegateName = "XNNPACK_CPU";
            Log.i(TAG, "NAFNET_DEBLUR ready on XNNPACK_CPU in="
                    + Arrays.toString(deblurInterp.getInputTensor(0).shape()));
        } catch (Throwable e) {
            Log.e(TAG, "NAFNet-DeBlur init failed: " + e.getMessage());
        }
    }

    /**
     * On-demand NAFNet-DeBlur (Qualcomm AI Hub w8a8) for high zoom (>= 6x) or slow shutter (>= 1/30s).
     */
    public static boolean deblurIfNeeded(Context context, Bitmap bitmap, float totalCropFactor, long exposureTimeNs) {
        // Disabled: on this device the model runs on the CPU (~38 s for one photo) and it works on a
        // 1920x720 rescale of the frame (wrong aspect) that is upscaled back, which loses detail.
        // Shake blur is already handled by the multi-frame merge (blurry frames are rejected).
        // Re-enable only with full-resolution tiles on a real NPU path.
        final boolean deblurEnabled = false;
        boolean trigger = deblurEnabled && ((totalCropFactor >= 6.0f) || (exposureTimeNs >= 33_000_000L));
        if (!trigger || context == null || bitmap == null || bitmap.isRecycled() || !bitmap.isMutable()) {
            return false;
        }
        synchronized (DEBLUR_LOCK) {
            ensureDeblurInit(context);
            if (deblurInterp == null) return false;

            Bitmap workBmp = null;
            Bitmap outFull = null;
            try {
                final long t0 = System.nanoTime();
                Tensor inT = deblurInterp.getInputTensor(0);
                Tensor outT = deblurInterp.getOutputTensor(0);
                int[] inShape = inT.shape(); // [1, 360, 640, 3]
                int tileH = inShape[1], tileW = inShape[2];
                boolean u8In = (inT.dataType() == DataType.UINT8);
                boolean u8Out = (outT.dataType() == DataType.UINT8);

                int W = bitmap.getWidth(), H = bitmap.getHeight();
                // Clean 2x3 / 3x2 grid (~1280x1080 or 1920x720) to keep NPU time snappy
                int gridX = (W >= H) ? 3 : 2;
                int gridY = (W >= H) ? 2 : 3;
                int procW = gridX * tileW;
                int procH = gridY * tileH;

                workBmp = Bitmap.createScaledBitmap(bitmap, procW, procH, true);
                int[] srcPx = new int[procW * procH];
                workBmp.getPixels(srcPx, 0, procW, 0, 0, procW, procH);

                int[] dstPx = new int[procW * procH];
                ByteBuffer inBuf = ByteBuffer.allocateDirect(tileW * tileH * 3 * (u8In ? 1 : 4)).order(ByteOrder.nativeOrder());
                ByteBuffer outBuf = ByteBuffer.allocateDirect(tileW * tileH * 3 * (u8Out ? 1 : 4)).order(ByteOrder.nativeOrder());
                final float inv255 = 1.0f / 255.0f;

                for (int ty = 0; ty < gridY; ty++) {
                    for (int tx = 0; tx < gridX; tx++) {
                        inBuf.rewind();
                        int sx0 = tx * tileW, sy0 = ty * tileH;
                        for (int y = 0; y < tileH; y++) {
                            int row = (sy0 + y) * procW + sx0;
                            for (int x = 0; x < tileW; x++) {
                                int p = srcPx[row + x];
                                if (u8In) {
                                    inBuf.put((byte) ((p >> 16) & 0xFF));
                                    inBuf.put((byte) ((p >> 8) & 0xFF));
                                    inBuf.put((byte) (p & 0xFF));
                                } else {
                                    inBuf.putFloat(((p >> 16) & 0xFF) * inv255);
                                    inBuf.putFloat(((p >> 8) & 0xFF) * inv255);
                                    inBuf.putFloat((p & 0xFF) * inv255);
                                }
                            }
                        }
                        inBuf.rewind();
                        outBuf.rewind();
                        deblurInterp.run(inBuf, outBuf);
                        outBuf.rewind();

                        for (int y = 0; y < tileH; y++) {
                            int row = (sy0 + y) * procW + sx0;
                            for (int x = 0; x < tileW; x++) {
                                int r, g, b;
                                if (u8Out) {
                                    r = outBuf.get() & 0xFF;
                                    g = outBuf.get() & 0xFF;
                                    b = outBuf.get() & 0xFF;
                                } else {
                                    r = Math.max(0, Math.min(255, Math.round(outBuf.getFloat() * 255f)));
                                    g = Math.max(0, Math.min(255, Math.round(outBuf.getFloat() * 255f)));
                                    b = Math.max(0, Math.min(255, Math.round(outBuf.getFloat() * 255f)));
                                }
                                dstPx[row + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                            }
                        }
                    }
                }

                Bitmap dbBmp = Bitmap.createBitmap(dstPx, procW, procH, Bitmap.Config.ARGB_8888);
                outFull = Bitmap.createScaledBitmap(dbBmp, W, H, true);
                if (outFull != dbBmp) dbBmp.recycle();

                // Blend 38% NAFNet-DeBlur + 62% original (crisp motion recovery, zero ringing/AI texture)
                int[] origPx = new int[W * H];
                int[] resPx = new int[W * H];
                bitmap.getPixels(origPx, 0, W, 0, 0, W, H);
                outFull.getPixels(resPx, 0, W, 0, 0, W, H);
                for (int i = 0; i < origPx.length; i++) {
                    int a = origPx[i], b = resPx[i];
                    int r = (((a >> 16) & 0xFF) * 159 + ((b >> 16) & 0xFF) * 97) >> 8;
                    int g = (((a >> 8) & 0xFF) * 159 + ((b >> 8) & 0xFF) * 97) >> 8;
                    int bl = ((a & 0xFF) * 159 + (b & 0xFF) * 97) >> 8;
                    origPx[i] = 0xFF000000 | (r << 16) | (g << 8) | bl;
                }
                bitmap.setPixels(origPx, 0, W, 0, 0, W, H);
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                Log.i(TAG, String.format(Locale.US,
                        "NAFNET_DEBLUR [delegate=%s zoom=%.1fx exp=%.1fms grid=%dx%d time=%.1fms]",
                        deblurDelegateName, totalCropFactor, exposureTimeNs / 1e6, gridX, gridY, ms));
                return true;
            } catch (Throwable e) {
                Log.w(TAG, "NAFNet-DeBlur skipped: " + e.getMessage());
                return false;
            } finally {
                if (workBmp != null && workBmp != bitmap) workBmp.recycle();
                if (outFull != null && outFull != bitmap) outFull.recycle();
            }
        }
    }

    // ---------------------------------------------------------------- 2. NAFNet-DeNoise (ONNX w8a16)

    private static File unpackOnnxAssetDir(Context context) {
        try {
            AssetManager am = context.getAssets();
            String[] files = am.list(DENOISE_ASSET_DIR);
            if (files == null || files.length == 0) return null;
            File dstDir = new File(context.getFilesDir(), "nafnet_denoise_onnx");
            if (!dstDir.exists() && !dstDir.mkdirs()) return null;

            File onnxFile = null;
            byte[] ioBuf = new byte[65536];
            for (String fn : files) {
                File out = new File(dstDir, fn);
                if (fn.endsWith(".onnx")) onnxFile = out;
                // Copy only if missing or empty
                if (!out.exists() || out.length() == 0) {
                    try (InputStream is = am.open(DENOISE_ASSET_DIR + "/" + fn);
                         FileOutputStream fos = new FileOutputStream(out)) {
                        int n;
                        while ((n = is.read(ioBuf)) > 0) fos.write(ioBuf, 0, n);
                    }
                }
            }
            return onnxFile;
        } catch (Throwable e) {
            Log.w(TAG, "Failed to unpack NAFNet-DeNoise ONNX assets: " + e.getMessage());
            return null;
        }
    }

    private static void ensureDenoiseInit(Context context) {
        if (denoiseInitAttempted) return;
        denoiseInitAttempted = true;
        File onnxFile = unpackOnnxAssetDir(context.getApplicationContext());
        if (onnxFile == null || !onnxFile.exists()) return;
        try {
            ortEnv = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
            opts.setIntraOpNumThreads(4);
            try {
                opts.addNnapi();
                denoiseSession = ortEnv.createSession(onnxFile.getAbsolutePath(), opts);
                denoiseProvider = "ORT_NNAPI_NPU";
            } catch (Throwable nnErr) {
                Log.w(TAG, "NAFNet-DeNoise NNAPI fallback to ORT_CPU: " + nnErr.getMessage());
                OrtSession.SessionOptions cpuOpts = new OrtSession.SessionOptions();
                cpuOpts.setIntraOpNumThreads(4);
                denoiseSession = ortEnv.createSession(onnxFile.getAbsolutePath(), cpuOpts);
                denoiseProvider = "ORT_CPU";
            }
            for (String name : denoiseSession.getInputNames()) {
                denoiseInputName = name;
                NodeInfo ni = denoiseSession.getInputInfo().get(name);
                if (ni != null && ni.getInfo() instanceof TensorInfo) {
                    long[] sh = ((TensorInfo) ni.getInfo()).getShape();
                    if (sh.length == 4) {
                        if (sh[1] == 3) {
                            denoiseIsNchw = true;
                            denoiseInC = 3;
                            denoiseInH = (sh[2] > 0) ? (int) sh[2] : 256;
                            denoiseInW = (sh[3] > 0) ? (int) sh[3] : 256;
                        } else {
                            denoiseIsNchw = false;
                            denoiseInH = (sh[1] > 0) ? (int) sh[1] : 256;
                            denoiseInW = (sh[2] > 0) ? (int) sh[2] : 256;
                            denoiseInC = 3;
                        }
                    }
                    Log.i(TAG, "NAFNET_DENOISE ready on " + denoiseProvider
                            + " in=" + name + " " + Arrays.toString(sh));
                }
                break;
            }
        } catch (Throwable e) {
            Log.e(TAG, "NAFNet-DeNoise init failed: " + e.getMessage());
            denoiseSession = null;
        }
    }

    /**
     * On-demand NAFNet-DeNoise (Qualcomm AI Hub ONNX w8a16) for night / high-ISO (>= 800) scenes.
     */
    public static boolean denoiseNightIfNeeded(Context context, Bitmap bitmap, int iso) {
        if (iso < 800 || context == null || bitmap == null || bitmap.isRecycled() || !bitmap.isMutable()) {
            return false;
        }
        synchronized (DENOISE_LOCK) {
            ensureDenoiseInit(context);
            if (denoiseSession == null || ortEnv == null || denoiseInputName == null) return false;

            Bitmap workBmp = null;
            Bitmap outFull = null;
            try {
                final long t0 = System.nanoTime();
                int tileW = denoiseInW, tileH = denoiseInH;
                int W = bitmap.getWidth(), H = bitmap.getHeight();
                int gridX = Math.max(2, Math.min(4, Math.round((float) W / Math.max(256, tileW * 2))));
                int gridY = Math.max(2, Math.min(4, Math.round((float) H / Math.max(256, tileH * 2))));
                int procW = gridX * tileW;
                int procH = gridY * tileH;

                workBmp = Bitmap.createScaledBitmap(bitmap, procW, procH, true);
                int[] srcPx = new int[procW * procH];
                workBmp.getPixels(srcPx, 0, procW, 0, 0, procW, procH);
                int[] dstPx = new int[procW * procH];

                int plane = tileW * tileH;
                float[] inArr = new float[3 * plane];
                long[] shape = denoiseIsNchw
                        ? new long[]{1, 3, tileH, tileW}
                        : new long[]{1, tileH, tileW, 3};
                final float inv255 = 1.0f / 255.0f;

                for (int ty = 0; ty < gridY; ty++) {
                    for (int tx = 0; tx < gridX; tx++) {
                        int sx0 = tx * tileW, sy0 = ty * tileH;
                        if (denoiseIsNchw) {
                            int idx = 0;
                            for (int y = 0; y < tileH; y++) {
                                int row = (sy0 + y) * procW + sx0;
                                for (int x = 0; x < tileW; x++) {
                                    int p = srcPx[row + x];
                                    inArr[idx] = ((p >> 16) & 0xFF) * inv255;
                                    inArr[plane + idx] = ((p >> 8) & 0xFF) * inv255;
                                    inArr[2 * plane + idx] = (p & 0xFF) * inv255;
                                    idx++;
                                }
                            }
                        } else {
                            int idx = 0;
                            for (int y = 0; y < tileH; y++) {
                                int row = (sy0 + y) * procW + sx0;
                                for (int x = 0; x < tileW; x++) {
                                    int p = srcPx[row + x];
                                    inArr[idx++] = ((p >> 16) & 0xFF) * inv255;
                                    inArr[idx++] = ((p >> 8) & 0xFF) * inv255;
                                    inArr[idx++] = (p & 0xFF) * inv255;
                                }
                            }
                        }

                        try (OnnxTensor inTensor = OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(inArr), shape);
                             OrtSession.Result res = denoiseSession.run(Collections.singletonMap(denoiseInputName, inTensor))) {
                            OnnxTensor outTensor = (OnnxTensor) res.get(0);
                            FloatBuffer fb = outTensor.getFloatBuffer();
                            if (denoiseIsNchw) {
                                int idx = 0;
                                for (int y = 0; y < tileH; y++) {
                                    int row = (sy0 + y) * procW + sx0;
                                    for (int x = 0; x < tileW; x++) {
                                        int r = Math.max(0, Math.min(255, Math.round(fb.get(idx) * 255f)));
                                        int g = Math.max(0, Math.min(255, Math.round(fb.get(plane + idx) * 255f)));
                                        int b = Math.max(0, Math.min(255, Math.round(fb.get(2 * plane + idx) * 255f)));
                                        dstPx[row + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                                        idx++;
                                    }
                                }
                            } else {
                                int idx = 0;
                                for (int y = 0; y < tileH; y++) {
                                    int row = (sy0 + y) * procW + sx0;
                                    for (int x = 0; x < tileW; x++) {
                                        int r = Math.max(0, Math.min(255, Math.round(fb.get(idx++) * 255f)));
                                        int g = Math.max(0, Math.min(255, Math.round(fb.get(idx++) * 255f)));
                                        int b = Math.max(0, Math.min(255, Math.round(fb.get(idx++) * 255f)));
                                        dstPx[row + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                                    }
                                }
                            }
                        }
                    }
                }

                Bitmap dnBmp = Bitmap.createBitmap(dstPx, procW, procH, Bitmap.Config.ARGB_8888);
                outFull = Bitmap.createScaledBitmap(dnBmp, W, H, true);
                if (outFull != dnBmp) dnBmp.recycle();

                // Scale blend strength smoothly with ISO: ISO 800 -> 35%, ISO 3200 -> 55%
                float strength = 0.35f + 0.20f * Math.max(0f, Math.min(1f, (iso - 800f) / 2400f));
                int wDn = Math.round(strength * 256f);
                int wOrig = 256 - wDn;

                int[] origPx = new int[W * H];
                int[] resPx = new int[W * H];
                bitmap.getPixels(origPx, 0, W, 0, 0, W, H);
                outFull.getPixels(resPx, 0, W, 0, 0, W, H);
                for (int i = 0; i < origPx.length; i++) {
                    int a = origPx[i], b = resPx[i];
                    int r = (((a >> 16) & 0xFF) * wOrig + ((b >> 16) & 0xFF) * wDn) >> 8;
                    int g = (((a >> 8) & 0xFF) * wOrig + ((b >> 8) & 0xFF) * wDn) >> 8;
                    int bl = ((a & 0xFF) * wOrig + (b & 0xFF) * wDn) >> 8;
                    origPx[i] = 0xFF000000 | (r << 16) | (g << 8) | bl;
                }
                bitmap.setPixels(origPx, 0, W, 0, 0, W, H);
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                Log.i(TAG, String.format(Locale.US,
                        "NAFNET_DENOISE [ep=%s iso=%d blend=%.0f%% grid=%dx%d time=%.1fms]",
                        denoiseProvider, iso, strength * 100f, gridX, gridY, ms));
                return true;
            } catch (Throwable e) {
                Log.w(TAG, "NAFNet-DeNoise skipped: " + e.getMessage());
                return false;
            } finally {
                if (workBmp != null && workBmp != bitmap) workBmp.recycle();
                if (outFull != null && outFull != bitmap) outFull.recycle();
            }
        }
    }
}
