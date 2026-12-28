package net.sourceforge.opencamera.ultraraw;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** The maths before and after the network is native: see ultra_raw_test.cpp. */
public class HalfResDenoiseTest {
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

    /** A 12MP photo needs only 3x4 tiles. */
    @Test
    public void photoNeedsTwelveTiles() {
        assertEquals(3, NpuRestorationEngine.tileStarts(HalfResDenoise.lowSize(3072), 256, 240).length);
        assertEquals(4, NpuRestorationEngine.tileStarts(HalfResDenoise.lowSize(4096), 256, 240).length);
    }

    /** Cutting an image into tiles and adding them up again gives the same image. */
    @Test
    public void tilesAddUpToTheImage() {
        final int w = 40, h = 30, tile = 16;
        final float[] image = new float[3 * w * h], sum = new float[image.length], in = new float[3 * tile * tile];
        for (int i = 0; i < image.length; i++) image[i] = i * 7 % 256;
        final int[] xs = NpuRestorationEngine.tileStarts(w, tile, 14), ys = NpuRestorationEngine.tileStarts(h, tile, 14);
        for (int ty = 0; ty < ys.length; ty++) for (int tx = 0; tx < xs.length; tx++) {
            HalfResDenoise.readTile(image, w, h, xs[tx], ys[ty], tile, in);
            HalfResDenoise.addTile(in, HalfResDenoise.window(xs, tx, tile), HalfResDenoise.window(ys, ty, tile), sum, w, h, xs[tx], ys[ty], tile);
        }
        assertArrayEquals(image, sum, 0.01f);
    }
}
