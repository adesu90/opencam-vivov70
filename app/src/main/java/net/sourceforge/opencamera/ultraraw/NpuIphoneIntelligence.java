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
import java.nio.FloatBuffer;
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

    private static final String LANDMARK_ASSET   = "models/face_landmark_with_attention.tflite";
    private static final String DEPTH_QNN_DIR    = "models/midas_qnn";
    private static final String ESRGAN_QNN_DIR   = "models/real_esrgan_qnn";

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


    private static final Object LANDMARK_LOCK = new Object();
    private static Interpreter landmarkInterp = null;
    private static Delegate landmarkDelegate = null;
    private static String landmarkDelegateName = "NONE";
    private static boolean landmarkInitAttempted = false;

    private static final Object DEPTH_LOCK = new Object();
    private static HexagonQnnRunner.QnnSession depthQnn = null;
    private static boolean depthInitAttempted = false;

    private static final Object SR_LOCK = new Object();
    private static HexagonQnnRunner.QnnSession srQnn = null;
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

    // ---------------------------------------------------------------- 3. Monocular 3D Depth (MiDaS-V2 w8a8 on Hexagon HTP)

    public static DepthResult estimateDepth(Context context, Bitmap sourceBitmap) {
        if (context == null || sourceBitmap == null || sourceBitmap.isRecycled()) return null;
        synchronized (DEPTH_LOCK) {
            if (!depthInitAttempted) {
                depthInitAttempted = true;
                depthQnn = HexagonQnnRunner.openAssetDir(context, DEPTH_QNN_DIR, "midas_v2", false);
            }
            if (depthQnn == null) return null;

            Bitmap scaled = null;
            try {
                final long t0 = System.nanoTime();
                final int inH = (int) depthQnn.inputShape[2]; // 256
                final int inW = (int) depthQnn.inputShape[3]; // 256
                final int nPx = inW * inH;
                scaled = Bitmap.createScaledBitmap(sourceBitmap, inW, inH, true);
                int[] px = new int[nPx];
                scaled.getPixels(px, 0, inW, 0, 0, inW, inH);

                // MiDaS-V2 w8a8 UINT8 NCHW [1, 3, 256, 256]: q = clamp(round((v/255)/scale) + zp, 0, 255)
                final float qMul = 1.0f / (255.0f * 0.00487531116232276f);
                final int qZp = 24;
                byte[] inArr = new byte[3 * nPx];
                final int gOff = nPx, bOff = 2 * nPx;
                for (int i = 0; i < nPx; i++) {
                    int p = px[i];
                    inArr[i]        = (byte) Math.max(0, Math.min(255, Math.round(((p >> 16) & 0xFF) * qMul) + qZp));
                    inArr[gOff + i] = (byte) Math.max(0, Math.min(255, Math.round(((p >> 8) & 0xFF) * qMul) + qZp));
                    inArr[bOff + i] = (byte) Math.max(0, Math.min(255, Math.round((p & 0xFF) * qMul) + qZp));
                }
                ByteBuffer inBuf = ByteBuffer.allocateDirect(inArr.length);
                inBuf.put(inArr);
                inBuf.rewind();

                byte[] rawU8;
                int outH, outW;
                try (OnnxTensor inTensor = OnnxTensor.createTensor(
                             depthQnn.env, inBuf, new long[]{1, 3, inH, inW}, OnnxJavaType.UINT8);
                     OrtSession.Result res = depthQnn.session.run(
                             Collections.singletonMap(depthQnn.inputName, inTensor))) {
                    OnnxTensor outTensor = (OnnxTensor) res.get(0);
                    long[] os = outTensor.getInfo().getShape(); // [1, 1, 256, 256]
                    outH = (int) os[os.length - 2];
                    outW = (int) os[os.length - 1];
                    rawU8 = new byte[outH * outW];
                    ByteBuffer ob = outTensor.getByteBuffer();
                    ob.rewind();
                    ob.get(rawU8);
                }

                int outN = outH * outW;
                int[] hist = new int[256];
                for (int i = 0; i < outN; i++) hist[rawU8[i] & 0xFF]++;
                int p2Target = Math.max(1, (int) (outN * 0.02f));
                int p98Target = Math.max(1, (int) (outN * 0.98f));
                int acc = 0, p2 = 0, p98 = 255;
                for (int v = 0; v < 256; v++) {
                    acc += hist[v];
                    if (acc >= p2Target) { p2 = v; break; }
                }
                acc = 0;
                for (int v = 0; v < 256; v++) {
                    acc += hist[v];
                    if (acc >= p98Target) { p98 = v; break; }
                }
                float invRange = 1.0f / Math.max(1.0f, p98 - p2);

                byte[] depthBytes = new byte[DEPTH_SIZE * DEPTH_SIZE];
                for (int y = 0; y < DEPTH_SIZE; y++) {
                    int sy = Math.min(outH - 1, (y * outH) / DEPTH_SIZE);
                    for (int x = 0; x < DEPTH_SIZE; x++) {
                        int sx = Math.min(outW - 1, (x * outW) / DEPTH_SIZE);
                        int v = rawU8[sy * outW + sx] & 0xFF;
                        float norm = Math.max(0f, Math.min(1f, (v - p2) * invRange));
                        depthBytes[y * DEPTH_SIZE + x] = (byte) Math.round(norm * 255f);
                    }
                }
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                Log.i(TAG, String.format("MIDAS_V2_DEPTH [provider=%s time=%.1fms]", depthQnn.providerName, ms));
                return new DepthResult(DEPTH_SIZE, DEPTH_SIZE, depthBytes, ms, depthQnn.providerName);
            } catch (Throwable e) {
                Log.w(TAG, "MiDaS-V2 QNN HTP failed: " + e.getMessage());
                return null;
            } finally {
                if (scaled != null && scaled != sourceBitmap) scaled.recycle();
            }
        }
    }

    // ---------------------------------------------------------------- 4. High-Zoom Super-Resolution (Real-ESRGAN-x4plus on Hexagon HTP)

    /**
     * Runs tiled 4x Real-ESRGAN-x4plus (w8a8 UINT8) natively on Qualcomm Hexagon HTP (NPU) ONLY on high
     * digital zoom crops (>= 4x), using higher input resolution + overlap tiling + subtle edge-protected
     * blending (8-20% SR, 80-92% optical) so noise is cleaned up without AI text/edge hallucination.
     */
    public static boolean enhanceHighZoomInPlace(Context context, Bitmap bitmap, float totalCropFactor) {
        if (context == null || bitmap == null || bitmap.isRecycled() || !bitmap.isMutable()
                || totalCropFactor < 4.0f) {
            return false;
        }
        synchronized (SR_LOCK) {
            if (!srInitAttempted) {
                srInitAttempted = true;
                srQnn = HexagonQnnRunner.openAssetDir(context, ESRGAN_QNN_DIR, "real_esrgan_x4plus");
            }
            if (srQnn == null) return false;

            Bitmap lowRes = null;
            Bitmap srFull = null;
            try {
                final long t0 = System.nanoTime();
                final int tileInH = (int) srQnn.inputShape[2];   // 128
                final int tileInW = (int) srQnn.inputShape[3];   // 128
                final int tileOutH = (int) srQnn.outputShapes[0][2]; // 512
                final int tileOutW = (int) srQnn.outputShapes[0][3]; // 512
                final int srScale = Math.max(1, tileOutW / Math.max(1, tileInW));

                int W = bitmap.getWidth(), H = bitmap.getHeight();
                // Use 8px overlap (stepIn=112 -> stepOut=448) and ~5x7 / 7x5 grid (~576x800 input -> 2304x3200 SR)
                // so small text & fine edges are preserved before 4x SR instead of crushed at 384x512.
                final int padIn = 8;
                final int padOut = padIn * srScale;
                final int stepInW = tileInW - 2 * padIn;
                final int stepInH = tileInH - 2 * padIn;
                final int stepOutW = stepInW * srScale;
                final int stepOutH = stepInH * srScale;

                int gridX, gridY;
                if (W >= H) {
                    gridX = Math.max(4, Math.min(7, (W + stepOutW - 1) / stepOutW));
                    gridY = Math.max(3, Math.min(5, (H + stepOutH - 1) / stepOutH));
                } else {
                    gridX = Math.max(3, Math.min(5, (W + stepOutW - 1) / stepOutW));
                    gridY = Math.max(4, Math.min(7, (H + stepOutH - 1) / stepOutH));
                }
                int lrW = gridX * stepInW + 2 * padIn;
                int lrH = gridY * stepInH + 2 * padIn;
                int hrW = gridX * stepOutW;
                int hrH = gridY * stepOutH;

                lowRes = Bitmap.createScaledBitmap(bitmap, lrW, lrH, true);
                int[] lrPx = new int[lrW * lrH];
                lowRes.getPixels(lrPx, 0, lrW, 0, 0, lrW, lrH);

                int[] hrPx = new int[hrW * hrH];
                final int inPlane = tileInW * tileInH;
                final int outPlane = tileOutW * tileOutH;
                ByteBuffer inBuf = ByteBuffer.allocateDirect(3 * inPlane);
                byte[] inArr = new byte[3 * inPlane];
                byte[] outArr = new byte[3 * outPlane];
                long[] inShape = {1, 3, tileInH, tileInW};

                for (int ty = 0; ty < gridY; ty++) {
                    for (int tx = 0; tx < gridX; tx++) {
                        int sx0 = tx * stepInW, sy0 = ty * stepInH;
                        int pIdx = 0;
                        for (int y = 0; y < tileInH; y++) {
                            int row = (sy0 + y) * lrW + sx0;
                            for (int x = 0; x < tileInW; x++) {
                                int p = lrPx[row + x];
                                inArr[pIdx]               = (byte) ((p >> 16) & 0xFF);
                                inArr[inPlane + pIdx]     = (byte) ((p >> 8) & 0xFF);
                                inArr[2 * inPlane + pIdx] = (byte) (p & 0xFF);
                                pIdx++;
                            }
                        }
                        inBuf.rewind();
                        inBuf.put(inArr);
                        inBuf.rewind();

                        try (OnnxTensor inTensor = OnnxTensor.createTensor(
                                     srQnn.env, inBuf, inShape, OnnxJavaType.UINT8);
                             OrtSession.Result res = srQnn.session.run(
                                     Collections.singletonMap(srQnn.inputName, inTensor))) {
                            ByteBuffer ob = ((OnnxTensor) res.get(0)).getByteBuffer();
                            ob.rewind();
                            ob.get(outArr);
                        }

                        // Copy only the seamless inner region [padOut .. tileOut - padOut)
                        int dx0 = tx * stepOutW, dy0 = ty * stepOutH;
                        for (int y = 0; y < stepOutH; y++) {
                            int srcRow = (y + padOut) * tileOutW + padOut;
                            int dstRow = (dy0 + y) * hrW + dx0;
                            for (int x = 0; x < stepOutW; x++) {
                                int oIdx = srcRow + x;
                                int r = outArr[oIdx] & 0xFF;
                                int g = outArr[outPlane + oIdx] & 0xFF;
                                int b = outArr[2 * outPlane + oIdx] & 0xFF;
                                hrPx[dstRow + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                            }
                        }
                    }
                }

                Bitmap hrBmp = Bitmap.createBitmap(hrPx, hrW, hrH, Bitmap.Config.ARGB_8888);
                srFull = (hrW == W && hrH == H) ? hrBmp : Bitmap.createScaledBitmap(hrBmp, W, H, true);
                if (srFull != hrBmp) hrBmp.recycle();

                // Subtle edge & hallucination-protected blend:
                // - Flat/noisy regions: up to 20% SR (w=51/256) to clean high-ISO zoom grain naturally
                // - High-divergence pixels (where GAN tries to warp small text/edges): drop down to 8% (w=20/256)
                int[] origPx = new int[W * H];
                int[] srPx = new int[W * H];
                bitmap.getPixels(origPx, 0, W, 0, 0, W, H);
                srFull.getPixels(srPx, 0, W, 0, 0, W, H);
                for (int i = 0; i < origPx.length; i++) {
                    int a = origPx[i], b = srPx[i];
                    int ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;
                    int br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;
                    int diff = Math.abs(ar - br) + Math.abs(ag - bg) + Math.abs(ab - bb);
                    // diff <= 36 -> full subtle weight 51 (~20%); diff >= 120 -> protected weight 20 (~8%)
                    int wSr;
                    if (diff <= 36) {
                        wSr = 51;
                    } else if (diff >= 120) {
                        wSr = 20;
                    } else {
                        wSr = 51 - ((diff - 36) * 31) / 84;
                    }
                    int wOrig = 256 - wSr;
                    int r = (ar * wOrig + br * wSr) >> 8;
                    int g = (ag * wOrig + bg * wSr) >> 8;
                    int bl = (ab * wOrig + bb * wSr) >> 8;
                    origPx[i] = 0xFF000000 | (r << 16) | (g << 8) | bl;
                }
                bitmap.setPixels(origPx, 0, W, 0, 0, W, H);
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                Log.i(TAG, String.format("ESRGAN_ZOOM_SR [provider=%s zoom=%.1fx grid=%dx%d lr=%dx%d scale=%dx blend=8-20%% time=%.1fms]",
                        srQnn.providerName, totalCropFactor, gridX, gridY, lrW, lrH, srScale, ms));
                return true;
            } catch (Throwable e) {
                Log.w(TAG, "ESRGAN QNN HTP high-zoom SR skipped: " + e.getMessage());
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
