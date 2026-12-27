package net.sourceforge.opencamera.ultraraw;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Random;
import org.junit.Test;

public class HalfResDenoiseTest {
    private static final int W = 64, H = 48;

    private static int gray(int v) {
        return 0xFF000000 | v << 16 | v << 8 | v;
    }

    @Test
    public void tileWeightsSumToOneForPhotoSizes() {
        for (int size : new int[]{1536, 2048, 2040, 256, 300, 500}) {
            int[] starts = NpuRestorationEngine.tileStarts(size, 256, 240);
            float[] sum = new float[size];
            for (int t = 0; t < starts.length; t++) {
                float[] w = HalfResDenoise.window(starts, t, 256);
                for (int i = 0; i < 256; i++) sum[starts[t] + i] += w[i];
            }
            for (float s : sum) assertEquals("size " + size, 1f, s, 1e-3f);
        }
    }

    @Test
    public void flatImageIsUnchanged() {
        int[] px = new int[W * H];
        java.util.Arrays.fill(px, 0xFF406080);
        int[] before = px.clone();
        HalfResDenoise.apply(px, W, H, HalfResDenoise.downscale(px, W, H), HalfResDenoise.downscale(px, W, H), HalfResDenoise.Tuning.NORMAL, false);
        assertArrayEquals(before, px);
    }

    @Test
    public void noiseOnFlatWallIsReducedButNotErased() {
        Random r = new Random(1);
        int[] px = new int[W * H];
        for (int i = 0; i < px.length; i++) px[i] = gray(100 + (int) Math.round(8 * r.nextGaussian()));
        float[][] clean = new float[3][W * H / 4];
        for (float[] c : clean) java.util.Arrays.fill(c, 100f);
        double before = deviation(px);
        HalfResDenoise.apply(px, W, H, HalfResDenoise.downscale(px, W, H), clean, HalfResDenoise.Tuning.NORMAL, false);
        double ratio = deviation(px) / before;
        assertTrue("ratio " + ratio, ratio > 0.3 && ratio < 0.6);
    }

    @Test
    public void sharpEdgeKeepsItsContrast() {
        int[] px = new int[W * H];
        for (int i = 0; i < px.length; i++) px[i] = gray(i % W < 33 ? 60 : 180);
        HalfResDenoise.apply(px, W, H, HalfResDenoise.downscale(px, W, H), HalfResDenoise.downscale(px, W, H), HalfResDenoise.Tuning.NORMAL, false);
        int step = (px[20 * W + 33] & 0xFF) - (px[20 * W + 32] & 0xFF);
        assertTrue("step " + step, step > 105);
    }

    private static double deviation(int[] px) {
        double s = 0;
        for (int p : px) s += Math.pow((p & 0xFF) - 100, 2);
        return Math.sqrt(s / px.length);
    }

    @Test public void darkSceneRemovesMoreFineGrain() {
        final int w = 64, h = 64;
        final int[] lit = new int[w * h];
        for (int i = 0; i < lit.length; i++) {
            final int v = (i % w + i / w) % 2 == 0 ? 90 : 110; // 1 px grain around 100
            lit[i] = 0xFF000000 | v << 16 | v << 8 | v;
        }
        final int[] dark = lit.clone();
        final float[][] low = HalfResDenoise.downscale(lit, w, h);
        HalfResDenoise.apply(lit, w, h, HalfResDenoise.downscale(lit, w, h), HalfResDenoise.downscale(lit, w, h), HalfResDenoise.Tuning.NORMAL, false);
        HalfResDenoise.apply(dark, w, h, low, HalfResDenoise.downscale(dark, w, h), HalfResDenoise.Tuning.DARK, false);
        final int i = 32 * w + 32;
        assertEquals(95, lit[i] & 0xFF, 1);
        assertEquals(98, dark[i] & 0xFF, 1);
    }

    @Test public void longerExposureKeepsFaintLetteringBetter() {
        assertTrue(faintLineContrast(HalfResDenoise.Tuning.LONGER_EXPOSURE)
                > faintLineContrast(HalfResDenoise.Tuning.NORMAL) + 2);
    }

    /** Contrast left of a faint 4 px stripe pattern that the network halved. */
    private static int faintLineContrast(HalfResDenoise.Tuning tuning) {
        final int[] px = new int[W * H], soft = new int[W * H];
        for (int i = 0; i < px.length; i++) {
            px[i] = gray(i % W / 4 % 2 == 0 ? 110 : 140);
            soft[i] = gray(i % W / 4 % 2 == 0 ? 117 : 133);
        }
        HalfResDenoise.apply(px, W, H, HalfResDenoise.downscale(px, W, H), HalfResDenoise.downscale(soft, W, H), tuning, false);
        return (px[20 * W + 30] & 0xFF) - (px[20 * W + 26] & 0xFF);
    }

    /** A teal band that the network tinted yellow as a whole must get its colour back. */
    @Test public void colourOfASurfaceDoesNotBleed() {
        final int[] px = new int[W * H], tinted = new int[W * H];
        java.util.Arrays.fill(px, 0xFF105A3A);
        java.util.Arrays.fill(tinted, 0xFF305416); // about the same brightness
        final int[] old = px.clone();
        final float[][] low = HalfResDenoise.downscale(px, W, H);
        HalfResDenoise.apply(px, W, H, low, HalfResDenoise.downscale(tinted, W, H), HalfResDenoise.Tuning.LONGER_EXPOSURE, true);
        HalfResDenoise.apply(old, W, H, low, HalfResDenoise.downscale(tinted, W, H), HalfResDenoise.Tuning.LONGER_EXPOSURE, false);
        final int i = 20 * W + 30;
        assertEquals(0x3A, px[i] & 0xFF, 6);
        assertTrue("without the limit it bleeds", (old[i] & 0xFF) < 0x3A - 20);
    }

    /** Colour grain is still removed as before. */
    @Test public void colourGrainIsStillRemoved() {
        final Random r = new Random(1);
        final int[] px = new int[W * H];
        for (int i = 0; i < px.length; i++) px[i] = 0xFF000000 | 100 + (int) Math.round(8 * r.nextGaussian()) << 16 | 100 << 8 | 100 + (int) Math.round(8 * r.nextGaussian());
        final float[][] low = HalfResDenoise.downscale(px, W, H), clean = new float[3][W * H / 4];
        for (float[] c : clean) java.util.Arrays.fill(c, 100f);
        for (float[] c : HalfResDenoise.colourBleed(low, clean, W / 2, H / 2)) for (float v : c) assertEquals(0f, v, 0.01f);
    }
}
