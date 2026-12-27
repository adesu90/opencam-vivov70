package net.sourceforge.opencamera.ultraraw;

import java.util.stream.IntStream;

/**
 * Pure maths around the half-resolution NAFNet pass. The network cleans everything coarser than
 * 2 px; the remaining 1-2 px band is only reduced, so natural grain stays and real detail is kept.
 */
final class HalfResDenoise {
    private static final float LUMA_MIX = 0.70f, CHROMA_MIX = 0.90f;

    enum Tuning {
        NORMAL(0.50f, 0.90f, 0.40f, 10f, 24f),
        /** Dark-scene bursts, where the 1-2 px band is mostly noise. */
        DARK(0.20f, 0.75f, 0.40f, 10f, 24f),
        /** Dim scenes with the longer exposure: cleaner input, so faint lettering is left alone. */
        LONGER_EXPOSURE(0.50f, 1.00f, 0.20f, 6f, 16f);

        /** Share of the 1-2 px luma band that is kept on flat surfaces / on edges and texture. */
        final float fineKeep, textureFineKeep;
        /** Share of the network's luma used on edges and texture. */
        final float textureLumaMix;
        /** Relative gradient where texture starts / counts fully. */
        final float textureLo, textureHi;

        Tuning(float fineKeep, float textureFineKeep, float textureLumaMix, float textureLo, float textureHi) {
            this.fineKeep = fineKeep;
            this.textureFineKeep = textureFineKeep;
            this.textureLumaMix = textureLumaMix;
            this.textureLo = textureLo;
            this.textureHi = textureHi;
        }
    }

    private static final int TEXTURE_RADIUS = 2;
    private static final float BLEED_LIMIT = 6f;
    /** Squared differences at which a neighbour no longer counts as the same surface (sigma 8 / 14). */
    private static final float SAME_LUMA = 6f * 8f * 8f, SAME_COLOUR = 6f * 14f * 14f;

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
    static float[] texture(float[][] rgb, int w, int h, Tuning tuning) {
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
                out[y * w + x] = Math.max(0f, Math.min(1f, (sum / 25f - tuning.textureLo) / (tuning.textureHi - tuning.textureLo)));
            }
        });
        return out;
    }

    /**
     * Writes the denoised photo back into argb.
     * @param low half-resolution input of the network
     * @param clean output of the network for low; overwritten
     * @param keepColour stop the network from bleeding the colour of one surface into another
     */
    static void apply(int[] argb, int width, int height, float[][] low, float[][] clean, Tuning tuning, boolean keepColour) {
        final float flatKeep = tuning.fineKeep, textureKeep = tuning.textureFineKeep;
        final int w = width / 2, h = height / 2;
        final float[] texture = texture(clean, w, h, tuning);
        final float[][] bleed = keepColour ? colourBleed(low, clean, w, h) : null;
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int i = y * w; i < (y + 1) * w; i++) {
                final float dr = clean[0][i] - low[0][i], dg = clean[1][i] - low[1][i], db = clean[2][i] - low[2][i];
                final float dY = 0.299f * dr + 0.587f * dg + 0.114f * db;
                final float l = (LUMA_MIX + (tuning.textureLumaMix - LUMA_MIX) * texture[i]) * dY;
                clean[0][i] = l + CHROMA_MIX * (dr - dY);
                clean[1][i] = l + CHROMA_MIX * (dg - dY);
                clean[2][i] = l + CHROMA_MIX * (db - dY);
                if (bleed != null) for (int ch = 0; ch < 3; ch++) clean[ch][i] -= CHROMA_MIX * bleed[ch][i];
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

    /**
     * The part of the network's colour change that is not noise removal. Removing noise changes single
     * pixels but hardly the mean colour of a surface, so the mean change over neighbours of the same
     * brightness and colour is only allowed up to BLEED_LIMIT; the excess is returned.
     */
    static float[][] colourBleed(float[][] low, float[][] clean, int w, int h) {
        final float[][] smooth = new float[3][w * h], bleed = new float[3][w * h];
        final float[] y = new float[w * h];
        IntStream.range(0, h).parallel().forEach(row -> {
            for (int x = 0; x < w; x++) {
                float r = 0, g = 0, b = 0;
                for (int j = -2; j <= 2; j++) for (int k = -2; k <= 2; k++) {
                    final int q = clamp(row + j, h) * w + clamp(x + k, w);
                    r += low[0][q];
                    g += low[1][q];
                    b += low[2][q];
                }
                final float l = 0.299f * r + 0.587f * g + 0.114f * b;
                final int i = row * w + x;
                smooth[0][i] = (r - l) / 25f;
                smooth[1][i] = (g - l) / 25f;
                smooth[2][i] = (b - l) / 25f;
                y[i] = luma(clean, i);
            }
        });
        IntStream.range(0, h).parallel().forEach(row -> {
            for (int x = 0; x < w; x++) {
                final int i = row * w + x;
                float r = 0, g = 0, b = 0, sum = 0;
                for (int j = -4; j <= 4; j += 2) for (int k = -4; k <= 4; k += 2) {
                    final int q = clamp(row + j, h) * w + clamp(x + k, w);
                    final float ey = y[q] - y[i], er = smooth[0][q] - smooth[0][i], eg = smooth[1][q] - smooth[1][i], eb = smooth[2][q] - smooth[2][i];
                    final float v = 1f - ey * ey / SAME_LUMA - (er * er + eg * eg + eb * eb) / SAME_COLOUR;
                    if (v <= 0f) continue;
                    final float weight = v * v, change = y[q] - luma(low, q);
                    r += weight * (clean[0][q] - low[0][q] - change);
                    g += weight * (clean[1][q] - low[1][q] - change);
                    b += weight * (clean[2][q] - low[2][q] - change);
                    sum += weight;
                }
                // few similar neighbours: rather grain than a surface, so trust the network
                final float scale = Math.min(1f, sum / 25f / 0.3f) / sum;
                final float size = scale * (float) Math.sqrt(r * r + g * g + b * b);
                if (size <= BLEED_LIMIT) continue;
                final float excess = scale * (1f - BLEED_LIMIT / size);
                bleed[0][i] = r * excess;
                bleed[1][i] = g * excess;
                bleed[2][i] = b * excess;
            }
        });
        return bleed;
    }

    private static int clamp(int v, int size) {
        return Math.max(0, Math.min(size - 1, v));
    }

    private static float luma(float[][] rgb, int i) {
        return 0.299f * rgb[0][i] + 0.587f * rgb[1][i] + 0.114f * rgb[2][i];
    }

    private static int clamp255(float v) {
        return Math.max(0, Math.min(255, Math.round(v)));
    }
}
