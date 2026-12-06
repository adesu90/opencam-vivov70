package net.sourceforge.opencamera.ultraraw;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.Gainmap;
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
import java.util.HashMap;
import java.util.Map;

/**
 * Qualcomm Hexagon NPU Intelligence Suite for iPhone 16 Mode.
 *
 * Hosts 4 specialized on-device TFLite engines (NNAPI Hexagon NPU with XNNPACK CPU fallback)
 * plus Android 14+ Ultra HDR Gain Map generation:
 *   1. Scene Classifier (efficientnet_lite2.tflite): Food, Flower, Sunset/Golden Hour, Night/City
 *   2. Face Landmarker (face_landmark_with_attention.tflite): 478-pt Eyes/Iris & Lips/Teeth ROIs
 *   3. Monocular 3D Depth (midas_v2_1_small_256.tflite): 256x256 relative depth map for 3D depth pop
 *   4. High-Zoom Super-Resolution (esrgan_sr.tflite): 4x tiled NPU detail recovery at >= 4x zoom
 *   5. Android 14+ Ultra HDR Gain Map (Gainmap): authentic AMOLED HDR highlight luminance
 */
public final class NpuIphoneIntelligence {
    private static final String TAG = "NpuIphoneIntel";

    private static final String CLASSIFIER_ASSET = "models/convnext_base_float.tflite";
    private static final String LANDMARK_ASSET   = "models/face_landmark_with_attention.tflite";
    private static final String DEPTH_ASSET      = "models/depth_anything_v2_float.tflite";
    private static final String ESRGAN_ASSET     = "models/real_esrgan_x4plus_float.tflite";

    public static final int DEPTH_SIZE = 256;

    // ---------------------------------------------------------------- Results

    public static final class SceneContext {
        public final float foodScore;
        public final float flowerScore;
        public final float sunsetScore;
        public final float nightScore;
        public final float animalScore;
        public final int topClassId;
        public final float topProb;
        public final double inferMs;
        public final String delegateName;

        SceneContext(float foodScore, float flowerScore, float sunsetScore, float nightScore,
                     float animalScore, int topClassId, float topProb, double inferMs, String delegateName) {
            this.foodScore = foodScore;
            this.flowerScore = flowerScore;
            this.sunsetScore = sunsetScore;
            this.nightScore = nightScore;
            this.animalScore = animalScore;
            this.topClassId = topClassId;
            this.topProb = topProb;
            this.inferMs = inferMs;
            this.delegateName = delegateName;
        }
    }

    public static final class FaceFeatures {
        /** Normalized [0..1] full-image coordinates of left/right eye centers & radii, and mouth box. */
        public final float leftEyeX, leftEyeY, leftEyeR;
        public final float rightEyeX, rightEyeY, rightEyeR;
        public final float mouthX0, mouthY0, mouthX1, mouthY1;
        public final float confidence;
        public final double inferMs;
        public final String delegateName;

        FaceFeatures(float lx, float ly, float lr,
                     float rx, float ry, float rr,
                     float mx0, float my0, float mx1, float my1,
                     float confidence, double inferMs, String delegateName) {
            this.leftEyeX = lx; this.leftEyeY = ly; this.leftEyeR = lr;
            this.rightEyeX = rx; this.rightEyeY = ry; this.rightEyeR = rr;
            this.mouthX0 = mx0; this.mouthY0 = my0; this.mouthX1 = mx1; this.mouthY1 = my1;
            this.confidence = confidence;
            this.inferMs = inferMs;
            this.delegateName = delegateName;
        }
    }

    public static final class DepthResult {
        public final int width;
        public final int height;
        /** 0..255 normalized inverse depth (255 = closest foreground, 0 = farthest background). */
        public final byte[] depthMap;
        public final double inferMs;
        public final String delegateName;

        DepthResult(int width, int height, byte[] depthMap, double inferMs, String delegateName) {
            this.width = width;
            this.height = height;
            this.depthMap = depthMap;
            this.inferMs = inferMs;
            this.delegateName = delegateName;
        }
    }

    // ---------------------------------------------------------------- Interpreters

    private static final Object CLASSIFIER_LOCK = new Object();
    private static Interpreter classifierInterp = null;
    private static Delegate classifierDelegate = null;
    private static String classifierDelegateName = "NONE";
    private static boolean classifierInitAttempted = false;

