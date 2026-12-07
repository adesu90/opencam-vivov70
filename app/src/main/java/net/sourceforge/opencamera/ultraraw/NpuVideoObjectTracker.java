package net.sourceforge.opencamera.ultraraw;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.os.Build;
import android.util.Log;

import org.tensorflow.lite.DataType;
import org.tensorflow.lite.Delegate;
import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.Tensor;
import org.tensorflow.lite.nnapi.NnApiDelegate;

import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import ai.onnxruntime.OnnxJavaType;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtSession;

/**
 * Qualcomm Hexagon NPU Real-Time Video Object-Tracking Auto Focus Engine.
 *
 * Runs Qualcomm AI Hub YOLOX (w8a8 INT8 quantized, 9.0 MB, 80 COCO classes) on a separate
 * low-rate preview stream (~5-6 Hz) so 2K/4K 60fps hardware video recording runs with ZERO frame drops
 * while Camera2 AF/AE regions smoothly track people, pets, vehicles, or user-tapped objects.
 */
public final class NpuVideoObjectTracker {
    private static final String TAG = "NpuVideoTracker";
    private static final String MODEL_QNN_DIR = "models/yolox_qnn";
    private static final String MODEL_ASSET = "models/yolox_w8a8.tflite";
    private static final float MIN_CONF = 0.35f;
    private static final float QNN_BOX_SCALE = 4.4156622886657715f;
    private static final int QNN_BOX_ZP = 51;
    private static final float QNN_SCORE_SCALE = 0.0038128546439111233f;

    private static final String[] COCO_LABELS = {
            "Person", "Bicycle", "Car", "Motorcycle", "Airplane", "Bus", "Train", "Truck", "Boat", "Traffic Light",
            "Fire Hydrant", "Stop Sign", "Parking Meter", "Bench", "Bird", "Cat", "Dog", "Horse", "Sheep", "Cow",
            "Elephant", "Bear", "Zebra", "Giraffe", "Backpack", "Umbrella", "Handbag", "Tie", "Suitcase", "Frisbee",
            "Skis", "Snowboard", "Sports Ball", "Kite", "Baseball Bat", "Baseball Glove", "Skateboard", "Surfboard", "Tennis Racket", "Bottle",
            "Wine Glass", "Cup", "Fork", "Knife", "Spoon", "Bowl", "Banana", "Apple", "Sandwich", "Orange",
            "Broccoli", "Carrot", "Hot Dog", "Pizza", "Donut", "Cake", "Chair", "Couch", "Potted Plant", "Bed",
            "Dining Table", "Toilet", "TV", "Laptop", "Mouse", "Remote", "Keyboard", "Phone", "Microwave", "Oven",
            "Toaster", "Sink", "Refrigerator", "Book", "Clock", "Vase", "Scissors", "Teddy Bear", "Hair Drier", "Toothbrush"
    };

    public static final class TrackedObject {
        /** Normalized [0..1] preview coordinates of bounding box and center. */
        public final float left, top, right, bottom;
        public final float cx, cy;
        public final float score;
        public final int classId;
        public final String label;
        public final double inferMs;
        public final String delegateName;
        public final long timestampMs;

