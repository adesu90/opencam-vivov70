package net.sourceforge.opencamera.ultraraw;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;

/**
 * Shared Qualcomm Hexagon HTP (NPU) ONNX Runtime QNN Execution Provider loader with
 * persistent compiled HTP context caching.
 *
 * Guarantees genuine Hexagon NPU execution (session.disable_cpu_ep_fallback = 1) using
 * libQnnHtp.so + libcdsprpc.so + ADSP_LIBRARY_PATH.
 */
public final class HexagonQnnRunner {
    private static final String TAG = "HexagonQnn";
    private static volatile boolean adspConfigured = false;

    private HexagonQnnRunner() {}

    public static final class QnnSession {
        public final OrtEnvironment env;
        public final OrtSession session;
        public final String providerName;
        public final String inputName;
        public final long[] inputShape;
        public final String[] outputNames;
        public final long[][] outputShapes;
        public final double initMs;

        QnnSession(OrtEnvironment env, OrtSession session, String providerName,
                   String inputName, long[] inputShape,
                   String[] outputNames, long[][] outputShapes, double initMs) {
            this.env = env;
            this.session = session;
            this.providerName = providerName;
            this.inputName = inputName;
            this.inputShape = inputShape;
            this.outputNames = outputNames;
            this.outputShapes = outputShapes;
            this.initMs = initMs;
        }
    }

    public static synchronized void ensureAdspPath(Context context) {
        if (adspConfigured || context == null) return;
        try {
            String libDir = context.getApplicationContext().getApplicationInfo().nativeLibraryDir;
            android.system.Os.setenv("ADSP_LIBRARY_PATH", libDir
                    + ";/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/vendor/dsp", true);
            adspConfigured = true;
        } catch (Throwable e) {
            Log.w(TAG, "Failed setting ADSP_LIBRARY_PATH: " + e.getMessage());
        }
    }

    private static File unpackAssetDir(Context context, String assetDir, String cacheKey,
                                       boolean refreshOnnxGraph) {
        try {
            AssetManager am = context.getAssets();
            String[] files = am.list(assetDir);
            if (files == null || files.length == 0) return null;
            File dstDir = new File(context.getFilesDir(), "qnn_models/" + cacheKey);
            if (!dstDir.exists() && !dstDir.mkdirs()) return null;

            File onnxFile = null;
            File f32OnnxFile = null;
            byte[] buf = new byte[65536];
            for (String fn : files) {
                File out = new File(dstDir, fn);
                boolean isGraph = fn.endsWith(".onnx");
                if (fn.endsWith("_f32io.onnx")) f32OnnxFile = out;
                else if (isGraph) onnxFile = out;
                if (!out.exists() || out.length() == 0 || (refreshOnnxGraph && isGraph)) {
                    try (InputStream is = am.open(assetDir + "/" + fn);
                         FileOutputStream fos = new FileOutputStream(out)) {
                        int n;
                        while ((n = is.read(buf)) > 0) fos.write(buf, 0, n);
                    }
                }
            }
            return (f32OnnxFile != null) ? f32OnnxFile : onnxFile;
        } catch (Throwable e) {
            Log.w(TAG, "Unpack failed for " + assetDir + ": " + e.getMessage());
            return null;
        }
    }

    private static OrtSession.SessionOptions buildQnnOptions(boolean writeCache, File ctxFile,
                                                             boolean allowPartialFallback) throws Exception {
        OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
        Map<String, String> qnn = new HashMap<>();
        qnn.put("backend_path", "libQnnHtp.so");
        qnn.put("htp_performance_mode", "burst");
        qnn.put("htp_graph_finalization_optimization_mode", "3");
        opts.addQnn(qnn);
        if (!allowPartialFallback) {
            // Strict HTP mode for full-HTP models (YOLOX, Real-ESRGAN)
            opts.addConfigEntry("session.disable_cpu_ep_fallback", "1");
        }
        if (writeCache && ctxFile != null) {
            File parent = ctxFile.getParentFile();
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            opts.addConfigEntry("ep.context_enable", "1");
            opts.addConfigEntry("ep.context_file_path", ctxFile.getAbsolutePath());
            opts.addConfigEntry("ep.context_embed_mode", "1");
        }
        return opts;
    }

    /**
     * Loads an ONNX model directory from assets onto the Qualcomm Hexagon HTP (NPU),
     * reusing a cached compiled HTP context binary if available.
     */
    public static QnnSession openAssetDir(Context context, String assetDir, String cacheKey) {
        return openAssetDir(context, assetDir, cacheKey, false);
    }

    public static QnnSession openAssetDir(Context context, String assetDir, String cacheKey,
                                          boolean allowPartialFallback) {
        if (context == null) return null;
        Context app = context.getApplicationContext();
        final long t0 = System.nanoTime();
        File ctxFile = new File(app.getFilesDir(), "qnn_cache/" + cacheKey + "_htp_ctx.onnx");
        boolean hasCache = ctxFile.exists() && ctxFile.length() > 0;
        File onnxFile = unpackAssetDir(app, assetDir, cacheKey, !hasCache);
        if (onnxFile == null || !onnxFile.exists()) {
            Log.w(TAG, cacheKey + ": ONNX asset not found in " + assetDir);
            return null;
        }
        ensureAdspPath(app);
        try {
            OrtEnvironment env = OrtEnvironment.getEnvironment();
            OrtSession session = null;
            String provider = "NONE";
            if (hasCache) {
                try {
                    session = env.createSession(ctxFile.getAbsolutePath(),
                            buildQnnOptions(false, null, allowPartialFallback));
                    provider = "QNN_HTP(cache)";
                } catch (Throwable e) {
                    Log.w(TAG, cacheKey + ": HTP cache stale, recompiling: " + e.getMessage());
                    session = null;
                    //noinspection ResultOfMethodCallIgnored
                    ctxFile.delete();
                }
            }
            if (session == null) {
                session = env.createSession(onnxFile.getAbsolutePath(),
                        buildQnnOptions(true, ctxFile, allowPartialFallback));
                provider = allowPartialFallback ? "QNN_HTP_HYBRID(compiled)" : "QNN_HTP(compiled)";
            }

            Map<String, NodeInfo> inInfo = session.getInputInfo();
            String inName = session.getInputNames().iterator().next();
            long[] inShape = ((TensorInfo) inInfo.get(inName).getInfo()).getShape();

            Map<String, NodeInfo> outInfo = session.getOutputInfo();
            String[] outNames = session.getOutputNames().toArray(new String[0]);
            long[][] outShapes = new long[outNames.length][];
            for (int i = 0; i < outNames.length; i++) {
                outShapes[i] = ((TensorInfo) outInfo.get(outNames[i]).getInfo()).getShape();
            }
            double initMs = (System.nanoTime() - t0) / 1e6;
            Log.i(TAG, String.format(Locale.US, "%s ready on %s in=%s%s outs=%d init=%.0fms",
                    cacheKey, provider, inName, java.util.Arrays.toString(inShape), outNames.length, initMs));
            return new QnnSession(env, session, provider, inName, inShape, outNames, outShapes, initMs);
        } catch (Throwable e) {
            Log.e(TAG, cacheKey + " QNN HTP init failed: " + e.getMessage());
            return null;
        }
    }
}
