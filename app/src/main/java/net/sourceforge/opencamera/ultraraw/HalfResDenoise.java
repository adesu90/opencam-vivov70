package net.sourceforge.opencamera.ultraraw;

import java.util.stream.IntStream;

/**
 * Pure maths around the half-resolution NAFNet pass. The network cleans everything coarser than
 * 2 px; the remaining 1-2 px band is only reduced, so natural grain stays and real detail is kept.
 */
final class HalfResDenoise {
    private static final float LUMA_MIX = 0.70f, TEXTURE_LUMA_MIX = 0.40f, CHROMA_MIX = 0.90f;
    /** Share of the 1-2 px luma band that is kept on flat surfaces / on edges and texture. */
    private static final float FINE_KEEP = 0.50f, TEXTURE_FINE_KEEP = 0.90f;
    /** The same in dark-scene bursts, where that band is mostly noise. */
    private static final float DARK_FINE_KEEP = 0.20f, DARK_TEXTURE_FINE_KEEP = 0.75f;
    private static final float TEXTURE_LO = 10f, TEXTURE_HI = 24f;
    private static final int TEXTURE_RADIUS = 2;

    private HalfResDenoise() {
    }

    /** 2x2 box average of an ARGB image into planar RGB (0..255). */
    static float[][] downscale(int[] argb, int width, int height) {
        final int w = width / 2, h = height / 2;
        final float[][] out = new float[3][w * h];
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                final int i = 2 * y * width + 2 * x;
                final int a = argb[i], b = argb[i + 1], c = argb[i + width], d = argb[i + width + 1];
                for (int ch = 0; ch < 3; ch++) {
                    final int s = 16 - 8 * ch;
                    out[ch][y * w + x] = (((a >> s) & 0xFF) + ((b >> s) & 0xFF) + ((c >> s) & 0xFF) + ((d >> s) & 0xFF)) * 0.25f;
                }
            }
        });
        return out;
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

    /**
     * 0 on flat surfaces .. 1 on edges and dense detail. Measured on the denoised image, so noise
     * does not count as texture: gradient relative to brightness, averaged over 5x5.
     */
    static float[] texture(float[][] rgb, int w, int h) {
        final float[] grad = new float[w * h], out = new float[w * h];
        IntStream.range(0, h).parallel().forEach(y -> {
            final int up = Math.max(0, y - 1) * w, down = Math.min(h - 1, y + 1) * w;
            for (int x = 0; x < w; x++) {
                final float gx = Math.abs(luma(rgb, y * w + Math.min(w - 1, x + 1)) - luma(rgb, y * w + Math.max(0, x - 1)));
                final float gy = Math.abs(luma(rgb, down + x) - luma(rgb, up + x));
                grad[y * w + x] = Math.max(gx, gy) * 128f / Math.max(24f, luma(rgb, y * w + x));
            }
        });
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                float sum = 0;
                for (int j = -TEXTURE_RADIUS; j <= TEXTURE_RADIUS; j++) {
                    final int row = Math.max(0, Math.min(h - 1, y + j)) * w;
                    for (int i = -TEXTURE_RADIUS; i <= TEXTURE_RADIUS; i++) sum += grad[row + Math.max(0, Math.min(w - 1, x + i))];
                }
                out[y * w + x] = Math.max(0f, Math.min(1f, (sum / 25f - TEXTURE_LO) / (TEXTURE_HI - TEXTURE_LO)));
            }
        });
        return out;
    }

    /**
     * Writes the denoised photo back into argb.
     * @param low half-resolution input of the network
     * @param clean output of the network for low; overwritten
     */
    static void apply(int[] argb, int width, int height, float[][] low, float[][] clean, boolean darkScene) {
        final float flatKeep = darkScene ? DARK_FINE_KEEP : FINE_KEEP;
        final float textureKeep = darkScene ? DARK_TEXTURE_FINE_KEEP : TEXTURE_FINE_KEEP;
        final int w = width / 2, h = height / 2;
        final float[] texture = texture(clean, w, h);
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int i = y * w; i < (y + 1) * w; i++) {
                final float dr = clean[0][i] - low[0][i], dg = clean[1][i] - low[1][i], db = clean[2][i] - low[2][i];
                final float dY = 0.299f * dr + 0.587f * dg + 0.114f * db;
                final float l = (LUMA_MIX + (TEXTURE_LUMA_MIX - LUMA_MIX) * texture[i]) * dY;
                clean[0][i] = l + CHROMA_MIX * (dr - dY);
                clean[1][i] = l + CHROMA_MIX * (dg - dY);
                clean[2][i] = l + CHROMA_MIX * (db - dY);
            }
        });
        IntStream.range(0, height).parallel().forEach(y -> {
            final float sy = Math.max(0f, Math.min(h - 1, (y + 0.5f) * 0.5f - 0.5f));
            final int y0 = (int) sy, y1 = Math.min(h - 1, y0 + 1);
            final float fy = sy - y0;
            for (int x = 0; x < width; x++) {
                final float sx = Math.max(0f, Math.min(w - 1, (x + 0.5f) * 0.5f - 0.5f));
                final int x0 = (int) sx, x1 = Math.min(w - 1, x0 + 1);
                final float fx = sx - x0;
                final int a = y0 * w + x0, b = y0 * w + x1, c = y1 * w + x0, d = y1 * w + x1;
                final float wa = (1 - fx) * (1 - fy), wb = fx * (1 - fy), wc = (1 - fx) * fy, wd = fx * fy;
                final int p = argb[y * width + x];
                final float r = (p >> 16) & 0xFF, g = (p >> 8) & 0xFF, bl = p & 0xFF;
                final float hr = r - (low[0][a] * wa + low[0][b] * wb + low[0][c] * wc + low[0][d] * wd);
                final float hg = g - (low[1][a] * wa + low[1][b] * wb + low[1][c] * wc + low[1][d] * wd);
                final float hb = bl - (low[2][a] * wa + low[2][b] * wb + low[2][c] * wc + low[2][d] * wd);
                final float hY = 0.299f * hr + 0.587f * hg + 0.114f * hb;
                final float t = texture[a] * wa + texture[b] * wb + texture[c] * wc + texture[d] * wd;
                final float fine = (flatKeep + (textureKeep - flatKeep) * t - 1f) * hY;
                argb[y * width + x] = (p & 0xFF000000)
                        | clamp255(r + clean[0][a] * wa + clean[0][b] * wb + clean[0][c] * wc + clean[0][d] * wd + fine - CHROMA_MIX * (hr - hY)) << 16
                        | clamp255(g + clean[1][a] * wa + clean[1][b] * wb + clean[1][c] * wc + clean[1][d] * wd + fine - CHROMA_MIX * (hg - hY)) << 8
                        | clamp255(bl + clean[2][a] * wa + clean[2][b] * wb + clean[2][c] * wc + clean[2][d] * wd + fine - CHROMA_MIX * (hb - hY));
            }
        });
    }

    private static float luma(float[][] rgb, int i) {
        return 0.299f * rgb[0][i] + 0.587f * rgb[1][i] + 0.114f * rgb[2][i];
    }

    private static int clamp255(float v) {
        return Math.max(0, Math.min(255, Math.round(v)));
    }
}
