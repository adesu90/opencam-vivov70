package net.sourceforge.opencamera.ultraraw;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.util.Log;

import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.Tensor;
import org.tensorflow.lite.nnapi.NnApiDelegate;

import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Arrays;
import java.util.Locale;

/**
 * Debug only: when files/debug_bench exists at app start, time each NPU-suite model with the NNAPI
 * delegate and with plain XNNPACK CPU, log "NPU_BENCH ..." lines and delete the flag.
 */
public final class NpuBenchmark {
    private static final String TAG = "NpuBenchmark";
    private static final String[] MODELS = {
            "models/segformer_base_float.tflite",
            "models/depth_anything_v2_float.tflite",
            "models/convnext_base_float.tflite",
            "models/fcn_resnet50_float.tflite",
            "models/selfie_multiclass_256x256.tflite",
    };

    private NpuBenchmark() {
    }

    public static void runIfFlagged(final Context context) {
        final File dir = context.getExternalFilesDir(null);
        if (dir == null) return;
        final File flag = new File(dir, "debug_bench");
        if (!flag.exists()) return;
        //noinspection ResultOfMethodCallIgnored
        flag.delete();
        new Thread(() -> {
            Log.i(TAG, "NPU_BENCH " + NpuRestorationEngine.benchmarkDenoise(context));
            for (String m : MODELS) {
                bench(context, m, true);
                bench(context, m, false);
            }
            Log.i(TAG, "NPU_BENCH done");
        }, "NpuBenchmark").start();
    }

    private static MappedByteBuffer load(Context c, String asset) throws Exception {
        try (AssetFileDescriptor afd = c.getAssets().openFd(asset);
             FileInputStream fis = new FileInputStream(afd.getFileDescriptor())) {
            FileChannel fc = fis.getChannel();
            return fc.map(FileChannel.MapMode.READ_ONLY, afd.getStartOffset(), afd.getDeclaredLength());
        }
    }

    private static void bench(Context c, String asset, boolean nnapi) {
        NnApiDelegate del = null;
        Interpreter it = null;
        try {
            long t0 = System.nanoTime();
            Interpreter.Options o = new Interpreter.Options();
            if (nnapi) {
                NnApiDelegate.Options no = new NnApiDelegate.Options();
                no.setExecutionPreference(NnApiDelegate.Options.EXECUTION_PREFERENCE_SUSTAINED_SPEED);
                no.setAllowFp16(true);
                no.setUseNnapiCpu(false);
                del = new NnApiDelegate(no);
                o.addDelegate(del);
            }
            o.setNumThreads(4);
            it = new Interpreter(load(c, asset), o);
            double initMs = (System.nanoTime() - t0) / 1e6;
            Tensor in = it.getInputTensor(0);
            ByteBuffer ib = ByteBuffer.allocateDirect(in.numBytes()).order(ByteOrder.nativeOrder());
            Object[] ins = {ib};
            java.util.Map<Integer, Object> outs = new java.util.HashMap<>();
            for (int k = 0; k < it.getOutputTensorCount(); k++) {
                outs.put(k, ByteBuffer.allocateDirect(it.getOutputTensor(k).numBytes()).order(ByteOrder.nativeOrder()));
            }
            double best = 1e9, first = 0;
            for (int r = 0; r < 4; r++) {
                ib.rewind();
                for (Object ob : outs.values()) ((ByteBuffer) ob).rewind();
                long t = System.nanoTime();
                it.runForMultipleInputsOutputs(ins, outs);
                double ms = (System.nanoTime() - t) / 1e6;
                if (r == 0) first = ms;
                best = Math.min(best, ms);
            }
            Log.i(TAG, String.format(Locale.US, "NPU_BENCH %-40s %-7s in=%s init=%.0fms first=%.0fms best=%.0fms",
                    asset, nnapi ? "NNAPI" : "CPU4", Arrays.toString(in.shape()), initMs, first, best));
        } catch (Throwable e) {
            Log.w(TAG, "NPU_BENCH " + asset + " " + (nnapi ? "NNAPI" : "CPU4") + " failed: " + e.getMessage());
        } finally {
            if (it != null) it.close();
            if (del != null) del.close();
        }
    }
}
