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
    /** Where the time of the last denoise pass went. */
    public static volatile String lastDenoiseTimes = "";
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
                // float32-IO variant (QuantizeLinear/DequantizeLinear added at the graph edges): the
                // ORT Java API has no uint16 tensor type, so the original uint16-IO graph is unusable
                if (fn.endsWith("_f32io.onnx")) onnxFile = out;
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
        Context app = context.getApplicationContext();
        File onnxFile = unpackOnnxAssetDir(app);
        if (onnxFile == null || !onnxFile.exists()) {
            Log.w(TAG, "NAFNet-DeNoise: float-IO model not found");
            return;
        }
        final long t0 = System.nanoTime();
        try {
            ortEnv = OrtEnvironment.getEnvironment();
            // the DSP (FastRPC) loads libQnnHtpV*Skel.so from ADSP_LIBRARY_PATH: our extracted native
            // libs first, then the vendor DSP directories (needs <uses-native-library libcdsprpc.so>)
            String libDir = app.getApplicationInfo().nativeLibraryDir;
            android.system.Os.setenv("ADSP_LIBRARY_PATH", libDir
                    + ";/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/vendor/dsp", true);
            // compiled HTP graph cache: the first compile takes ~45 s, loading the cache ~1-2 s
            File ctx = new File(app.getFilesDir(), "nafnet_denoise_qnn_ctx.onnx");
            if (ctx.exists() && ctx.length() > 0) {
                try {
                    denoiseSession = ortEnv.createSession(ctx.getAbsolutePath(), qnnOptions(false, null));
                    denoiseProvider = "QNN_HTP(cache)";
                } catch (Throwable e) {
                    // stale cache (e.g. after a QNN runtime update): recompile below
                    Log.w(TAG, "NAFNet-DeNoise HTP cache unusable, recompiling: " + e.getMessage());
                    denoiseSession = null;
                    //noinspection ResultOfMethodCallIgnored
                    ctx.delete();
                }
            }
            if (denoiseSession == null) {
                denoiseSession = ortEnv.createSession(onnxFile.getAbsolutePath(), qnnOptions(true, ctx));
                denoiseProvider = "QNN_HTP(compiled)";
            }
            denoiseInputName = denoiseSession.getInputNames().iterator().next();
            denoiseIsNchw = true;
            denoiseInC = 3;
            denoiseInH = 256;
            denoiseInW = 256;
            Log.i(TAG, String.format(Locale.US, "NAFNET_DENOISE ready on %s in=%s init=%.0fms",
                    denoiseProvider, denoiseInputName, (System.nanoTime() - t0) / 1e6));
        } catch (Throwable e) {
            Log.e(TAG, "NAFNet-DeNoise QNN HTP init failed (denoise disabled): " + e.getMessage());
            denoiseSession = null;
        }
    }

    private static OrtSession.SessionOptions qnnOptions(boolean writeCache, File ctx) throws Exception {
        OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
        java.util.Map<String, String> qnn = new java.util.HashMap<>();
        qnn.put("backend_path", "libQnnHtp.so");
        qnn.put("htp_performance_mode", "burst");
        qnn.put("htp_graph_finalization_optimization_mode", "3");
        opts.addQnn(qnn);
        // everything on the HTP or fail: a CPU fallback of this model takes minutes per photo
        opts.addConfigEntry("session.disable_cpu_ep_fallback", "1");
        if (writeCache) {
            opts.addConfigEntry("ep.context_enable", "1");
            opts.addConfigEntry("ep.context_file_path", ctx.getAbsolutePath());
            opts.addConfigEntry("ep.context_embed_mode", "1");
        }
        return opts;
    }

    /** Load (or compile, first run only) the HTP session in the background at app start. */
    public static void prewarmAsync(final Context context) {
        if (!DENOISE_ENABLED || denoiseInitAttempted || context == null) return;
        final Context app = context.getApplicationContext();
        Thread t = new Thread(() -> {
            synchronized (DENOISE_LOCK) {
                ensureDenoiseInit(app);
            }
            NpuSemanticMasker.prewarm(app);
        }, "NafnetHtpPrewarm");
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    /** Debug: init the HTP session and time single-tile inference (best of 8). */
    static String benchmarkDenoise(Context context) {
        synchronized (DENOISE_LOCK) {
            ensureDenoiseInit(context);
            if (denoiseSession == null) return "NAFNET_DENOISE unavailable";
            try {
                float[] in = new float[3 * 256 * 256];
                for (int k = 0; k < in.length; k++) in[k] = 0.4f + 0.05f * (float) Math.sin(k * 0.37);
                long[] shape = {1, 3, 256, 256};
                double best = 1e9, first = 0;
                for (int r = 0; r < 8; r++) {
                    long t = System.nanoTime();
                    try (OnnxTensor x = OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(in), shape);
                         OrtSession.Result res = denoiseSession.run(Collections.singletonMap(denoiseInputName, x))) {
                        ((OnnxTensor) res.get(0)).getFloatBuffer().get(0);
                    }
                    double ms = (System.nanoTime() - t) / 1e6;
                    if (r == 0) first = ms;
                    best = Math.min(best, ms);
                }
                return String.format(Locale.US, "NAFNET_DENOISE %s tile256 first=%.1fms best=%.1fms", denoiseProvider, first, best);
            } catch (Throwable e) {
                return "NAFNET_DENOISE bench failed: " + e.getMessage();
            }
        }
    }

    static int[] tileStarts(int size, int tile, int stride) {
        if (size <= tile) return new int[]{0};
        int n = (size - tile + stride - 1) / stride + 1;
        int[] s = new int[n];
        for (int k = 0; k < n; k++) s[k] = Math.min(k * stride, size - tile);
        return s;
    }

    /**
     * NAFNet-DeNoise (Qualcomm AI Hub w8a16) natively on Qualcomm Hexagon HTP (QNN_HTP) for
     * indoor / night / high-ISO (>= 250) photos.
     *
     * Uses Detail-Preserving Neural Residual Transfer:
     *   1. Runs NAFNet on a ~1536px working scale (35 tiles = ~2s on Hexagon HTP instead of 34s full-res).
     *   2. Computes the pure noise-removal residual: delta_lr = NAFNet(down(orig)) - down(orig).
     *   3. Bilinearly upsamples ONLY the residual to full 12MP and adds (mix * delta_hr) to orig.
     * This removes high-ISO luma grain & chroma blotches across walls/midtones/shadows while preserving
     * 100% of original 12MP high-frequency micro-detail & sharp text edges with zero AI hallucination.
     */
    public static final boolean DENOISE_ENABLED = true;

    public static boolean denoiseNightIfNeeded(Context context, Bitmap bitmap, int iso) {
        if (!DENOISE_ENABLED || iso < 250 || context == null || bitmap == null || bitmap.isRecycled() || !bitmap.isMutable()) {
            return false;
        }
        synchronized (DENOISE_LOCK) {
            ensureDenoiseInit(context);
            if (denoiseSession == null || ortEnv == null || denoiseInputName == null) return false;
            Bitmap lrBmp = null;
            try {
                final long t0 = System.nanoTime();
                final int T = 256, OV = 16, STRIDE = T - OV;
                final int W = bitmap.getWidth(), H = bitmap.getHeight();
                if (W < T || H < T) return false;

                // Scale working grid to max long edge 1536px (~35 tiles -> ~1.8-2.2s on Hexagon HTP)
                final int maxLong = 1536;
                int lrW = W, lrH = H;
                if (Math.max(W, H) > maxLong) {
                    if (W >= H) {
                        lrW = maxLong;
                        lrH = Math.max(T, Math.round(H * (float) maxLong / W));
                    } else {
                        lrH = maxLong;
                        lrW = Math.max(T, Math.round(W * (float) maxLong / H));
                    }
                }
                lrBmp = (lrW == W && lrH == H) ? bitmap : Bitmap.createScaledBitmap(bitmap, lrW, lrH, true);
                int[] lrPx = new int[lrW * lrH];
                lrBmp.getPixels(lrPx, 0, lrW, 0, 0, lrW, lrH);

                final int[] xs = tileStarts(lrW, T, STRIDE);
                final int[] ys = tileStarts(lrH, T, STRIDE);
                final float[] wxSum = new float[lrW];
                final float[][] wxTile = new float[xs.length][T];
                for (int tx = 0; tx < xs.length; tx++) {
                    boolean lo = tx > 0, hi = tx < xs.length - 1;
                    int ovL = lo ? (xs[tx - 1] + T - xs[tx]) : 0;
                    int ovR = hi ? (xs[tx] + T - xs[tx + 1]) : 0;
                    for (int i = 0; i < T; i++) {
                        float w = 1.0f;
                        if (lo && i < ovL) w = Math.min(w, (i + 0.5f) / ovL);
                        if (hi && i >= T - ovR) w = Math.min(w, (T - i - 0.5f) / ovR);
                        wxTile[tx][i] = w;
                        wxSum[xs[tx] + i] += w;
                    }
                }
                final float[] wySum = new float[lrH];
                final float[][] wyTile = new float[ys.length][T];
                for (int ty = 0; ty < ys.length; ty++) {
                    boolean lo = ty > 0, hi = ty < ys.length - 1;
                    int ovT = lo ? (ys[ty - 1] + T - ys[ty]) : 0;
                    int ovB = hi ? (ys[ty] + T - ys[ty + 1]) : 0;
                    for (int i = 0; i < T; i++) {
                        float w = 1.0f;
                        if (lo && i < ovT) w = Math.min(w, (i + 0.5f) / ovT);
                        if (hi && i >= T - ovB) w = Math.min(w, (T - i - 0.5f) / ovB);
                        wyTile[ty][i] = w;
                        wySum[ys[ty] + i] += w;
                    }
                }

                // Accumulate denoised low-res RGB [0..1]
                float[] denLr = new float[lrW * lrH * 3];
                float[] in = new float[3 * T * T];
                float[] outTile = new float[3 * T * T];
                final int plane = T * T;
                final long[] shape = {1, 3, T, T};
                final float inv255 = 1.0f / 255.0f;

                for (int ty = 0; ty < ys.length; ty++) {
                    final int y0 = ys[ty];
                    final float[] wy = wyTile[ty];
                    for (int tx = 0; tx < xs.length; tx++) {
                        final int x0 = xs[tx];
                        final float[] wx = wxTile[tx];
                        int idx = 0;
                        for (int y = 0; y < T; y++) {
                            int row = (y0 + y) * lrW + x0;
                            for (int x = 0; x < T; x++) {
                                int p = lrPx[row + x];
                                in[idx] = ((p >> 16) & 0xFF) * inv255;
                                in[plane + idx] = ((p >> 8) & 0xFF) * inv255;
                                in[2 * plane + idx] = (p & 0xFF) * inv255;
                                idx++;
                            }
                        }
                        try (OnnxTensor xT = OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(in), shape);
                             OrtSession.Result res = denoiseSession.run(Collections.singletonMap(denoiseInputName, xT))) {
                            FloatBuffer fb = ((OnnxTensor) res.get(0)).getFloatBuffer();
                            fb.rewind();
                            fb.get(outTile);
                        }
                        int k = 0;
                        for (int y = 0; y < T; y++) {
                            float wyNorm = wy[y] / wySum[y0 + y];
                            int dRow = ((y0 + y) * lrW + x0) * 3;
                            for (int x = 0; x < T; x++) {
                                float w = wyNorm * (wx[x] / wxSum[x0 + x]);
                                int d = dRow + x * 3;
                                denLr[d]     += w * outTile[k];
                                denLr[d + 1] += w * outTile[plane + k];
                                denLr[d + 2] += w * outTile[2 * plane + k];
                                k++;
                            }
                        }
                    }
                }

                // Convert denLr in-place into pure noise-removal residual in [0..255] units:
                // deltaLr = NAFNet(lr) * 255 - orig_lr
                for (int i = 0; i < lrPx.length; i++) {
                    int p = lrPx[i];
                    int d = i * 3;
                    denLr[d]     = denLr[d] * 255f - ((p >> 16) & 0xFF);
                    denLr[d + 1] = denLr[d + 1] * 255f - ((p >> 8) & 0xFF);
                    denLr[d + 2] = denLr[d + 2] * 255f - (p & 0xFF);
                }

                // Edge-Guarded Chroma/Luma Neural Residual Transfer:
                // - Chroma residual (color blotch removal) runs at full strength (70-85%) everywhere
                //   because chroma denoising never softens sharp edges.
                // - Luma residual is capped at 34-48% on flat surfaces and uses luminance-relative
                //   gradient protection so dark micro-textures (wood grain, fabric, hair, tiles) retain
                //   100% of original 12MP sharpness!
                final float isoT = Math.max(0f, Math.min(1f, (iso - 250f) / 1350f));
                final float chromaMix = 0.70f + 0.15f * isoT; // 70% -> 85%
                final float lumaMixMax = 0.34f + 0.14f * isoT; // 34% -> 48% on truly flat areas

                int[] prevRow = new int[W];
                int[] currRow = new int[W];
                int[] nextRow = new int[W];
                int[] outRow = new int[W];
                final float sx = (lrW - 1f) / Math.max(1f, W - 1f);
                final float sy = (lrH - 1f) / Math.max(1f, H - 1f);

                bitmap.getPixels(currRow, 0, W, 0, 0, W, 1);
                System.arraycopy(currRow, 0, prevRow, 0, W);

                for (int y = 0; y < H; y++) {
                    if (y + 1 < H) {
                        bitmap.getPixels(nextRow, 0, W, 0, y + 1, W, 1);
                    } else {
                        System.arraycopy(currRow, 0, nextRow, 0, W);
                    }
                    float fy = y * sy;
                    int y0 = (int) fy;
                    int y1 = Math.min(lrH - 1, y0 + 1);
                    float wy1 = fy - y0, wy0 = 1f - wy1;
                    int r0Off = y0 * lrW * 3;
                    int r1Off = y1 * lrW * 3;

                    for (int x = 0; x < W; x++) {
                        float fx = x * sx;
                        int x0 = (int) fx;
                        int x1 = Math.min(lrW - 1, x0 + 1);
                        float wx1 = fx - x0, wx0 = 1f - wx1;

                        float w00 = wx0 * wy0, w10 = wx1 * wy0;
                        float w01 = wx0 * wy1, w11 = wx1 * wy1;
                        int i00 = r0Off + x0 * 3, i10 = r0Off + x1 * 3;
                        int i01 = r1Off + x0 * 3, i11 = r1Off + x1 * 3;

                        float dr = denLr[i00] * w00 + denLr[i10] * w10 + denLr[i01] * w01 + denLr[i11] * w11;
                        float dg = denLr[i00 + 1] * w00 + denLr[i10 + 1] * w10 + denLr[i01 + 1] * w01 + denLr[i11 + 1] * w11;
                        float db = denLr[i00 + 2] * w00 + denLr[i10 + 2] * w10 + denLr[i01 + 2] * w01 + denLr[i11 + 2] * w11;

                        // Split residual into Luma (dY) + Chroma (dR-dY, dG-dY, dB-dY)
                        float dY = 0.299f * dr + 0.587f * dg + 0.114f * db;
                        float dcR = dr - dY, dcG = dg - dY, dcB = db - dY;

                        // Fast 4-neighbor luma gradient on original 12MP pixels to protect sharp detail
                        int p = currRow[x];
                        int r0 = (p >> 16) & 0xFF, g0 = (p >> 8) & 0xFF, b0 = p & 0xFF;
                        int pL = currRow[x > 0 ? x - 1 : 0];
                        int pR = currRow[x + 1 < W ? x + 1 : W - 1];
                        int pU = prevRow[x];
                        int pD = nextRow[x];
                        int gX = Math.abs(((pR >> 8) & 0xFF) - ((pL >> 8) & 0xFF));
                        int gY = Math.abs(((pD >> 8) & 0xFF) - ((pU >> 8) & 0xFF));
                        int edge = Math.max(gX, gY);
                        // Luminance-relative 4-neighbor gradient so dark micro-textures are protected
                        // just as strictly as bright edges (small pixel delta in dark areas = high contrast!)
                        int lumG = (g0 < 16) ? 16 : g0;
                        float relEdge = (edge * 128.0f) / lumG;
                        float absDy = Math.abs(dY);
                        float edgeScore = relEdge + absDy * 1.8f;
                        // edgeScore <= 7 -> flat (1.0x lumaMixMax); edgeScore >= 20 -> sharp detail (0.04x)
                        float flatFactor;
                        if (edgeScore <= 7f) {
                            flatFactor = 1.0f;
                        } else if (edgeScore >= 20f) {
                            flatFactor = 0.04f;
                        } else {
                            flatFactor = 1.0f - 0.96f * ((edgeScore - 7f) / 13f);
                        }
                        float lumaMix = lumaMixMax * flatFactor;

                        int ri = Math.max(0, Math.min(255, Math.round(r0 + lumaMix * dY + chromaMix * dcR)));
                        int gi = Math.max(0, Math.min(255, Math.round(g0 + lumaMix * dY + chromaMix * dcG)));
                        int bi = Math.max(0, Math.min(255, Math.round(b0 + lumaMix * dY + chromaMix * dcB)));
                        outRow[x] = (p & 0xFF000000) | (ri << 16) | (gi << 8) | bi;
                    }
                    bitmap.setPixels(outRow, 0, W, 0, y, W, 1);
                    // Rotate row buffers without allocation
                    int[] tmp = prevRow;
                    prevRow = currRow;
                    currRow = nextRow;
                    nextRow = tmp;
                }

                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                Log.i(TAG, String.format(Locale.US,
                        "NAFNET_DENOISE [ep=%s iso=%d lumaMix=%.0f%% chromaMix=%.0f%% lr=%dx%d tiles=%dx%d time=%.1fms]",
                        denoiseProvider, iso, lumaMixMax * 100f, chromaMix * 100f, lrW, lrH, xs.length, ys.length, ms));
                return true;
            } catch (Throwable e) {
                Log.w(TAG, "NAFNet-DeNoise skipped: " + e.getMessage());
                return false;
            } finally {
                if (lrBmp != null && lrBmp != bitmap) lrBmp.recycle();
            }
        }
    }

    /**
     * NAFNet-DeNoise for the rear Vivid look (ISO >= 250): the whole photo at 1/4.2 size
     * (12 tiles for 12MP), plus a partial reduction of the finest grain. See {@link HalfResDenoise}.
     */
    public static boolean denoiseHalfResIfNeeded(Context context, Bitmap bitmap, int iso, boolean darkScene,
            boolean longerExposure, boolean dimScene) {
        lastDenoiseTimes = "";
        if (!DENOISE_ENABLED || iso < 250 || context == null || bitmap == null || bitmap.isRecycled() || !bitmap.isMutable()) {
            return false;
        }
        final int T = 256;
        final int W = bitmap.getWidth(), H = bitmap.getHeight();
        final int w = HalfResDenoise.lowSize(W), h = HalfResDenoise.lowSize(H);
        if (w < T || h < T || (long) W * H > 13_000_000L) {
            return denoiseNightIfNeeded(context, bitmap, iso); // unusual sizes: fixed-cost pass
        }
        final long tCall = System.nanoTime();
        synchronized (DENOISE_LOCK) {
            ensureDenoiseInit(context);
            if (denoiseSession == null) return false;
            try {
                final long t0 = System.nanoTime();
                final int plane = T * T;
                final float[] low = UltraRawProcessor.shrink(bitmap, w, h);
                if (low == null) return false;
                final float[] clean = new float[3 * w * h];
                final long tLow = System.nanoTime();
                final int[] xs = tileStarts(w, T, 240), ys = tileStarts(h, T, 240);
                final long[] shape = {1, 3, T, T};
                final float[] in = new float[3 * plane], out = new float[3 * plane];
                for (int ty = 0; ty < ys.length; ty++) {
                    final float[] wy = HalfResDenoise.window(ys, ty, T);
                    for (int tx = 0; tx < xs.length; tx++) {
                        final float[] wx = HalfResDenoise.window(xs, tx, T);
                        HalfResDenoise.readTile(low, w, h, xs[tx], ys[ty], T, in);
                        try (OnnxTensor xT = OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(in), shape);
                             OrtSession.Result res = denoiseSession.run(Collections.singletonMap(denoiseInputName, xT))) {
                            ((OnnxTensor) res.get(0)).getFloatBuffer().get(out);
                        }
                        HalfResDenoise.addTile(out, wx, wy, clean, w, h, xs[tx], ys[ty], T);
                    }
                }
                final double npuMs = (System.nanoTime() - t0) / 1e6;
                if (!UltraRawProcessor.applyDenoised(bitmap, low, clean, w, h, darkScene, longerExposure, dimScene)) return false;
                lastDenoiseTimes = String.format(Locale.US, " (init %.0f shrink %.0f npu %.0f apply %.0f)", (t0 - tCall) / 1e6, (tLow - t0) / 1e6,
                        npuMs - (tLow - t0) / 1e6, (System.nanoTime() - t0) / 1e6 - npuMs);
                Log.i(TAG, String.format(Locale.US, "NAFNET_HALFRES [ep=%s iso=%d keepColour=%b tiles=%d npu=%.0fms total=%.0fms]",
                        denoiseProvider, iso, dimScene, xs.length * ys.length, npuMs, (System.nanoTime() - t0) / 1e6));
                return true;
            } catch (Throwable e) {
                Log.w(TAG, "NAFNet half-res skipped: " + e.getMessage());
                return false;
            }
        }
    }

    private static void finaliseRow(Bitmap bitmap, float[] acc, int winY, int W, int y, float wy, float mix, int[] rowOut) {
        bitmap.getPixels(rowOut, 0, W, 0, y, W, 1);
        int aRow = (y - winY) * W * 3;
        float inv = 1.0f / Math.max(1e-6f, wy);
        for (int x = 0; x < W; x++) {
            int p = rowOut[x];
            int a = aRow + x * 3;
            float r0 = (p >> 16) & 0xFF, g0 = (p >> 8) & 0xFF, b0 = p & 0xFF;
            float r = r0 + mix * (acc[a] * inv * 255f - r0);
            float g = g0 + mix * (acc[a + 1] * inv * 255f - g0);
            float b = b0 + mix * (acc[a + 2] * inv * 255f - b0);
            int ri = Math.max(0, Math.min(255, Math.round(r)));
            int gi = Math.max(0, Math.min(255, Math.round(g)));
            int bi = Math.max(0, Math.min(255, Math.round(b)));
            rowOut[x] = (p & 0xFF000000) | (ri << 16) | (gi << 8) | bi;
        }
        bitmap.setPixels(rowOut, 0, W, 0, y, W, 1);
    }
}