    private static final Object LANDMARK_LOCK = new Object();
    private static Interpreter landmarkInterp = null;
    private static Delegate landmarkDelegate = null;
    private static String landmarkDelegateName = "NONE";
    private static boolean landmarkInitAttempted = false;

    private static final Object DEPTH_LOCK = new Object();
    private static Interpreter depthInterp = null;
    private static Delegate depthDelegate = null;
    private static String depthDelegateName = "NONE";
    private static boolean depthInitAttempted = false;

    private static final Object SR_LOCK = new Object();
    private static Interpreter srInterp = null;
    private static Delegate srDelegate = null;
    private static String srDelegateName = "NONE";
    private static boolean srInitAttempted = false;

    private NpuIphoneIntelligence() {}

    private static MappedByteBuffer loadModelFile(Context context, String assetPath) {
        try (AssetFileDescriptor afd = context.getAssets().openFd(assetPath);
             FileInputStream fis = new FileInputStream(afd.getFileDescriptor())) {
            FileChannel fc = fis.getChannel();
            return fc.map(FileChannel.MapMode.READ_ONLY, afd.getStartOffset(), afd.getDeclaredLength());
        } catch (Throwable e) {
            Log.w(TAG, "Unable to mmap " + assetPath + ": " + e.getMessage());
            return null;
        }
    }