        public TrackedObject(float left, float top, float right, float bottom,
                      float score, int classId, String label,
                      double inferMs, String delegateName, long timestampMs) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
            this.cx = 0.5f * (left + right);
            this.cy = 0.5f * (top + bottom);
            this.score = score;
            this.classId = classId;
            this.label = label;
            this.inferMs = inferMs;
            this.delegateName = delegateName;
            this.timestampMs = timestampMs;
        }
    }

    private static final Object LOCK = new Object();
    private static HexagonQnnRunner.QnnSession qnnSession = null;
    private static byte[] reusableQnnInArr = null;
    private static byte[] reusableQnnBoxes = null;
    private static byte[] reusableQnnScores = null;
    private static byte[] reusableQnnClasses = null;
    private static Interpreter interp = null;
    private static Delegate delegate = null;
    private static String delegateName = "NONE";
    private static boolean initAttempted = false;
    private static ByteBuffer reusableInBuf = null;
    private static ByteBuffer reusableBoxBuf = null;
    private static ByteBuffer reusableScoreBuf = null;
    private static ByteBuffer reusableClassBuf = null;
    private static int[] reusablePx = null;

    private NpuVideoObjectTracker() {}

    private static MappedByteBuffer loadModelFile(Context context) {
        try (AssetFileDescriptor afd = context.getAssets().openFd(MODEL_ASSET);
             FileInputStream fis = new FileInputStream(afd.getFileDescriptor())) {
            FileChannel fc = fis.getChannel();
            return fc.map(FileChannel.MapMode.READ_ONLY, afd.getStartOffset(), afd.getDeclaredLength());
        } catch (Throwable e) {
            Log.w(TAG, "Unable to mmap " + MODEL_ASSET + ": " + e.getMessage());
            return null;
        }
    }

    private static void ensureInitialized(Context context) {
        if (initAttempted) return;
        initAttempted = true;
        // 1. Prefer native Qualcomm Hexagon HTP (NPU) via ONNX Runtime QNN EP
        qnnSession = HexagonQnnRunner.openAssetDir(context, MODEL_QNN_DIR, "yolox");
        if (qnnSession != null) {
            delegateName = qnnSession.providerName;
            return;
        }
        // 2. Fallback to TFLite if QNN HTP is unavailable
        MappedByteBuffer buf = loadModelFile(context.getApplicationContext());
        if (buf == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                NnApiDelegate.Options nnOpts = new NnApiDelegate.Options();
                nnOpts.setExecutionPreference(NnApiDelegate.Options.EXECUTION_PREFERENCE_FAST_SINGLE_ANSWER);
                nnOpts.setAllowFp16(true);
                nnOpts.setUseNnapiCpu(false);
                NnApiDelegate nn = new NnApiDelegate(nnOpts);
                Interpreter.Options opts = new Interpreter.Options();
                opts.addDelegate(nn);
                opts.setNumThreads(2);
                interp = new Interpreter(buf, opts);
                delegate = nn;
                delegateName = "NNAPI_NPU";
                Log.i(TAG, "YOLOX_VIDEO_AF ready on NNAPI_NPU in="
                        + Arrays.toString(interp.getInputTensor(0).shape())
                        + " (" + interp.getInputTensor(0).dataType() + ")");
                return;
            } catch (Throwable nnErr) {
                Log.w(TAG, "YOLOX NNAPI fallback to XNNPACK_CPU: " + nnErr.getMessage());
            }
        }
        try {
            Interpreter.Options cpuOpts = new Interpreter.Options();
            cpuOpts.setNumThreads(2);
            cpuOpts.setUseXNNPACK(true);
            interp = new Interpreter(buf, cpuOpts);
            delegate = null;
            delegateName = "XNNPACK_CPU";
            Log.i(TAG, "YOLOX_VIDEO_AF ready on XNNPACK_CPU in="
                    + Arrays.toString(interp.getInputTensor(0).shape()));
        } catch (Throwable e) {
            Log.e(TAG, "YOLOX init failed: " + e.getMessage());
        }
    }

    /** Priority boost for common photographic subjects (people, pets, vehicles). */
    private static float classPriority(int cls) {
        if (cls == 0) return 1.35f; // Person
        if (cls >= 14 && cls <= 23) return 1.30f; // Animals / pets
        if (cls >= 1 && cls <= 8) return 1.15f; // Vehicles
        return 1.0f;
    }

    /**
     * Detects the primary object to track in {@code previewBitmap} (expected 640x640 or scaled automatically).
     *
     * @param preferX       normalized [0..1] preferred X (e.g. last tracked or user-tapped), or -1 for auto
     * @param preferY       normalized [0..1] preferred Y, or -1 for auto
     * @param preferClassId preferred COCO class ID to stick to, or -1 for any
     */
    public static TrackedObject detect(Context context, Bitmap previewBitmap,
                                       float preferX, float preferY, int preferClassId) {
        if (context == null || previewBitmap == null || previewBitmap.isRecycled()) {
            return null;
        }
        synchronized (LOCK) {
            ensureInitialized(context);
            if (qnnSession != null) {
                return detectQnn(previewBitmap, preferX, preferY, preferClassId);
            }
            if (interp == null) return null;

            Bitmap scaled = null;
            try {
                final long t0 = System.nanoTime();
                Tensor inT = interp.getInputTensor(0);
                int[] inShape = inT.shape(); // [1, 640, 640, 3]
                int inH = inShape[1];
                int inW = inShape[2];
                DataType inType = inT.dataType();

                scaled = (previewBitmap.getWidth() == inW && previewBitmap.getHeight() == inH)
                        ? previewBitmap
                        : Bitmap.createScaledBitmap(previewBitmap, inW, inH, false);
                int nPx = inW * inH;
                if (reusablePx == null || reusablePx.length != nPx) {
                    reusablePx = new int[nPx];
                }
                scaled.getPixels(reusablePx, 0, inW, 0, 0, inW, inH);

                int inBytes = nPx * 3 * (inType == DataType.FLOAT32 ? 4 : 1);
                if (reusableInBuf == null || reusableInBuf.capacity() != inBytes) {
                    reusableInBuf = ByteBuffer.allocateDirect(inBytes);
                    reusableInBuf.order(ByteOrder.nativeOrder());
                }
                reusableInBuf.rewind();
                if (inType == DataType.UINT8) {
                    for (int p : reusablePx) {
                        reusableInBuf.put((byte) ((p >> 16) & 0xFF));
                        reusableInBuf.put((byte) ((p >> 8) & 0xFF));
                        reusableInBuf.put((byte) (p & 0xFF));
                    }
                } else {
                    final float inv255 = 1.0f / 255.0f;
                    for (int p : reusablePx) {
                        reusableInBuf.putFloat(((p >> 16) & 0xFF) * inv255);
                        reusableInBuf.putFloat(((p >> 8) & 0xFF) * inv255);
                        reusableInBuf.putFloat((p & 0xFF) * inv255);
                    }
                }
                reusableInBuf.rewind();

                // Map outputs: boxes [1, N, 4], scores [1, N], class_idx [1, N]
                Tensor tBox = interp.getOutputTensor(0);
                Tensor tScore = interp.getOutputTensor(1);
                Tensor tClass = interp.getOutputTensor(2);
                int numDet = tScore.shape()[1]; // 8400

                int boxBytes = numDet * 4 * (tBox.dataType() == DataType.FLOAT32 ? 4 : 1);
                int scoreBytes = numDet * (tScore.dataType() == DataType.FLOAT32 ? 4 : 1);
                int clsBytes = numDet * (tClass.dataType() == DataType.INT32 || tClass.dataType() == DataType.FLOAT32 ? 4 : 1);

                if (reusableBoxBuf == null || reusableBoxBuf.capacity() != boxBytes) {
                    reusableBoxBuf = ByteBuffer.allocateDirect(boxBytes).order(ByteOrder.nativeOrder());
                }
                if (reusableScoreBuf == null || reusableScoreBuf.capacity() != scoreBytes) {
                    reusableScoreBuf = ByteBuffer.allocateDirect(scoreBytes).order(ByteOrder.nativeOrder());
                }
                if (reusableClassBuf == null || reusableClassBuf.capacity() != clsBytes) {
                    reusableClassBuf = ByteBuffer.allocateDirect(clsBytes).order(ByteOrder.nativeOrder());
                }
                reusableBoxBuf.rewind();
                reusableScoreBuf.rewind();
                reusableClassBuf.rewind();

                Map<Integer, Object> outputs = new HashMap<>(3);
                outputs.put(0, reusableBoxBuf);
                outputs.put(1, reusableScoreBuf);
                outputs.put(2, reusableClassBuf);
                interp.runForMultipleInputsOutputs(new Object[]{reusableInBuf}, outputs);

                reusableBoxBuf.rewind();
                reusableScoreBuf.rewind();
                reusableClassBuf.rewind();

                final boolean boxU8 = (tBox.dataType() == DataType.UINT8);
                final boolean scoreU8 = (tScore.dataType() == DataType.UINT8);
                final boolean clsU8 = (tClass.dataType() == DataType.UINT8);
                final float boxScale = tBox.quantizationParams().getScale();
                final int boxZp = tBox.quantizationParams().getZeroPoint();
                final float scoreScale = tScore.quantizationParams().getScale();
                final int scoreZp = tScore.quantizationParams().getZeroPoint();
                final float clsScale = tClass.quantizationParams().getScale();
                final int clsZp = tClass.quantizationParams().getZeroPoint();

                final float invW = 1.0f / inW;
                final float invH = 1.0f / inH;
                final boolean hasPrefer = (preferX >= 0f && preferY >= 0f);

                float bestRank = -1f;
                float bestL = 0, bestT = 0, bestR = 0, bestB = 0, bestScore = 0;
                int bestCls = -1;

                for (int i = 0; i < numDet; i++) {
                    float sc = scoreU8
                            ? ((reusableScoreBuf.get(i) & 0xFF) - scoreZp) * scoreScale
                            : reusableScoreBuf.getFloat(i * 4);
                    if (sc < MIN_CONF) continue;

                    int cls;
                    if (clsU8) {
                        cls = Math.round(((reusableClassBuf.get(i) & 0xFF) - clsZp) * (clsScale > 0f ? clsScale : 1f));
                    } else if (tClass.dataType() == DataType.INT32) {
                        cls = reusableClassBuf.getInt(i * 4);
                    } else {
                        cls = Math.round(reusableClassBuf.getFloat(i * 4));
                    }
                    if (cls < 0 || cls >= COCO_LABELS.length) continue;

                    float x1, y1, x2, y2;
                    if (boxU8) {
                        int off = i * 4;
                        x1 = ((reusableBoxBuf.get(off) & 0xFF) - boxZp) * boxScale * invW;
                        y1 = ((reusableBoxBuf.get(off + 1) & 0xFF) - boxZp) * boxScale * invH;
                        x2 = ((reusableBoxBuf.get(off + 2) & 0xFF) - boxZp) * boxScale * invW;
                        y2 = ((reusableBoxBuf.get(off + 3) & 0xFF) - boxZp) * boxScale * invH;
                    } else {
                        int off = i * 16;
                        x1 = reusableBoxBuf.getFloat(off) * invW;
                        y1 = reusableBoxBuf.getFloat(off + 4) * invH;
                        x2 = reusableBoxBuf.getFloat(off + 8) * invW;
                        y2 = reusableBoxBuf.getFloat(off + 12) * invH;
                    }
                    if (x2 <= x1 || y2 <= y1) continue;
                    x1 = Math.max(0f, Math.min(1f, x1));
                    y1 = Math.max(0f, Math.min(1f, y1));
                    x2 = Math.max(0f, Math.min(1f, x2));
                    y2 = Math.max(0f, Math.min(1f, y2));
                    float bw = x2 - x1, bh = y2 - y1;
                    float area = bw * bh;
                    if (area < 0.0025f || area > 0.92f) continue;

                    float cx = 0.5f * (x1 + x2);
                    float cy = 0.5f * (y1 + y2);

                    float rank;
                    if (hasPrefer) {
                        float dx = cx - preferX;
                        float dy = cy - preferY;
                        float dist = (float) Math.sqrt(dx * dx + dy * dy);
                        float prox = Math.max(0.05f, 1.0f - dist * 2.2f);
                        float clsStick = (preferClassId >= 0 && cls == preferClassId) ? 1.45f : 1.0f;
                        rank = sc * prox * clsStick * classPriority(cls);
                    } else {
                        // Auto-select prominent subject near center
                        float dx = cx - 0.5f;
                        float dy = cy - 0.5f;
                        float centerWeight = Math.max(0.25f, 1.0f - (dx * dx + dy * dy) * 1.4f);
                        float sizeWeight = (float) Math.sqrt(Math.min(0.45f, area));
                        rank = sc * centerWeight * sizeWeight * classPriority(cls);
                    }

                    if (rank > bestRank) {
                        bestRank = rank;
                        bestL = x1; bestT = y1; bestR = x2; bestB = y2;
                        bestScore = sc;
                        bestCls = cls;
                    }
                }

                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                if (bestCls < 0) return null;
                return new TrackedObject(bestL, bestT, bestR, bestB, bestScore, bestCls,
                        COCO_LABELS[bestCls], ms, delegateName, System.currentTimeMillis());
            } catch (Throwable e) {
                Log.w(TAG, "YOLOX detect failed: " + e.getMessage());
                return null;
            } finally {
                if (scaled != null && scaled != previewBitmap) scaled.recycle();
            }
        }
    }

    /** Native Qualcomm Hexagon HTP (NPU) YOLOX inference (w8a8 UINT8 NCHW [1,3,640,640]). */
    private static TrackedObject detectQnn(Bitmap previewBitmap,
                                           float preferX, float preferY, int preferClassId) {
        Bitmap scaled = null;
        try {
            final long t0 = System.nanoTime();
            final int inH = (int) qnnSession.inputShape[2]; // 640
            final int inW = (int) qnnSession.inputShape[3]; // 640
            final int nPx = inW * inH;

            scaled = (previewBitmap.getWidth() == inW && previewBitmap.getHeight() == inH)
                    ? previewBitmap
                    : Bitmap.createScaledBitmap(previewBitmap, inW, inH, false);
            if (reusablePx == null || reusablePx.length != nPx) reusablePx = new int[nPx];
            scaled.getPixels(reusablePx, 0, inW, 0, 0, inW, inH);

            final int inBytes = 3 * nPx;
            if (reusableQnnInArr == null || reusableQnnInArr.length != inBytes) {
                reusableQnnInArr = new byte[inBytes];
            }
            if (reusableInBuf == null || reusableInBuf.capacity() != inBytes) {
                reusableInBuf = ByteBuffer.allocateDirect(inBytes);
            }
            final int gOff = nPx, bOff = 2 * nPx;
            for (int i = 0; i < nPx; i++) {
                int p = reusablePx[i];
                reusableQnnInArr[i]        = (byte) ((p >> 16) & 0xFF);
                reusableQnnInArr[gOff + i] = (byte) ((p >> 8) & 0xFF);
                reusableQnnInArr[bOff + i] = (byte) (p & 0xFF);
            }
            reusableInBuf.rewind();
            reusableInBuf.put(reusableQnnInArr);
            reusableInBuf.rewind();

            final int numDet = (int) qnnSession.outputShapes[1][1]; // 8400
            if (reusableQnnBoxes == null || reusableQnnBoxes.length != numDet * 4) {
                reusableQnnBoxes = new byte[numDet * 4];
                reusableQnnScores = new byte[numDet];
                reusableQnnClasses = new byte[numDet];
            }

            try (OnnxTensor inTensor = OnnxTensor.createTensor(
                         qnnSession.env, reusableInBuf, new long[]{1, 3, inH, inW}, OnnxJavaType.UINT8);
                 OrtSession.Result res = qnnSession.session.run(
                         Collections.singletonMap(qnnSession.inputName, inTensor))) {
                ByteBuffer bBox = ((OnnxTensor) res.get(0)).getByteBuffer();
                ByteBuffer bSc  = ((OnnxTensor) res.get(1)).getByteBuffer();
                ByteBuffer bCls = ((OnnxTensor) res.get(2)).getByteBuffer();
                bBox.rewind(); bBox.get(reusableQnnBoxes);
                bSc.rewind();  bSc.get(reusableQnnScores);
                bCls.rewind(); bCls.get(reusableQnnClasses);
            }

            final float invW = 1.0f / inW;
            final float invH = 1.0f / inH;
            final boolean hasPrefer = (preferX >= 0f && preferY >= 0f);
            float bestRank = -1f;
            float bestL = 0, bestT = 0, bestR = 0, bestB = 0, bestScore = 0;
            int bestCls = -1;

            for (int i = 0; i < numDet; i++) {
                float sc = (reusableQnnScores[i] & 0xFF) * QNN_SCORE_SCALE;
                if (sc < MIN_CONF) continue;
                int cls = reusableQnnClasses[i] & 0xFF;
                if (cls < 0 || cls >= COCO_LABELS.length) continue;

                int off = i * 4;
                float x1 = ((reusableQnnBoxes[off] & 0xFF) - QNN_BOX_ZP) * QNN_BOX_SCALE * invW;
                float y1 = ((reusableQnnBoxes[off + 1] & 0xFF) - QNN_BOX_ZP) * QNN_BOX_SCALE * invH;
                float x2 = ((reusableQnnBoxes[off + 2] & 0xFF) - QNN_BOX_ZP) * QNN_BOX_SCALE * invW;
                float y2 = ((reusableQnnBoxes[off + 3] & 0xFF) - QNN_BOX_ZP) * QNN_BOX_SCALE * invH;
                if (x2 <= x1 || y2 <= y1) continue;
                x1 = Math.max(0f, Math.min(1f, x1));
                y1 = Math.max(0f, Math.min(1f, y1));
                x2 = Math.max(0f, Math.min(1f, x2));
                y2 = Math.max(0f, Math.min(1f, y2));
                float area = (x2 - x1) * (y2 - y1);
                if (area < 0.0025f || area > 0.92f) continue;

                float cx = 0.5f * (x1 + x2);
                float cy = 0.5f * (y1 + y2);
                float rank;
                if (hasPrefer) {
                    float dx = cx - preferX, dy = cy - preferY;
                    float prox = Math.max(0.05f, 1.0f - (float) Math.sqrt(dx * dx + dy * dy) * 2.2f);
                    float clsStick = (preferClassId >= 0 && cls == preferClassId) ? 1.45f : 1.0f;
                    rank = sc * prox * clsStick * classPriority(cls);
                } else {
                    float dx = cx - 0.5f, dy = cy - 0.5f;
                    float centerWeight = Math.max(0.25f, 1.0f - (dx * dx + dy * dy) * 1.4f);
                    float sizeWeight = (float) Math.sqrt(Math.min(0.45f, area));
                    rank = sc * centerWeight * sizeWeight * classPriority(cls);
                }
                if (rank > bestRank) {
                    bestRank = rank;
                    bestL = x1; bestT = y1; bestR = x2; bestB = y2;
                    bestScore = sc;
                    bestCls = cls;
                }
            }

            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            if (bestCls < 0) return null;
            return new TrackedObject(bestL, bestT, bestR, bestB, bestScore, bestCls,
                    COCO_LABELS[bestCls], ms, qnnSession.providerName, System.currentTimeMillis());
        } catch (Throwable e) {
            Log.w(TAG, "YOLOX QNN HTP detect failed: " + e.getMessage());
            return null;
        } finally {
            if (scaled != null && scaled != previewBitmap) scaled.recycle();
        }
    }
}
