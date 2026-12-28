package net.sourceforge.opencamera.ultraraw;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.os.Build;
import android.util.Log;

import org.tensorflow.lite.Delegate;
import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.nnapi.NnApiDelegate;

import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;

/**
 * Qualcomm Hexagon NPU semantic masking engine powered by Google LiteRT + NNAPI Delegate.
 *
 * Uses MediaPipe's multiclass segmentation model (256x256, 6 classes:
 *   0=Background, 1=Hair, 2=Body-skin, 3=Face-skin, 4=Clothes, 5=Others)
 * strictly to produce smooth semantic masks (subjectMask & skinMask).
 *
 * NEVER generates, hallucinates, or paints textures — masks are used only for
 * natural mirrorless optical adjustments:
 *   - Subject-aware backlight fill light (lifts dark backlit faces/subjects without flattening sky)
 *   - True NPU skin-tone protection (keeps skin tones natural even in Sony Vivid profile)
 */
public final class NpuSemanticMasker {
    private static final String TAG = "NpuSemanticMasker";
    private static final String MODEL_ASSET = "models/selfie_multiclass_256x256.tflite";
    public static final int MASK_SIZE = 256;
    private static final int NUM_CLASSES = 6;

    public static final class SemanticMasks {
        public final int width;
        public final int height;
        /** 0..255 confidence that pixel belongs to foreground subject (hair/skin/clothes/others). */
        public final byte[] subjectMask;
        /** 0..255 confidence that pixel belongs to human skin (face-skin + body-skin). */
        public final byte[] skinMask;
        /** 0..255 confidence that pixel belongs to face skin only. */
        public final byte[] faceMask;
        /** 0..255 confidence that pixel is hair (used by Portrait bokeh to guard wispy strands). */
        public final byte[] hairMask;
        public final float subjectCoverage;
        public final float skinCoverage;
        public final double inferMs;
        public final String delegateName;

        SemanticMasks(int width, int height, byte[] subjectMask, byte[] skinMask, byte[] faceMask,
                      byte[] hairMask, float subjectCoverage, float skinCoverage, double inferMs, String delegateName) {
            this.width = width;
            this.height = height;
            this.subjectMask = subjectMask;
            this.skinMask = skinMask;
            this.faceMask = faceMask;
            this.hairMask = hairMask;
            this.subjectCoverage = subjectCoverage;
            this.skinCoverage = skinCoverage;
            this.inferMs = inferMs;
            this.delegateName = delegateName;
        }
    }

    private static final Object LOCK = new Object();
    private static Interpreter interpreter = null;
    private static Delegate activeDelegate = null;
    private static String activeDelegateName = "NONE";
    private static boolean initAttempted = false;

    private NpuSemanticMasker() {}

    private static boolean ensureInitialized(Context context) {
        if (interpreter != null) return true;
        if (initAttempted || context == null) return false;
        initAttempted = true;

        try {
            MappedByteBuffer modelBuffer = loadModelFile(context.getApplicationContext(), MODEL_ASSET);
            if (modelBuffer == null) {
                Log.w(TAG, "NPU semantic model asset not found: " + MODEL_ASSET);
                return false;
            }

            // Prefer Qualcomm Hexagon NPU via NNAPI Delegate on Android 10+ (API 29+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    NnApiDelegate.Options nnOpts = new NnApiDelegate.Options();
                    nnOpts.setExecutionPreference(NnApiDelegate.Options.EXECUTION_PREFERENCE_SUSTAINED_SPEED);
                    nnOpts.setAllowFp16(true);
                    nnOpts.setUseNnapiCpu(false); // Force hardware NPU/DSP accelerator, else clean fallback
                    NnApiDelegate nnDelegate = new NnApiDelegate(nnOpts);

                    Interpreter.Options opts = new Interpreter.Options();
                    opts.addDelegate(nnDelegate);
                    opts.setNumThreads(4);
                    interpreter = new Interpreter(modelBuffer, opts);
                    activeDelegate = nnDelegate;
                    activeDelegateName = "NNAPI_NPU";
                    Log.i(TAG, "LiteRT Hexagon NPU engine initialized (delegate=NNAPI_NPU)");
                    return true;
                } catch (Throwable nnErr) {
                    Log.w(TAG, "NNAPI NPU delegate unavailable, falling back to LiteRT XNNPACK CPU: " + nnErr.getMessage());
                }
            }

