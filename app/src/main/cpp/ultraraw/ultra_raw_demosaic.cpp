#include "ultra_raw_types.h"

#include <cmath>

namespace ultraraw {

namespace {

inline float sampleLsc(
        const UltraRawMetadata& meta,
        int x,
        int y,
        int ch) {
    if (meta.lscWidth <= 1 || meta.lscHeight <= 1
            || static_cast<int>(meta.lscMap.size()) < meta.lscWidth * meta.lscHeight * 4) {
        return 1.0f;
    }
    const float u = (static_cast<float>(x) / std::max(1, meta.width - 1)) * (meta.lscWidth - 1);
    const float v = (static_cast<float>(y) / std::max(1, meta.height - 1)) * (meta.lscHeight - 1);
    const int x0 = std::min(meta.lscWidth - 1, std::max(0, static_cast<int>(u)));
    const int y0 = std::min(meta.lscHeight - 1, std::max(0, static_cast<int>(v)));
    const int x1 = std::min(meta.lscWidth - 1, x0 + 1);
    const int y1 = std::min(meta.lscHeight - 1, y0 + 1);
    const float fx = u - x0;
    const float fy = v - y0;

    const float g00 = meta.lscMap[(y0 * meta.lscWidth + x0) * 4 + ch];
    const float g10 = meta.lscMap[(y0 * meta.lscWidth + x1) * 4 + ch];
    const float g01 = meta.lscMap[(y1 * meta.lscWidth + x0) * 4 + ch];
    const float g11 = meta.lscMap[(y1 * meta.lscWidth + x1) * 4 + ch];

    const float top = g00 + fx * (g10 - g00);
    const float bot = g01 + fx * (g11 - g01);
    return std::max(0.5f, std::min(12.0f, top + fy * (bot - top)));
}

inline int clampIdx(int v, int hi) {
    return v < 0 ? 0 : (v > hi ? hi : v);
}

} // namespace

void removeDarkPedestal(std::vector<float>& rgb, const UltraRawMetadata& meta) {
    const int W = meta.width, H = meta.height;
    constexpr int B = 8;
    const int bw = (W + B - 1) / B, bh = (H + B - 1) / B;
    const int numThreads = clampNumThreads(meta.numThreads);
    const float gAvg = std::max(1e-4f, 0.5f * (meta.wbGains[1] + meta.wbGains[2]));
    const int cfa[3] = {0, 1, 3};
    float offset[3], rescale[3];
    for (int c = 0; c < 3; ++c) {
        const float range = std::max(1.0f, meta.whiteLevel - meta.blackLevel[cfa[c]]);
        rescale[c] = (range + kDarkPedestalAdu) / range;
        offset[c] = kDarkPedestalAdu / range * meta.wbGains[cfa[c]] / gAvg;
    }

    std::vector<float> mean(static_cast<size_t>(bw) * bh * 3, 0.0f);
    parallelFor(0, bh, numThreads, [&](int b0, int b1) {
        for (int by = b0; by < b1; ++by) {
            const int y1 = std::min(H, (by + 1) * B);
            for (int y = by * B; y < y1; ++y) {
                for (int x = 0; x < W; ++x) {
                    float* p = &rgb[(static_cast<size_t>(y) * W + x) * 3];
                    float* m = &mean[(static_cast<size_t>(by) * bw + x / B) * 3];
                    for (int c = 0; c < 3; ++c) {
                        p[c] = p[c] * rescale[c] - offset[c] * sampleLsc(meta, x, y, cfa[c]);
                        m[c] += p[c];
                    }
                }
            }
            for (int bx = 0; bx < bw; ++bx) {
                const float inv = 1.0f / ((y1 - by * B) * (std::min(W, (bx + 1) * B) - bx * B));
                for (int c = 0; c < 3; ++c) mean[(static_cast<size_t>(by) * bw + bx) * 3 + c] *= inv;
            }
        }
    });

    // Near the noise floor keep the 8 px colour but only a neutral deviation from it, so the clip at
    // zero below shifts all channels alike.
    const float sigma = std::sqrt(std::max(1e-8f, meta.noiseProfileO[1]));
    parallelFor(0, H, numThreads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const float fy = std::max(0.0f, std::min(bh - 1.0f, (y + 0.5f) / B - 0.5f));
            const int by = std::min(bh - 1, static_cast<int>(fy)), by1 = std::min(bh - 1, by + 1);
            const float ty = fy - by;
            for (int x = 0; x < W; ++x) {
                const float fx = std::max(0.0f, std::min(bw - 1.0f, (x + 0.5f) / B - 0.5f));
                const int bx = std::min(bw - 1, static_cast<int>(fx)), bx1 = std::min(bw - 1, bx + 1);
                const float tx = fx - bx;
                float low[3];
                for (int c = 0; c < 3; ++c) {
                    const auto at = [&](int yy, int xx) { return mean[(static_cast<size_t>(yy) * bw + xx) * 3 + c]; };
                    low[c] = (1 - ty) * ((1 - tx) * at(by, bx) + tx * at(by, bx1))
                            + ty * ((1 - tx) * at(by1, bx) + tx * at(by1, bx1));
                }
                float* p = &rgb[(static_cast<size_t>(y) * W + x) * 3];
                const float t = std::max(0.0f, std::min(1.0f, (low[1] / sigma - 3.0f) / 7.0f));
                const float w = 1.0f - t * t * (3.0f - 2.0f * t);
                const float dev = 0.25f * (p[0] - low[0]) + 0.5f * (p[1] - low[1]) + 0.25f * (p[2] - low[2]);
                for (int c = 0; c < 3; ++c) {
                    p[c] = std::max(0.0f, p[c] + w * (low[c] + dev - p[c]));
                }
            }
        }
    });
}

