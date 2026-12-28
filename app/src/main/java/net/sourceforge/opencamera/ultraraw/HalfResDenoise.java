package net.sourceforge.opencamera.ultraraw;

import java.util.stream.IntStream;

/**
 * Tiling of the low-resolution NAFNet pass (1/4.2 of the photo); images are planar RGB, w x h, 0..255.
 * The heavy maths before and after the network is native, see ultra_raw_denoise.h.
 */
final class HalfResDenoise {
    private HalfResDenoise() {
    }

    /** Low-resolution length for a photo side: 3072x4096 becomes 731x975, which 3x4 tiles of the network just cover. */
    static int lowSize(int size) {
        return Math.round(size / 4.2f);
    }

    /** Copies the tile at (left, top) of a planar image w wide into in, scaled to 0..1. */
    static void readTile(float[] planar, int w, int h, int left, int top, int tile, float[] in) {
        IntStream.range(0, 3 * tile).parallel().forEach(row -> {
            final int from = (row / tile * h + top + row % tile) * w + left, to = row * tile;
            for (int x = 0; x < tile; x++) in[to + x] = planar[from + x] / 255f;
        });
    }

    /** Adds the network's output for the tile at (left, top) to a planar image w wide, weighted by window(). */
    static void addTile(float[] out, float[] wx, float[] wy, float[] planar, int w, int h, int left, int top, int tile) {
        IntStream.range(0, 3 * tile).parallel().forEach(row -> {
            final int from = row * tile, to = (row / tile * h + top + row % tile) * w + left;
            final float weight = wy[row % tile];
            for (int x = 0; x < tile; x++) planar[to + x] += 255f * out[from + x] * wx[x] * weight;
        });
    }

    /** Overlap weights of tile t along one axis; the weights of all tiles sum to 1 at every pixel. */
    static float[] window(int[] starts, int t, int tile) {
        final float[] w = new float[tile];
        final int before = t > 0 ? starts[t - 1] + tile - starts[t] : 0;
        final int after = t < starts.length - 1 ? starts[t] + tile - starts[t + 1] : 0;
        for (int i = 0; i < tile; i++) {
            float v = 1f;
            if (i < before) v -= 1f - (i + 0.5f) / before;
            if (i >= tile - after) v -= 1f - (tile - i - 0.5f) / after;
            w[i] = Math.max(0f, v);
        }
        return w;
    }
}