            // Clean fallback: LiteRT XNNPACK multi-threaded CPU
            Interpreter.Options cpuOpts = new Interpreter.Options();
            cpuOpts.setNumThreads(4);
            cpuOpts.setUseXNNPACK(true);
            interpreter = new Interpreter(modelBuffer, cpuOpts);
            activeDelegateName = "XNNPACK_CPU";
            Log.i(TAG, "LiteRT semantic engine initialized (delegate=XNNPACK_CPU)");
            return true;
        } catch (Throwable e) {
            Log.e(TAG, "Failed to initialize NpuSemanticMasker: " + e.getMessage());
            return false;
        }
    }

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

    /** Loads the model ahead of the first photo. */
    static void prewarm(Context context) {
        synchronized (LOCK) {
            ensureInitialized(context);
        }
    }

    /**
     * Runs 256x256 semantic segmentation on the Hexagon NPU to extract soft subject & skin masks.
     * Returns null safely if the model/runtime is unavailable.
     */
    public static SemanticMasks analyze(Context context, Bitmap sourceBitmap) {
        if (context == null || sourceBitmap == null || sourceBitmap.isRecycled()) {
            return null;
        }
        final Bitmap scaled = Bitmap.createScaledBitmap(sourceBitmap, MASK_SIZE, MASK_SIZE, true);
        final int[] pixels = new int[MASK_SIZE * MASK_SIZE];
        scaled.getPixels(pixels, 0, MASK_SIZE, 0, 0, MASK_SIZE, MASK_SIZE);
        if (scaled != sourceBitmap) scaled.recycle();
        final float[] input = new float[pixels.length * 3];
        for (int i = 0; i < pixels.length; i++) {
            final int p = pixels[i];
            input[3 * i] = ((p >> 16) & 0xFF) * (1.0f / 255.0f);
            input[3 * i + 1] = ((p >> 8) & 0xFF) * (1.0f / 255.0f);
            input[3 * i + 2] = (p & 0xFF) * (1.0f / 255.0f);
        }
        return analyze(context, input);
    }

    /** Model input for a full-size photo, averaged so that its grain does not matter; null when that is not possible. */
    public static float[] averagedInput(Bitmap photo) {
        final float[] planar = UltraRawProcessor.shrink(photo, MASK_SIZE, MASK_SIZE);
        if (planar == null) return null;
        final int n = MASK_SIZE * MASK_SIZE;
        final float[] input = new float[3 * n];
        for (int i = 0; i < n; i++) for (int c = 0; c < 3; c++) input[3 * i + c] = planar[c * n + i] / 255f;
        return input;
    }

    /** The same for a prepared input: [256, 256, 3] in 0..1. */
    public static SemanticMasks analyze(Context context, float[] input) {
        if (input == null) return null;
        synchronized (LOCK) {
            if (!ensureInitialized(context)) {
                return null;
            }
            try {
                final long t0 = System.nanoTime();
                final int pixelCount = MASK_SIZE * MASK_SIZE;
                // Bulk copies: single putFloat()/getFloat() calls are slow
                ByteBuffer inputBuf = ByteBuffer.allocateDirect(input.length * 4).order(ByteOrder.nativeOrder());
                inputBuf.asFloatBuffer().put(input);

                // Output tensor: [1, 256, 256, 6] float32 class probabilities
                ByteBuffer outputBuf = ByteBuffer.allocateDirect(pixelCount * NUM_CLASSES * 4).order(ByteOrder.nativeOrder());

                interpreter.run(inputBuf, outputBuf);
                final float[] output = new float[pixelCount * NUM_CLASSES];
                outputBuf.rewind();
                outputBuf.asFloatBuffer().get(output);

                byte[] subjectMask = new byte[pixelCount];
                byte[] skinMask = new byte[pixelCount];
                byte[] faceMask = new byte[pixelCount];
                byte[] hairMask = new byte[pixelCount];
                double subjSum = 0.0;
                double skinSum = 0.0;

                for (int i = 0; i < pixelCount; i++) {
                    float bg = output[NUM_CLASSES * i];
                    float hair = output[NUM_CLASSES * i + 1];
                    float bodySkin = output[NUM_CLASSES * i + 2];
                    float faceSkin = output[NUM_CLASSES * i + 3];
                    float clothes = output[NUM_CLASSES * i + 4];
                    float others = output[NUM_CLASSES * i + 5];

                    // Softmax-normalized foreground & skin confidences
                    float total = bg + hair + bodySkin + faceSkin + clothes + others;
                    float subjProb;
                    float skinProb;
                    float faceProb;
                    float hairProb;
                    if (total > 0.9f && total < 1.1f && bg >= 0f && bg <= 1f) {
                        // Already probabilities
                        subjProb = Math.max(0f, Math.min(1f, 1.0f - bg));
                        skinProb = Math.max(0f, Math.min(1f, bodySkin + faceSkin));
                        faceProb = Math.max(0f, Math.min(1f, faceSkin));
                        hairProb = Math.max(0f, Math.min(1f, hair));
                    } else {
                        // Raw logits -> stable softmax
                        float maxL = Math.max(bg, Math.max(hair, Math.max(bodySkin, Math.max(faceSkin, Math.max(clothes, others)))));
                        float eBg = (float) Math.exp(bg - maxL);
                        float eHair = (float) Math.exp(hair - maxL);
                        float eBody = (float) Math.exp(bodySkin - maxL);
                        float eFace = (float) Math.exp(faceSkin - maxL);
                        float eCloth = (float) Math.exp(clothes - maxL);
                        float eOth = (float) Math.exp(others - maxL);
                        float invSum = 1.0f / Math.max(1e-6f, eBg + eHair + eBody + eFace + eCloth + eOth);
                        subjProb = Math.max(0f, Math.min(1f, 1.0f - eBg * invSum));
                        skinProb = Math.max(0f, Math.min(1f, (eBody + eFace) * invSum));
                        faceProb = Math.max(0f, Math.min(1f, eFace * invSum));
                        hairProb = Math.max(0f, Math.min(1f, eHair * invSum));
                    }

                    subjSum += subjProb;
                    skinSum += skinProb;
                    subjectMask[i] = (byte) Math.max(0, Math.min(255, Math.round(subjProb * 255.0f)));
                    skinMask[i] = (byte) Math.max(0, Math.min(255, Math.round(skinProb * 255.0f)));
                    faceMask[i] = (byte) Math.max(0, Math.min(255, Math.round(faceProb * 255.0f)));
                    hairMask[i] = (byte) Math.max(0, Math.min(255, Math.round(hairProb * 255.0f)));
                }

                double inferMs = (System.nanoTime() - t0) / 1_000_000.0;
                return new SemanticMasks(
                        MASK_SIZE, MASK_SIZE,
                        subjectMask, skinMask, faceMask, hairMask,
                        (float) (subjSum / pixelCount),
                        (float) (skinSum / pixelCount),
                        inferMs,
                        activeDelegateName);
            } catch (Throwable e) {
                Log.w(TAG, "NPU semantic inference failed: " + e.getMessage());
                return null;
            }
        }
    }
}
