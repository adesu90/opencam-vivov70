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

/**
 * Qualcomm Hexagon NPU Full-Scene Semantic Masking Engine for iPhone 16 Mode.
 *
 * Runs two lightweight, official TFLite segmentation models via LiteRT + NNAPI Hexagon NPU:
 *   1. MLPerf Mobile DeepLabV3+ MobileNetV2 ADE20K (UINT8 QAT, 2.2 MB, 32 classes):
 *        - Sky (class 3)
 *        - Vegetation / Foliage / Grass / Plant / Field (classes 5, 10, 18, 30)
 *        - Water / Sea (classes 22, 27)
 *        - Mountain / Earth (classes 14, 17)
 *        - Architecture / Building / House / Wall / Road / Sidewalk (classes 1, 2, 7, 12, 26)
 *   2. Google MediaPipe DeepLabV3 PASCAL VOC (FP32, 2.7 MB, 21 classes):
 *        - Animals / Pets: bird(3), cat(8), cow(10), dog(12), horse(13), sheep(17)
 *
 * Produces unified 256x256 anti-aliased semantic masks (0..255) for edge-aware guided
 * photographic refinement in native C++. Zero AI texture generation or hallucination.
 */
public final class NpuSceneMasker {
    private static final String TAG = "NpuSceneMasker";
    private static final String ADE20K_ASSET = "models/segformer_base_float.tflite";
    private static final String VOC_ASSET = "models/fcn_resnet50_float.tflite";
    public static final int MASK_SIZE = 256;

    // Standard 0-indexed ADE20K 150-class IDs (used by Qualcomm AI Hub SegFormer-Base ADE20K)
    private static boolean isAdeSky(int c) {
        return c == 2; // sky
    }
    private static boolean isAdeVeg(int c) {
        return c == 4 || c == 9 || c == 17 || c == 29 || c == 66 || c == 72; // tree, grass, plant, field, flower, palm
    }
    private static boolean isAdeWater(int c) {
        return c == 21 || c == 26 || c == 60 || c == 109 || c == 113 || c == 128; // water, sea, river, pool, waterfall, lake
    }
    private static boolean isAdeEarth(int c) {
        return c == 13 || c == 16 || c == 34 || c == 46 || c == 68 || c == 94; // earth, mountain, rock, sand, hill, land
    }
    private static boolean isAdeArch(int c) {
        return c == 0 || c == 1 || c == 6 || c == 11 || c == 25 || c == 48 || c == 61; // wall, building, road, sidewalk, house, skyscraper, bridge
    }

    // PASCAL VOC 21-class animal/pet IDs (used by Qualcomm AI Hub FCN-ResNet50)
    private static final int[] VOC_ANIMAL_CLASSES = {3, 8, 10, 12, 13, 17};

    public static final class SceneMasks {
        public final int width;
        public final int height;
        public final byte[] skyMask;
        public final byte[] vegMask;
        public final byte[] waterMask;
        public final byte[] earthMask;
        public final byte[] archMask;
        public final byte[] animalMask;
        public final float skyCoverage;
        public final float vegCoverage;
        public final float waterCoverage;
        public final float earthCoverage;
        public final float archCoverage;
        public final float animalCoverage;
        public final double inferMs;
        public final String delegateName;

        SceneMasks(int width, int height,
                   byte[] skyMask, byte[] vegMask, byte[] waterMask,
                   byte[] earthMask, byte[] archMask, byte[] animalMask,
                   float skyCoverage, float vegCoverage, float waterCoverage,
                   float earthCoverage, float archCoverage, float animalCoverage,
                   double inferMs, String delegateName) {
            this.width = width;
            this.height = height;
            this.skyMask = skyMask;
            this.vegMask = vegMask;
            this.waterMask = waterMask;
            this.earthMask = earthMask;
            this.archMask = archMask;
            this.animalMask = animalMask;
            this.skyCoverage = skyCoverage;
            this.vegCoverage = vegCoverage;
            this.waterCoverage = waterCoverage;
            this.earthCoverage = earthCoverage;
            this.archCoverage = archCoverage;
            this.animalCoverage = animalCoverage;
            this.inferMs = inferMs;
            this.delegateName = delegateName;
        }

        public boolean hasAnySceneContent() {
            return skyCoverage >= 0.008f
                    || vegCoverage >= 0.010f
                    || waterCoverage >= 0.008f
                    || earthCoverage >= 0.010f
                    || archCoverage >= 0.015f
                    || animalCoverage >= 0.005f;
        }
    }