void demosaicBayerToLinearRgb(
        const std::vector<float>& mergedBayer,
        const UltraRawMetadata& meta,
        std::vector<float>& outRgbLinear) {
    const int W = meta.width;
    const int H = meta.height;
    const size_t N = static_cast<size_t>(W) * H;
    const int numThreads = clampNumThreads(meta.numThreads);

    // Step 1: Black/White level normalization + Lens Shading Correction + White Balance
    std::vector<float> norm(N);
    float invRange[4];
    for (int c = 0; c < 4; ++c) {
        invRange[c] = 1.0f / std::max(1.0f, meta.whiteLevel - meta.blackLevel[c]);
    }
    // Normalize WB gains so green = 1.0
    const float gAvg = std::max(1e-4f, 0.5f * (meta.wbGains[1] + meta.wbGains[2]));
    const float wb[4] = {
        meta.wbGains[0] / gAvg,
        meta.wbGains[1] / gAvg,
        meta.wbGains[2] / gAvg,
        meta.wbGains[3] / gAvg
    };

    parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const size_t row = static_cast<size_t>(y) * W;
            for (int x = 0; x < W; ++x) {
                const int ch = cfaChannel(x, y, meta.cfaPattern);
                float v = (mergedBayer[row + x] - meta.blackLevel[ch]) * invRange[ch];
                if (v < 0.0f) v = 0.0f;
                v *= sampleLsc(meta, x, y, ch) * wb[ch];
                norm[row + x] = v;
            }
        }
    });

    // Step 2: Hamilton-Adams directional green interpolation (eliminates zipper artifacts on edges)
    std::vector<float> green(N);
    parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const size_t row = static_cast<size_t>(y) * W;
            const int ym1 = clampIdx(y - 1, H - 1);
            const int yp1 = clampIdx(y + 1, H - 1);
            const int ym2 = clampIdx(y - 2, H - 1);
            const int yp2 = clampIdx(y + 2, H - 1);
            const float* rM2 = norm.data() + static_cast<size_t>(ym2) * W;
            const float* rM1 = norm.data() + static_cast<size_t>(ym1) * W;
            const float* r0  = norm.data() + row;
            const float* rP1 = norm.data() + static_cast<size_t>(yp1) * W;
            const float* rP2 = norm.data() + static_cast<size_t>(yp2) * W;

            for (int x = 0; x < W; ++x) {
                const int ch = cfaChannel(x, y, meta.cfaPattern);
                if (ch == 1 || ch == 2) {
                    green[row + x] = r0[x];
                    continue;
                }
                const int xm1 = clampIdx(x - 1, W - 1);
                const int xp1 = clampIdx(x + 1, W - 1);
                const int xm2 = clampIdx(x - 2, W - 1);
                const int xp2 = clampIdx(x + 2, W - 1);

                const float c0 = r0[x];
                const float gL = r0[xm1];
                const float gR = r0[xp1];
                const float gU = rM1[x];
                const float gD = rP1[x];

                // Second-order chroma + first-order green gradients (Hamilton-Adams)
                const float gradH = std::fabs(gL - gR) + std::fabs(2.0f * c0 - r0[xm2] - r0[xp2]);
                const float gradV = std::fabs(gU - gD) + std::fabs(2.0f * c0 - rM2[x] - rP2[x]);

                const float estH = 0.5f * (gL + gR) + 0.25f * (2.0f * c0 - r0[xm2] - r0[xp2]);
                const float estV = 0.5f * (gU + gD) + 0.25f * (2.0f * c0 - rM2[x] - rP2[x]);

                // Smooth directional blending instead of hard threshold avoids stair-stepping
                const float eps = 1e-5f;
                const float wH = 1.0f / (gradH * gradH + eps);
                const float wV = 1.0f / (gradV * gradV + eps);
                float gVal = (wH * estH + wV * estV) / (wH + wV);
                // Clamp within local green range to prevent Demosaic color fringes
                const float gMin = std::min(std::min(gL, gR), std::min(gU, gD));
                const float gMax = std::max(std::max(gL, gR), std::max(gU, gD));
                green[row + x] = std::max(0.0f, std::min(gMax * 1.15f + 0.02f, std::max(gMin * 0.85f, gVal)));
            }
        }
    });

    // Step 3: Color-difference (R - G, B - G) interpolation -> clean, zipper-free linear RGB
    outRgbLinear.resize(N * 3);
    parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const size_t row = static_cast<size_t>(y) * W;
            const int ym1 = clampIdx(y - 1, H - 1);
            const int yp1 = clampIdx(y + 1, H - 1);
            const float* nM1 = norm.data() + static_cast<size_t>(ym1) * W;
            const float* n0  = norm.data() + row;
            const float* nP1 = norm.data() + static_cast<size_t>(yp1) * W;
            const float* gM1 = green.data() + static_cast<size_t>(ym1) * W;
            const float* g0  = green.data() + row;
            const float* gP1 = green.data() + static_cast<size_t>(yp1) * W;

            for (int x = 0; x < W; ++x) {
                const int xm1 = clampIdx(x - 1, W - 1);
                const int xp1 = clampIdx(x + 1, W - 1);
                const int ch = cfaChannel(x, y, meta.cfaPattern);
                const float gC = g0[x];
                float rVal = gC;
                float bVal = gC;

                if (ch == 0) {
                    // Red pixel: R is known, B interpolated diagonally via (B - G)
                    rVal = n0[x];
                    const float dTL = nM1[xm1] - gM1[xm1];
                    const float dTR = nM1[xp1] - gM1[xp1];
                    const float dBL = nP1[xm1] - gP1[xm1];
                    const float dBR = nP1[xp1] - gP1[xp1];
                    bVal = gC + 0.25f * (dTL + dTR + dBL + dBR);
                } else if (ch == 3) {
                    // Blue pixel: B is known, R interpolated diagonally via (R - G)
                    bVal = n0[x];
                    const float dTL = nM1[xm1] - gM1[xm1];
                    const float dTR = nM1[xp1] - gM1[xp1];
                    const float dBL = nP1[xm1] - gP1[xm1];
                    const float dBR = nP1[xp1] - gP1[xp1];
                    rVal = gC + 0.25f * (dTL + dTR + dBL + dBR);
                } else {
                    // Green pixel: check whether horizontal neighbors are R or B
                    const int leftCh = cfaChannel(xm1, y, meta.cfaPattern);
                    const float diffH = 0.5f * ((n0[xm1] - g0[xm1]) + (n0[xp1] - g0[xp1]));
                    const float diffV = 0.5f * ((nM1[x] - gM1[x]) + (nP1[x] - gP1[x]));
                    if (leftCh == 0) {
                        rVal = gC + diffH;
                        bVal = gC + diffV;
                    } else {
                        bVal = gC + diffH;
                        rVal = gC + diffV;
                    }
                }

                const size_t dst = (row + x) * 3;
                outRgbLinear[dst + 0] = std::max(0.0f, rVal);
                outRgbLinear[dst + 1] = std::max(0.0f, gC);
                outRgbLinear[dst + 2] = std::max(0.0f, bVal);
            }
        }
    });
}

} // namespace ultraraw