    private static Interpreter createInterpreter(MappedByteBuffer buf, String tag, String[] outName, Delegate[] outDel) {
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
                Interpreter interp = new Interpreter(buf, opts);
                outDel[0] = nn;
                outName[0] = "NNAPI_NPU";
                Log.i(TAG, tag + " ready on NNAPI_NPU in=" + Arrays.toString(interp.getInputTensor(0).shape())
                        + " (" + interp.getInputTensor(0).dataType() + ") out="
                        + Arrays.toString(interp.getOutputTensor(0).shape()));
                return interp;
            } catch (Throwable nnErr) {
                Log.w(TAG, tag + " NNAPI fallback to XNNPACK_CPU: " + nnErr.getMessage());
            }
        }
        Interpreter.Options cpuOpts = new Interpreter.Options();
        cpuOpts.setNumThreads(4);
        cpuOpts.setUseXNNPACK(true);
        Interpreter interp = new Interpreter(buf, cpuOpts);
        outDel[0] = null;
        outName[0] = "XNNPACK_CPU";
        Log.i(TAG, tag + " ready on XNNPACK_CPU in=" + Arrays.toString(interp.getInputTensor(0).shape())
                + " out=" + Arrays.toString(interp.getOutputTensor(0).shape()));
        return interp;
    }

    // ---------------------------------------------------------------- 1. Scene Classifier

    public static SceneContext classifyScene(Context context, Bitmap sourceBitmap) {
        if (context == null || sourceBitmap == null || sourceBitmap.isRecycled()) return null;
        synchronized (CLASSIFIER_LOCK) {
            if (!classifierInitAttempted) {
                classifierInitAttempted = true;
                try {
                    MappedByteBuffer buf = loadModelFile(context.getApplicationContext(), CLASSIFIER_ASSET);
                    if (buf != null) {
                        String[] n = new String[1];
                        Delegate[] d = new Delegate[1];
                        classifierInterp = createInterpreter(buf, "CONVNEXT_BASE_SCENE", n, d);
                        classifierDelegateName = n[0];
                        classifierDelegate = d[0];
                    }
                } catch (Throwable e) {
                    Log.e(TAG, "Classifier init failed: " + e.getMessage());
                }
            }
            if (classifierInterp == null) return null;

            Bitmap scaled = null;
            try {
                final long t0 = System.nanoTime();
                Tensor inT = classifierInterp.getInputTensor(0);
                Tensor outT = classifierInterp.getOutputTensor(0);
                int[] inShape = inT.shape(); // [1, H, W, 3]
                int inH = inShape[1], inW = inShape[2];
                scaled = Bitmap.createScaledBitmap(sourceBitmap, inW, inH, true);
                int[] px = new int[inW * inH];
                scaled.getPixels(px, 0, inW, 0, 0, inW, inH);

                // Also measure quick scene warmth (upper half) and darkness for sunset/night gating
                double upperWarm = 0, darkPx = 0, brightPx = 0;
                int upperCount = (inH / 2) * inW;
                ByteBuffer inBuf;
                if (inT.dataType() == DataType.UINT8) {
                    inBuf = ByteBuffer.allocateDirect(inW * inH * 3);
                    inBuf.order(ByteOrder.nativeOrder());
                    for (int i = 0; i < px.length; i++) {
                        int p = px[i];
                        int r = (p >> 16) & 0xFF, g = (p >> 8) & 0xFF, b = p & 0xFF;
                        inBuf.put((byte) r);
                        inBuf.put((byte) g);
                        inBuf.put((byte) b);
                        int lum = (r * 54 + g * 183 + b * 19) >> 8;
                        if (lum < 45) darkPx++;
                        if (lum > 215) brightPx++;
                        if (i < upperCount && r > b + 20 && lum > 90) upperWarm++;
                    }
                } else {
                    // Qualcomm AI Hub ConvNeXt-Base expects RGB float32 in [0.0, 1.0]
                    inBuf = ByteBuffer.allocateDirect(inW * inH * 3 * 4);
                    inBuf.order(ByteOrder.nativeOrder());
                    final float inv255 = 1.0f / 255.0f;
                    for (int i = 0; i < px.length; i++) {
                        int p = px[i];
                        int r = (p >> 16) & 0xFF, g = (p >> 8) & 0xFF, b = p & 0xFF;
                        inBuf.putFloat(r * inv255);
                        inBuf.putFloat(g * inv255);
                        inBuf.putFloat(b * inv255);
                        int lum = (r * 54 + g * 183 + b * 19) >> 8;
                        if (lum < 45) darkPx++;
                        if (lum > 215) brightPx++;
                        if (i < upperCount && r > b + 20 && lum > 90) upperWarm++;
                    }
                }
                inBuf.rewind();

                int numClasses = outT.shape()[outT.shape().length - 1];
                int elemBytes = (outT.dataType() == DataType.FLOAT32) ? 4 : 1;
                ByteBuffer outBuf = ByteBuffer.allocateDirect(numClasses * elemBytes);
                outBuf.order(ByteOrder.nativeOrder());
                classifierInterp.run(inBuf, outBuf);
                outBuf.rewind();

                float[] scores = new float[numClasses];
                float maxV = -1e30f;
                int topIdx = 0;
                for (int c = 0; c < numClasses; c++) {
                    float v = (outT.dataType() == DataType.FLOAT32) ? outBuf.getFloat() : ((outBuf.get() & 0xFF) / 255.0f);
                    scores[c] = v;
                    if (v > maxV) {
                        maxV = v;
                        topIdx = c;
                    }
                }
                // Check if output is already probabilities or raw logits
                float sumP = 0f;
                for (float v : scores) sumP += v;
                if (sumP < 0.9f || sumP > 1.1f || maxV > 1.05f) {
                    float expSum = 0f;
                    for (int c = 0; c < numClasses; c++) {
                        scores[c] = (float) Math.exp(scores[c] - maxV);
                        expSum += scores[c];
                    }
                    float inv = 1.0f / Math.max(1e-6f, expSum);
                    for (int c = 0; c < numClasses; c++) scores[c] *= inv;
                }

                // Aggregate ImageNet-1000 probabilities into photographic scene categories
                float foodP = 0f, flowerP = 0f, sunsetP = 0f, nightCue = 0f;
                // ImageNet-1000 food / dish / fruit / beverage classes (923..969)
                for (int c = 923; c <= Math.min(969, numClasses - 1); c++) foodP += scores[c];
                // Restaurant / dining table / bakery / plate cues (415, 504, 532, 762, 922)
                int[] foodExtra = {415, 504, 532, 762, 922};
                for (int c : foodExtra) if (c < numClasses) foodP += 0.5f * scores[c];

                // ImageNet-1000 flower / blossom classes (985=daisy, 986=orchid, 944=artichoke, 738=pot, 987..998)
                int[] flowerClasses = {985, 986, 309, 325, 326, 738, 946};
                for (int c : flowerClasses) if (c < numClasses) flowerP += scores[c];

                // Outdoor horizon / seashore / lakeside / valley / promontory / volcano (970..980)
                for (int c = 970; c <= Math.min(980, numClasses - 1); c++) sunsetP += scores[c];
                float warmSkyFrac = (float) (upperWarm / Math.max(1, upperCount));
                float sunsetScore = Math.min(1f, (sunsetP * 0.7f + 0.5f) * Math.max(0f, (warmSkyFrac - 0.14f) / 0.30f));

                // Night / city lights: dark majority + specular point lights
                float darkFrac = (float) (darkPx / px.length);
                float brightFrac = (float) (brightPx / px.length);
                int[] nightClasses = {562, 629, 718, 819, 829, 858, 919}; // fountain, spotlight, pier, stage, streetcar, theater
                for (int c : nightClasses) if (c < numClasses) nightCue += scores[c];
                float nightScore = (darkFrac > 0.42f)
                        ? Math.min(1f, ((darkFrac - 0.42f) / 0.30f) * (0.65f + 0.35f * Math.min(1f, brightFrac * 15f + nightCue)))
                        : 0f;

                // ImageNet-1000 animal/pet/bird/wildlife classes (0..397) for on-demand FCN-ResNet50 gating
                float animalP = 0f;
                for (int c = 0; c <= Math.min(397, numClasses - 1); c++) animalP += scores[c];

                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new SceneContext(
                        Math.min(1f, foodP * 1.4f),
                        Math.min(1f, flowerP * 1.6f),
                        sunsetScore,
                        nightScore,
                        Math.min(1f, animalP),
                        topIdx, scores[topIdx], ms, classifierDelegateName);
            } catch (Throwable e) {
                Log.w(TAG, "Scene classification failed: " + e.getMessage());
                return null;
            } finally {
                if (scaled != null && scaled != sourceBitmap) scaled.recycle();
            }
        }
    }

    // ---------------------------------------------------------------- 2. Face Landmarker (Eyes/Iris & Lips)

    public static FaceFeatures detectFaceFeatures(
            Context context, Bitmap sourceBitmap, byte[] faceMask, int maskW, int maskH) {
        if (context == null || sourceBitmap == null || sourceBitmap.isRecycled()
                || faceMask == null || maskW <= 1 || maskH <= 1) return null;

        // Compute tight face bounding box from NPU faceMask
        int minX = maskW, minY = maskH, maxX = -1, maxY = -1, count = 0;
        for (int y = 0; y < maskH; y++) {
            int row = y * maskW;
            for (int x = 0; x < maskW; x++) {
                if ((faceMask[row + x] & 0xFF) >= 96) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                    count++;
                }
            }
        }
        if (count < 12 || maxX <= minX || maxY <= minY) return null;

        synchronized (LANDMARK_LOCK) {
            if (!landmarkInitAttempted) {
                landmarkInitAttempted = true;
                try {
                    MappedByteBuffer buf = loadModelFile(context.getApplicationContext(), LANDMARK_ASSET);
                    if (buf != null) {
                        String[] n = new String[1];
                        Delegate[] d = new Delegate[1];
                        landmarkInterp = createInterpreter(buf, "FACE_LANDMARK_478", n, d);
                        landmarkDelegateName = n[0];
                        landmarkDelegate = d[0];
                    }
                } catch (Throwable e) {
                    Log.e(TAG, "Face landmarker init failed: " + e.getMessage());
                }
            }
            if (landmarkInterp == null) return null;

            Bitmap crop = null;
            Bitmap scaled = null;
            try {
                final long t0 = System.nanoTime();
                int W = sourceBitmap.getWidth(), H = sourceBitmap.getHeight();
                float cx = ((minX + maxX) * 0.5f / maskW) * W;
                float cy = ((minY + maxY) * 0.5f / maskH) * H;
                float fw = ((maxX - minX + 1) / (float) maskW) * W;
                float fh = ((maxY - minY + 1) / (float) maskH) * H;
                float side = Math.max(fw, fh) * 1.55f;
                int x0 = Math.max(0, Math.round(cx - side * 0.5f));
                int y0 = Math.max(0, Math.round(cy - side * 0.5f));
                int cw = Math.min(W - x0, Math.max(32, Math.round(side)));
                int ch = Math.min(H - y0, Math.max(32, Math.round(side)));
                if (cw < 32 || ch < 32) return null;

                Tensor inT = landmarkInterp.getInputTensor(0);
                int[] inShape = inT.shape(); // [1, 192, 192, 3]
                int inH = inShape[1], inW = inShape[2];
                crop = Bitmap.createBitmap(sourceBitmap, x0, y0, cw, ch);
                scaled = Bitmap.createScaledBitmap(crop, inW, inH, true);
                int[] px = new int[inW * inH];
                scaled.getPixels(px, 0, inW, 0, 0, inW, inH);

                ByteBuffer inBuf = ByteBuffer.allocateDirect(inW * inH * 3 * 4);
                inBuf.order(ByteOrder.nativeOrder());
                for (int p : px) {
                    inBuf.putFloat(((p >> 16) & 0xFF) * (1.0f / 255.0f));
                    inBuf.putFloat(((p >> 8) & 0xFF) * (1.0f / 255.0f));
                    inBuf.putFloat((p & 0xFF) * (1.0f / 255.0f));
                }
                inBuf.rewind();

                // Prepare all outputs dynamically (face_landmark_with_attention has multiple output tensors)
                int outCount = landmarkInterp.getOutputTensorCount();
                Map<Integer, Object> outputs = new HashMap<>();
                ByteBuffer[] outBufs = new ByteBuffer[outCount];
                int meshIdx = -1, confIdx = -1;
                for (int i = 0; i < outCount; i++) {
                    Tensor ot = landmarkInterp.getOutputTensor(i);
                    int numElems = 1;
                    for (int dim : ot.shape()) numElems *= dim;
                    outBufs[i] = ByteBuffer.allocateDirect(numElems * 4);
                    outBufs[i].order(ByteOrder.nativeOrder());
                    outputs.put(i, outBufs[i]);
                    if (numElems >= 1404 && meshIdx < 0) meshIdx = i; // 468*3 = 1404 or 478*3 = 1434
                    else if (numElems == 1 && confIdx < 0) confIdx = i;
                }
                if (meshIdx < 0) return null;

                landmarkInterp.runForMultipleInputsOutputs(new Object[]{inBuf}, outputs);
                outBufs[meshIdx].rewind();
                int meshElems = outBufs[meshIdx].remaining() / 4;
                float[] pts = new float[meshElems];
                outBufs[meshIdx].asFloatBuffer().get(pts);

                float conf = 1.0f;
                if (confIdx >= 0) {
                    outBufs[confIdx].rewind();
                    float rawC = outBufs[confIdx].getFloat();
                    conf = (rawC >= 0f && rawC <= 1f) ? rawC : (float) (1.0 / (1.0 + Math.exp(-rawC)));
                }
                if (conf < 0.45f) return null;

                // MediaPipe Face Mesh canonical indices:
                // Left eye corners: 33 (outer), 133 (inner), 159 (top), 145 (bottom)
                // Right eye corners: 362 (inner), 263 (outer), 386 (top), 374 (bottom)
                // Outer lips: 61 (left), 291 (right), 0 (top), 17 (bottom)
                float scaleX = 1.0f / inW;
                float scaleY = 1.0f / inH;
                // Helper to map crop-normalized landmark to full-image normalized [0..1]
                float lEx = (x0 + 0.5f * (pts[33 * 3] + pts[133 * 3]) * scaleX * cw) / W;
                float lEy = (y0 + 0.5f * (pts[159 * 3 + 1] + pts[145 * 3 + 1]) * scaleY * ch) / H;
                float lEr = Math.abs(pts[133 * 3] - pts[33 * 3]) * scaleX * cw * 0.52f / Math.min(W, H);

                float rEx = (x0 + 0.5f * (pts[362 * 3] + pts[263 * 3]) * scaleX * cw) / W;
                float rEy = (y0 + 0.5f * (pts[386 * 3 + 1] + pts[374 * 3 + 1]) * scaleY * ch) / H;
                float rEr = Math.abs(pts[263 * 3] - pts[362 * 3]) * scaleX * cw * 0.52f / Math.min(W, H);

                float mLeft  = (x0 + Math.min(pts[61 * 3], pts[291 * 3]) * scaleX * cw) / W;
                float mRight = (x0 + Math.max(pts[61 * 3], pts[291 * 3]) * scaleX * cw) / W;
                float mTop   = (y0 + Math.min(pts[0 * 3 + 1], pts[17 * 3 + 1]) * scaleY * ch) / H;
                float mBot   = (y0 + Math.max(pts[0 * 3 + 1], pts[17 * 3 + 1]) * scaleY * ch) / H;

                if (lEr <= 0.002f || lEr > 0.18f || rEr <= 0.002f || rEr > 0.18f) return null;
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new FaceFeatures(lEx, lEy, lEr, rEx, rEy, rEr, mLeft, mTop, mRight, mBot,
                        conf, ms, landmarkDelegateName);
            } catch (Throwable e) {
                Log.w(TAG, "Face landmarker inference failed: " + e.getMessage());
                return null;
            } finally {
                if (scaled != null && scaled != crop) scaled.recycle();
                if (crop != null && crop != sourceBitmap) crop.recycle();
            }
        }
    }

    // ---------------------------------------------------------------- 3. Monocular 3D Depth (MiDaS)

    public static DepthResult estimateDepth(Context context, Bitmap sourceBitmap) {
        if (context == null || sourceBitmap == null || sourceBitmap.isRecycled()) return null;
        synchronized (DEPTH_LOCK) {
            if (!depthInitAttempted) {
                depthInitAttempted = true;
                try {
                    MappedByteBuffer buf = loadModelFile(context.getApplicationContext(), DEPTH_ASSET);
                    if (buf != null) {
                        String[] n = new String[1];
                        Delegate[] d = new Delegate[1];
                        depthInterp = createInterpreter(buf, "DEPTH_ANYTHING_V2", n, d);
                        depthDelegateName = n[0];
                        depthDelegate = d[0];
                    }
                } catch (Throwable e) {
                    Log.e(TAG, "MiDaS depth init failed: " + e.getMessage());
                }
            }
            if (depthInterp == null) return null;

            Bitmap scaled = null;
            try {
                final long t0 = System.nanoTime();
                Tensor inT = depthInterp.getInputTensor(0);
                Tensor outT = depthInterp.getOutputTensor(0);
                int[] inShape = inT.shape(); // [1, 256, 256, 3]
                int inH = inShape[1], inW = inShape[2];
                scaled = Bitmap.createScaledBitmap(sourceBitmap, inW, inH, true);
                int[] px = new int[inW * inH];
                scaled.getPixels(px, 0, inW, 0, 0, inW, inH);

                // Qualcomm AI Hub Depth-Anything-V2 expects RGB float32 in [0.0, 1.0] (internal ImageNet norm)
                ByteBuffer inBuf = ByteBuffer.allocateDirect(inW * inH * 3 * 4);
                inBuf.order(ByteOrder.nativeOrder());
                final float inv255 = 1.0f / 255.0f;
                for (int p : px) {
                    inBuf.putFloat(((p >> 16) & 0xFF) * inv255);
                    inBuf.putFloat(((p >> 8) & 0xFF) * inv255);
                    inBuf.putFloat((p & 0xFF) * inv255);
                }
                inBuf.rewind();

                int[] outShape = outT.shape(); // [1, 256, 256, 1]
                int outH = outShape[1], outW = outShape[2];
                int outN = outH * outW;
                ByteBuffer outBuf = ByteBuffer.allocateDirect(outN * 4);
                outBuf.order(ByteOrder.nativeOrder());
                depthInterp.run(inBuf, outBuf);
                outBuf.rewind();

                float[] raw = new float[outN];
                outBuf.asFloatBuffer().get(raw);
                float[] sorted = Arrays.copyOf(raw, outN);
                Arrays.sort(sorted);
                float p2 = sorted[Math.max(0, (int) (outN * 0.02f))];
                float p98 = sorted[Math.min(outN - 1, (int) (outN * 0.98f))];
                float invRange = 1.0f / Math.max(1e-4f, p98 - p2);

                byte[] depthBytes = new byte[DEPTH_SIZE * DEPTH_SIZE];
                for (int y = 0; y < DEPTH_SIZE; y++) {
                    int sy = Math.min(outH - 1, (y * outH) / DEPTH_SIZE);
                    for (int x = 0; x < DEPTH_SIZE; x++) {
                        int sx = Math.min(outW - 1, (x * outW) / DEPTH_SIZE);
                        float norm = Math.max(0f, Math.min(1f, (raw[sy * outW + sx] - p2) * invRange));
                        depthBytes[y * DEPTH_SIZE + x] = (byte) Math.round(norm * 255f);
                    }
                }
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new DepthResult(DEPTH_SIZE, DEPTH_SIZE, depthBytes, ms, depthDelegateName);
            } catch (Throwable e) {
                Log.w(TAG, "MiDaS depth failed: " + e.getMessage());
                return null;
            } finally {
                if (scaled != null && scaled != sourceBitmap) scaled.recycle();
            }
        }
    }

    // ---------------------------------------------------------------- 4. High-Zoom NPU Super-Resolution (ESRGAN)

    /**
     * Runs tiled 4x ESRGAN NPU detail enhancement ONLY on high digital zoom crops (>= 4x)
     * and blends 38% NPU SR with 62% optical Lanczos-3 so far-zoom text/edges look crisp with zero AI artifacts.
     */
    public static boolean enhanceHighZoomInPlace(Context context, Bitmap bitmap, float totalCropFactor) {
        if (context == null || bitmap == null || bitmap.isRecycled() || !bitmap.isMutable()
                || totalCropFactor < 4.0f) {
            return false;
        }
        synchronized (SR_LOCK) {
            if (!srInitAttempted) {
                srInitAttempted = true;
                try {
                    MappedByteBuffer buf = loadModelFile(context.getApplicationContext(), ESRGAN_ASSET);
                    if (buf != null) {
                        String[] n = new String[1];
                        Delegate[] d = new Delegate[1];
                        srInterp = createInterpreter(buf, "REAL_ESRGAN_X4PLUS", n, d);
                        srDelegateName = n[0];
                        srDelegate = d[0];
                    }
                } catch (Throwable e) {
                    Log.e(TAG, "ESRGAN init failed: " + e.getMessage());
                }
            }
            if (srInterp == null) return false;

            Bitmap lowRes = null;
            Bitmap srFull = null;
            try {
                final long t0 = System.nanoTime();
                Tensor inT = srInterp.getInputTensor(0);
                Tensor outT = srInterp.getOutputTensor(0);
                int[] inShape = inT.shape();   // [1, 50, 50, 3]
                int[] outShape = outT.shape(); // [1, 200, 200, 3]
                int tileInH = inShape[1], tileInW = inShape[2];
                int tileOutH = outShape[1], tileOutW = outShape[2];
                int srScale = Math.max(1, tileOutW / Math.max(1, tileInW));

                int W = bitmap.getWidth(), H = bitmap.getHeight();
                // Real-ESRGAN-x4plus uses 128x128 -> 512x512 tiles: a 3x4 or 4x3 grid yields 1536x2048 SR
                int maxGrid = (tileOutW >= 400) ? 4 : 6;
                int gridX = Math.max(2, Math.min(maxGrid, (W / tileOutW)));
                int gridY = Math.max(2, Math.min(maxGrid, (H / tileOutH)));
                int lrW = gridX * tileInW;
                int lrH = gridY * tileInH;
                int hrW = gridX * tileOutW;
                int hrH = gridY * tileOutH;

                lowRes = Bitmap.createScaledBitmap(bitmap, lrW, lrH, true);
                int[] lrPx = new int[lrW * lrH];
                lowRes.getPixels(lrPx, 0, lrW, 0, 0, lrW, lrH);

                int[] hrPx = new int[hrW * hrH];
                ByteBuffer inBuf = ByteBuffer.allocateDirect(tileInW * tileInH * 3 * 4);
                inBuf.order(ByteOrder.nativeOrder());
                ByteBuffer outBuf = ByteBuffer.allocateDirect(tileOutW * tileOutH * 3 * 4);
                outBuf.order(ByteOrder.nativeOrder());
                final float inv255 = 1.0f / 255.0f;

                for (int ty = 0; ty < gridY; ty++) {
                    for (int tx = 0; tx < gridX; tx++) {
                        inBuf.rewind();
                        int sx0 = tx * tileInW, sy0 = ty * tileInH;
                        for (int y = 0; y < tileInH; y++) {
                            int row = (sy0 + y) * lrW + sx0;
                            for (int x = 0; x < tileInW; x++) {
                                int p = lrPx[row + x];
                                inBuf.putFloat(((p >> 16) & 0xFF) * inv255);
                                inBuf.putFloat(((p >> 8) & 0xFF) * inv255);
                                inBuf.putFloat((p & 0xFF) * inv255);
                            }
                        }
                        inBuf.rewind();
                        outBuf.rewind();
                        srInterp.run(inBuf, outBuf);
                        outBuf.rewind();

                        int dx0 = tx * tileOutW, dy0 = ty * tileOutH;
                        for (int y = 0; y < tileOutH; y++) {
                            int dstRow = (dy0 + y) * hrW + dx0;
                            for (int x = 0; x < tileOutW; x++) {
                                int r = Math.max(0, Math.min(255, Math.round(outBuf.getFloat() * 255.0f)));
                                int g = Math.max(0, Math.min(255, Math.round(outBuf.getFloat() * 255.0f)));
                                int b = Math.max(0, Math.min(255, Math.round(outBuf.getFloat() * 255.0f)));
                                hrPx[dstRow + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                            }
                        }
                    }
                }

                Bitmap hrBmp = Bitmap.createBitmap(hrPx, hrW, hrH, Bitmap.Config.ARGB_8888);
                srFull = (hrW == W && hrH == H) ? hrBmp : Bitmap.createScaledBitmap(hrBmp, W, H, true);
                if (srFull != hrBmp) hrBmp.recycle();

                // Blend 45% Real-ESRGAN-x4plus SR detail with 55% optical Lanczos-3 (crisp natural zoom, zero AI artifacts)
                int[] origPx = new int[W * H];
                int[] srPx = new int[W * H];
                bitmap.getPixels(origPx, 0, W, 0, 0, W, H);
                srFull.getPixels(srPx, 0, W, 0, 0, W, H);
                for (int i = 0; i < origPx.length; i++) {
                    int a = origPx[i], b = srPx[i];
                    int r = (((a >> 16) & 0xFF) * 141 + ((b >> 16) & 0xFF) * 115) >> 8;
                    int g = (((a >> 8) & 0xFF) * 141 + ((b >> 8) & 0xFF) * 115) >> 8;
                    int bl = ((a & 0xFF) * 141 + (b & 0xFF) * 115) >> 8;
                    origPx[i] = 0xFF000000 | (r << 16) | (g << 8) | bl;
                }
                bitmap.setPixels(origPx, 0, W, 0, 0, W, H);
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                Log.i(TAG, String.format("ESRGAN_ZOOM_SR [delegate=%s zoom=%.1fx grid=%dx%d scale=%dx time=%.1fms]",
                        srDelegateName, totalCropFactor, gridX, gridY, srScale, ms));
                return true;
            } catch (Throwable e) {
                Log.w(TAG, "ESRGAN high-zoom SR skipped: " + e.getMessage());
                return false;
            } finally {
                if (lowRes != null && lowRes != bitmap) lowRes.recycle();
                if (srFull != null && srFull != bitmap) srFull.recycle();
            }
        }
    }

    // ---------------------------------------------------------------- 5. Android 14+ Ultra HDR Gain Map

    /**
     * Attaches an authentic ISO 21496-1 / Google Ultra HDR Gainmap to the Bitmap on Android 14+ (API 34+).
     * Makes bright highlights, sunlight reflections, sky & city lights genuinely glow on AMOLED HDR displays
     * just like iPhone 16 EDR photos, while keeping midtones & faces at 1.0x SDR reference.
     */
    public static boolean attachUltraHdrGainMap(Bitmap bitmap) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                || bitmap == null || bitmap.isRecycled()) {
            return false;
        }
        try {
            int w = bitmap.getWidth();
            int h = bitmap.getHeight();
            int gw = Math.max(64, w / 4);
            int gh = Math.max(64, h / 4);
            byte[] gainBytes = UltraRawProcessor.buildUltraHdrGainMap(bitmap, gw, gh);
            if (gainBytes == null || gainBytes.length < gw * gh) {
                return false;
            }
            Bitmap gainBmp = Bitmap.createBitmap(gw, gh, Bitmap.Config.ALPHA_8);
            gainBmp.copyPixelsFromBuffer(ByteBuffer.wrap(gainBytes));
            Gainmap gm = new Gainmap(gainBmp);
            gm.setRatioMin(1.0f, 1.0f, 1.0f);
            gm.setRatioMax(1.85f, 1.85f, 1.85f); // +0.88 EV subtle, natural iPhone 16 EDR highlight pop
            gm.setGamma(1.0f, 1.0f, 1.0f);
            gm.setEpsilonSdr(0.015625f, 0.015625f, 0.015625f);
            gm.setEpsilonHdr(0.015625f, 0.015625f, 0.015625f);
            gm.setDisplayRatioForFullHdr(1.85f);
            gm.setMinDisplayRatioForHdrTransition(1.0f);
            bitmap.setGainmap(gm);
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "Ultra HDR Gainmap skipped: " + e.getMessage());
            return false;
        }
    }
}