    private static final Object LOCK = new Object();
    private static Interpreter adeInterpreter = null;
    private static Delegate adeDelegate = null;
    private static String adeDelegateName = "NONE";
    private static boolean adeInitAttempted = false;

    private static Interpreter vocInterpreter = null;
    private static Delegate vocDelegate = null;
    private static String vocDelegateName = "NONE";
    private static boolean vocInitAttempted = false;

    private NpuSceneMasker() {}

    private static MappedByteBuffer loadModelFile(Context context, String assetPath) {
        try (AssetFileDescriptor afd = context.getAssets().openFd(assetPath);
             FileInputStream fis = new FileInputStream(afd.getFileDescriptor())) {
            FileChannel fc = fis.getChannel();
            return fc.map(FileChannel.MapMode.READ_ONLY, afd.getStartOffset(), afd.getDeclaredLength());
        } catch (Throwable e) {
            Log.w(TAG, "Unable to mmap model asset " + assetPath + ": " + e.getMessage());
            return null;
        }
    }

    private static Interpreter createInterpreter(MappedByteBuffer buf, String tag, String[] outDelegateName, Delegate[] outDelegate) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                NnApiDelegate.Options nnOpts = new NnApiDelegate.Options();
                nnOpts.setExecutionPreference(NnApiDelegate.Options.EXECUTION_PREFERENCE_SUSTAINED_SPEED);
                nnOpts.setAllowFp16(true);
                nnOpts.setUseNnapiCpu(false);
                NnApiDelegate nnDelegate = new NnApiDelegate(nnOpts);
                Interpreter.Options opts = new Interpreter.Options();
                opts.addDelegate(nnDelegate);
                opts.setNumThreads(4);
                Interpreter interp = new Interpreter(buf, opts);
                outDelegate[0] = nnDelegate;
                outDelegateName[0] = "NNAPI_NPU";
                Log.i(TAG, tag + " initialized on NNAPI_NPU in=" + Arrays.toString(interp.getInputTensor(0).shape())
                        + " (" + interp.getInputTensor(0).dataType() + ") out="
                        + Arrays.toString(interp.getOutputTensor(0).shape())
                        + " (" + interp.getOutputTensor(0).dataType() + ")");
                return interp;
            } catch (Throwable nnErr) {
                Log.w(TAG, tag + " NNAPI unavailable, falling back to XNNPACK_CPU: " + nnErr.getMessage());
            }
        }
        Interpreter.Options cpuOpts = new Interpreter.Options();
        cpuOpts.setNumThreads(4);
        cpuOpts.setUseXNNPACK(true);
        Interpreter interp = new Interpreter(buf, cpuOpts);
        outDelegate[0] = null;
        outDelegateName[0] = "XNNPACK_CPU";
        Log.i(TAG, tag + " initialized on XNNPACK_CPU in=" + Arrays.toString(interp.getInputTensor(0).shape())
                + " out=" + Arrays.toString(interp.getOutputTensor(0).shape()));
        return interp;
    }

    private static void ensureInitialized(Context context, boolean needVoc) {
        Context appCtx = context.getApplicationContext();
        if (!adeInitAttempted) {
            adeInitAttempted = true;
            try {
                MappedByteBuffer buf = loadModelFile(appCtx, ADE20K_ASSET);
                if (buf != null) {
                    String[] name = new String[1];
                    Delegate[] del = new Delegate[1];
                    adeInterpreter = createInterpreter(buf, "ADE20K", name, del);
                    adeDelegateName = name[0];
                    adeDelegate = del[0];
                }
            } catch (Throwable e) {
                Log.e(TAG, "Failed to init ADE20K interpreter: " + e.getMessage());
            }
        }
        if (needVoc && !vocInitAttempted) {
            vocInitAttempted = true;
            try {
                MappedByteBuffer buf = loadModelFile(appCtx, VOC_ASSET);
                if (buf != null) {
                    String[] name = new String[1];
                    Delegate[] del = new Delegate[1];
                    vocInterpreter = createInterpreter(buf, "VOC_ANIMAL", name, del);
                    vocDelegateName = name[0];
                    vocDelegate = del[0];
                }
            } catch (Throwable e) {
                Log.e(TAG, "Failed to init VOC interpreter: " + e.getMessage());
            }
        }
    }

    public static SceneMasks analyze(Context context, Bitmap sourceBitmap) {
        return analyze(context, sourceBitmap, true);
    }

    /**
     * Runs SegFormer-Base ADE20K always, and runs heavy FCN-ResNet50 (126 MB) ONLY when
     * {@code runAnimalModel} is true (e.g. when ConvNeXt-Base detects an animal in the frame).
     */
    public static SceneMasks analyze(Context context, Bitmap sourceBitmap, boolean runAnimalModel) {
        if (context == null || sourceBitmap == null || sourceBitmap.isRecycled()) {
            return null;
        }
        synchronized (LOCK) {
            ensureInitialized(context, runAnimalModel);
            if (adeInterpreter == null && (!runAnimalModel || vocInterpreter == null)) {
                return null;
            }
            final long t0 = System.nanoTime();
            final int M = MASK_SIZE * MASK_SIZE;
            byte[] skyMask = new byte[M];
            byte[] vegMask = new byte[M];
            byte[] waterMask = new byte[M];
            byte[] earthMask = new byte[M];
            byte[] archMask = new byte[M];
            byte[] animalMask = new byte[M];

            double skySum = 0, vegSum = 0, waterSum = 0, earthSum = 0, archSum = 0, animalSum = 0;

            // 1. Run ADE20K scene segmentation (Sky, Vegetation, Water/Sea, Mountain/Earth, Architecture)
            if (adeInterpreter != null) {
                Bitmap scaled = null;
                try {
                    Tensor inTensor = adeInterpreter.getInputTensor(0);
                    Tensor outTensor = adeInterpreter.getOutputTensor(0);
                    int[] inShape = inTensor.shape(); // [1, H, W, 3]
                    int inH = inShape[1];
                    int inW = inShape[2];
                    DataType inType = inTensor.dataType();

                    scaled = Bitmap.createScaledBitmap(sourceBitmap, inW, inH, true);
                    int[] px = new int[inW * inH];
                    scaled.getPixels(px, 0, inW, 0, 0, inW, inH);

                    ByteBuffer inBuf;
                    if (inType == DataType.UINT8) {
                        inBuf = ByteBuffer.allocateDirect(inW * inH * 3);
                        inBuf.order(ByteOrder.nativeOrder());
                        for (int p : px) {
                            inBuf.put((byte) ((p >> 16) & 0xFF));
                            inBuf.put((byte) ((p >> 8) & 0xFF));
                            inBuf.put((byte) (p & 0xFF));
                        }
                    } else {
                        // Qualcomm AI Hub SegFormer-Base expects RGB float32 in [0.0, 1.0]
                        inBuf = ByteBuffer.allocateDirect(inW * inH * 3 * 4);
                        inBuf.order(ByteOrder.nativeOrder());
                        final float inv255 = 1.0f / 255.0f;
                        for (int p : px) {
                            inBuf.putFloat(((p >> 16) & 0xFF) * inv255);
                            inBuf.putFloat(((p >> 8) & 0xFF) * inv255);
                            inBuf.putFloat((p & 0xFF) * inv255);
                        }
                    }
                    inBuf.rewind();

                    int[] outShape = outTensor.shape();
                    DataType outType = outTensor.dataType();
                    int outH = outShape[1];
                    int outW = outShape[2];
                    int outC = (outShape.length >= 4) ? outShape[3] : 1;
                    int elemBytes = (outType == DataType.INT64) ? 8
                            : ((outType == DataType.INT32 || outType == DataType.FLOAT32) ? 4 : 1);
                    ByteBuffer outBuf = ByteBuffer.allocateDirect(outH * outW * outC * elemBytes);
                    outBuf.order(ByteOrder.nativeOrder());

                    adeInterpreter.run(inBuf, outBuf);
                    outBuf.rewind();

                    // Extract argmax class map [outH * outW]
                    int[] clsMap = new int[outH * outW];
                    if (outC == 1) {
                        if (outType == DataType.INT64) {
                            for (int i = 0; i < clsMap.length; i++) clsMap[i] = (int) outBuf.getLong();
                        } else if (outType == DataType.INT32) {
                            for (int i = 0; i < clsMap.length; i++) clsMap[i] = outBuf.getInt();
                        } else {
                            for (int i = 0; i < clsMap.length; i++) clsMap[i] = outBuf.get() & 0xFF;
                        }
                    } else {
                        for (int i = 0; i < clsMap.length; i++) {
                            int bestC = 0;
                            float bestV = -1e30f;
                            for (int c = 0; c < outC; c++) {
                                float v = (outType == DataType.FLOAT32) ? outBuf.getFloat() : (outBuf.get() & 0xFF);
                                if (v > bestV) {
                                    bestV = v;
                                    bestC = c;
                                }
                            }
                            clsMap[i] = bestC;
                        }
                    }

                    // Anti-aliased downsample from [outW x outH] (e.g. 512x512) -> [256 x 256]
                    float scaleX = (float) outW / MASK_SIZE;
                    float scaleY = (float) outH / MASK_SIZE;
                    int blockX = Math.max(1, Math.round(scaleX));
                    int blockY = Math.max(1, Math.round(scaleY));
                    for (int y = 0; y < MASK_SIZE; y++) {
                        int sy0 = Math.min(outH - 1, (int) (y * scaleY));
                        for (int x = 0; x < MASK_SIZE; x++) {
                            int sx0 = Math.min(outW - 1, (int) (x * scaleX));
                            int skyC = 0, vegC = 0, watC = 0, earC = 0, arcC = 0, tot = 0;
                            for (int dy = 0; dy < blockY; dy++) {
                                int sy = Math.min(outH - 1, sy0 + dy);
                                int rowOff = sy * outW;
                                for (int dx = 0; dx < blockX; dx++) {
                                    int sx = Math.min(outW - 1, sx0 + dx);
                                    int cls = clsMap[rowOff + sx];
                                    tot++;
                                    if (isAdeSky(cls)) {
                                        skyC++;
                                    } else if (isAdeVeg(cls)) {
                                        vegC++;
                                    } else if (isAdeWater(cls)) {
                                        watC++;
                                    } else if (isAdeEarth(cls)) {
                                        earC++;
                                    } else if (isAdeArch(cls)) {
                                        arcC++;
                                    }
                                }
                            }
                            float inv = 1.0f / Math.max(1, tot);
                            int idx = y * MASK_SIZE + x;
                            float sp = skyC * inv;
                            float vp = vegC * inv;
                            float wp = watC * inv;
                            float ep = earC * inv;
                            float ap = arcC * inv;
                            skyMask[idx] = (byte) Math.round(sp * 255f);
                            vegMask[idx] = (byte) Math.round(vp * 255f);
                            waterMask[idx] = (byte) Math.round(wp * 255f);
                            earthMask[idx] = (byte) Math.round(ep * 255f);
                            archMask[idx] = (byte) Math.round(ap * 255f);
                            skySum += sp;
                            vegSum += vp;
                            waterSum += wp;
                            earthSum += ep;
                            archSum += ap;
                        }
                    }
                } catch (Throwable e) {
                    Log.w(TAG, "ADE20K inference failed: " + e.getMessage());
                } finally {
                    if (scaled != null && scaled != sourceBitmap) scaled.recycle();
                }
            }

            // 2. Run Qualcomm AI Hub FCN-ResNet50 (PASCAL VOC 21-class) ONLY when animal scan triggers
            if (runAnimalModel && vocInterpreter != null) {
                Bitmap scaled = null;
                try {
                    Tensor inTensor = vocInterpreter.getInputTensor(0);
                    Tensor outTensor = vocInterpreter.getOutputTensor(0);
                    int[] inShape = inTensor.shape(); // [1, 520, 520, 3]
                    int inH = inShape[1];
                    int inW = inShape[2];
                    scaled = Bitmap.createScaledBitmap(sourceBitmap, inW, inH, true);
                    int[] px = new int[inW * inH];
                    scaled.getPixels(px, 0, inW, 0, 0, inW, inH);

                    // Qualcomm AI Hub FCN-ResNet50 expects RGB float32 in [0.0, 1.0]
                    ByteBuffer inBuf = ByteBuffer.allocateDirect(inW * inH * 3 * 4);
                    inBuf.order(ByteOrder.nativeOrder());
                    final float inv255 = 1.0f / 255.0f;
                    for (int p : px) {
                        inBuf.putFloat(((p >> 16) & 0xFF) * inv255);
                        inBuf.putFloat(((p >> 8) & 0xFF) * inv255);
                        inBuf.putFloat((p & 0xFF) * inv255);
                    }
                    inBuf.rewind();

                    int[] outShape = outTensor.shape(); // [1, 520, 520] UINT8 or [1, H, W, 21] FLOAT32
                    DataType outType = outTensor.dataType();
                    int outH = outShape[1];
                    int outW = outShape[2];
                    int outC = (outShape.length >= 4) ? outShape[3] : 1;
                    int elemBytes = (outType == DataType.FLOAT32 || outType == DataType.INT32) ? 4
                            : (outType == DataType.INT64 ? 8 : 1);
                    ByteBuffer outBuf = ByteBuffer.allocateDirect(outH * outW * outC * elemBytes);
                    outBuf.order(ByteOrder.nativeOrder());
                    vocInterpreter.run(inBuf, outBuf);
                    outBuf.rewind();

                    int[] vocCls = new int[outH * outW];
                    if (outC == 1) {
                        if (outType == DataType.UINT8) {
                            for (int i = 0; i < vocCls.length; i++) vocCls[i] = outBuf.get() & 0xFF;
                        } else if (outType == DataType.INT32) {
                            for (int i = 0; i < vocCls.length; i++) vocCls[i] = outBuf.getInt();
                        } else if (outType == DataType.INT64) {
                            for (int i = 0; i < vocCls.length; i++) vocCls[i] = (int) outBuf.getLong();
                        }
                    } else {
                        for (int i = 0; i < vocCls.length; i++) {
                            int bestC = 0;
                            float bestV = -1e30f;
                            for (int c = 0; c < outC; c++) {
                                float v = (outType == DataType.FLOAT32) ? outBuf.getFloat() : (outBuf.get() & 0xFF);
                                if (v > bestV) { bestV = v; bestC = c; }
                            }
                            vocCls[i] = bestC;
                        }
                    }

                    // Anti-aliased downsample [520x520] -> [256x256]
                    float vScaleX = (float) outW / MASK_SIZE;
                    float vScaleY = (float) outH / MASK_SIZE;
                    int vBlockX = Math.max(1, Math.round(vScaleX));
                    int vBlockY = Math.max(1, Math.round(vScaleY));
                    for (int y = 0; y < MASK_SIZE; y++) {
                        int sy0 = Math.min(outH - 1, (int) (y * vScaleY));
                        for (int x = 0; x < MASK_SIZE; x++) {
                            int sx0 = Math.min(outW - 1, (int) (x * vScaleX));
                            int animC = 0, tot = 0;
                            for (int dy = 0; dy < vBlockY; dy++) {
                                int rowOff = Math.min(outH - 1, sy0 + dy) * outW;
                                for (int dx = 0; dx < vBlockX; dx++) {
                                    int cls = vocCls[rowOff + Math.min(outW - 1, sx0 + dx)];
                                    tot++;
                                    for (int ac : VOC_ANIMAL_CLASSES) {
                                        if (cls == ac) { animC++; break; }
                                    }
                                }
                            }
                            float prob = (float) animC / Math.max(1, tot);
                            int idx = y * MASK_SIZE + x;
                            animalMask[idx] = (byte) Math.round(prob * 255f);
                            animalSum += prob;
                        }
                    }
                } catch (Throwable e) {
                    Log.w(TAG, "VOC animal inference failed: " + e.getMessage());
                } finally {
                    if (scaled != null && scaled != sourceBitmap) scaled.recycle();
                }
            }

            double inferMs = (System.nanoTime() - t0) / 1_000_000.0;
            String delStr = adeDelegateName + "/" + (runAnimalModel ? vocDelegateName : "SKIP");
            return new SceneMasks(
                    MASK_SIZE, MASK_SIZE,
                    skyMask, vegMask, waterMask, earthMask, archMask, animalMask,
                    (float) (skySum / M), (float) (vegSum / M), (float) (waterSum / M),
                    (float) (earthSum / M), (float) (archSum / M), (float) (animalSum / M),
                    inferMs, delStr);
        }
    }

    /**
     * Runs FCN-ResNet50 on-demand when an animal is detected after SegFormer-Base has already finished,
     * returning a new SceneMasks with the populated animalMask.
     */
    public static SceneMasks populateAnimalMask(Context context, Bitmap sourceBitmap, SceneMasks existing) {
        if (context == null || sourceBitmap == null || sourceBitmap.isRecycled() || existing == null) {
            return existing;
        }
        synchronized (LOCK) {
            ensureInitialized(context, true);
            if (vocInterpreter == null) {
                return existing;
            }
            final long t0 = System.nanoTime();
            final int M = MASK_SIZE * MASK_SIZE;
            byte[] animalMask = new byte[M];
            double animalSum = 0;
            Bitmap scaled = null;
            try {
                Tensor inTensor = vocInterpreter.getInputTensor(0);
                Tensor outTensor = vocInterpreter.getOutputTensor(0);
                int[] inShape = inTensor.shape();
                int inH = inShape[1];
                int inW = inShape[2];
                scaled = Bitmap.createScaledBitmap(sourceBitmap, inW, inH, true);
                int[] px = new int[inW * inH];
                scaled.getPixels(px, 0, inW, 0, 0, inW, inH);

                ByteBuffer inBuf = ByteBuffer.allocateDirect(inW * inH * 3 * 4);
                inBuf.order(ByteOrder.nativeOrder());
                final float inv255 = 1.0f / 255.0f;
                for (int p : px) {
                    inBuf.putFloat(((p >> 16) & 0xFF) * inv255);
                    inBuf.putFloat(((p >> 8) & 0xFF) * inv255);
                    inBuf.putFloat((p & 0xFF) * inv255);
                }
                inBuf.rewind();

                int[] outShape = outTensor.shape();
                DataType outType = outTensor.dataType();
                int outH = outShape[1];
                int outW = outShape[2];
                int outC = (outShape.length >= 4) ? outShape[3] : 1;
                int elemBytes = (outType == DataType.FLOAT32 || outType == DataType.INT32) ? 4
                        : (outType == DataType.INT64 ? 8 : 1);
                ByteBuffer outBuf = ByteBuffer.allocateDirect(outH * outW * outC * elemBytes);
                outBuf.order(ByteOrder.nativeOrder());
                vocInterpreter.run(inBuf, outBuf);
                outBuf.rewind();

                int[] vocCls = new int[outH * outW];
                if (outC == 1) {
                    if (outType == DataType.UINT8) {
                        for (int i = 0; i < vocCls.length; i++) vocCls[i] = outBuf.get() & 0xFF;
                    } else if (outType == DataType.INT32) {
                        for (int i = 0; i < vocCls.length; i++) vocCls[i] = outBuf.getInt();
                    } else if (outType == DataType.INT64) {
                        for (int i = 0; i < vocCls.length; i++) vocCls[i] = (int) outBuf.getLong();
                    }
                } else {
                    for (int i = 0; i < vocCls.length; i++) {
                        int bestC = 0;
                        float bestV = -1e30f;
                        for (int c = 0; c < outC; c++) {
                            float v = (outType == DataType.FLOAT32) ? outBuf.getFloat() : (outBuf.get() & 0xFF);
                            if (v > bestV) { bestV = v; bestC = c; }
                        }
                        vocCls[i] = bestC;
                    }
                }

                float vScaleX = (float) outW / MASK_SIZE;
                float vScaleY = (float) outH / MASK_SIZE;
                int vBlockX = Math.max(1, Math.round(vScaleX));
                int vBlockY = Math.max(1, Math.round(vScaleY));
                for (int y = 0; y < MASK_SIZE; y++) {
                    int sy0 = Math.min(outH - 1, (int) (y * vScaleY));
                    for (int x = 0; x < MASK_SIZE; x++) {
                        int sx0 = Math.min(outW - 1, (int) (x * vScaleX));
                        int animC = 0, tot = 0;
                        for (int dy = 0; dy < vBlockY; dy++) {
                            int rowOff = Math.min(outH - 1, sy0 + dy) * outW;
                            for (int dx = 0; dx < vBlockX; dx++) {
                                int cls = vocCls[rowOff + Math.min(outW - 1, sx0 + dx)];
                                tot++;
                                for (int ac : VOC_ANIMAL_CLASSES) {
                                    if (cls == ac) { animC++; break; }
                                }
                            }
                        }
                        float prob = (float) animC / Math.max(1, tot);
                        int idx = y * MASK_SIZE + x;
                        animalMask[idx] = (byte) Math.round(prob * 255f);
                        animalSum += prob;
                    }
                }
            } catch (Throwable e) {
                Log.w(TAG, "On-demand VOC animal inference failed: " + e.getMessage());
                return existing;
            } finally {
                if (scaled != null && scaled != sourceBitmap) scaled.recycle();
            }
            double addMs = (System.nanoTime() - t0) / 1_000_000.0;
            return new SceneMasks(
                    existing.width, existing.height,
                    existing.skyMask, existing.vegMask, existing.waterMask,
                    existing.earthMask, existing.archMask, animalMask,
                    existing.skyCoverage, existing.vegCoverage, existing.waterCoverage,
                    existing.earthCoverage, existing.archCoverage, (float) (animalSum / M),
                    existing.inferMs + addMs, adeDelegateName + "/" + vocDelegateName);
        }
    }
}
