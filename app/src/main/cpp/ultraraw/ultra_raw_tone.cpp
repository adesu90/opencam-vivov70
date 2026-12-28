#include "ultra_raw_types.h"
#include "ultra_raw_daylight.h"
#include "ultra_raw_vulkan.h"

#include <cmath>
#include <array>
#include <cstdio>

namespace ultraraw {

namespace {

inline int clampIdx(int v, int hi) {
    return v < 0 ? 0 : (v > hi ? hi : v);
}

inline float smoothstep(float edge0, float edge1, float x) {
    float t = (x - edge0) / std::max(1e-5f, edge1 - edge0);
    t = std::max(0.0f, std::min(1.0f, t));
    return t * t * (3.0f - 2.0f * t);
}

inline float catmullRom(float p0, float p1, float p2, float p3, float t) {
    const float t2 = t * t;
    const float t3 = t2 * t;
    return 0.5f * ((2.0f * p1)
                 + (-p0 + p2) * t
                 + (2.0f * p0 - 5.0f * p1 + 4.0f * p2 - p3) * t2
                 + (-p0 + 3.0f * p1 - 3.0f * p2 + p3) * t3);
}

// Clamped 4x4 Catmull-Rom bicubic sample for a single RGB channel (0=R, 1=G, 2=B) -> zero bilinear blur!
inline float sampleChannelBicubic(
        const std::vector<float>& rgb,
        int W,
        int H,
        float fx,
        float fy,
        int ch) {
    if (fx < 0.0f) fx = 0.0f;
    if (fy < 0.0f) fy = 0.0f;
    if (fx > static_cast<float>(W - 1)) fx = static_cast<float>(W - 1);
    if (fy > static_cast<float>(H - 1)) fy = static_cast<float>(H - 1);
    const int x1 = static_cast<int>(std::floor(fx));
    const int y1 = static_cast<int>(std::floor(fy));
    const float u = fx - static_cast<float>(x1);
    const float v = fy - static_cast<float>(y1);

    float rows[4];
    float minV = 1e9f, maxV = -1e9f;
    for (int j = -1; j <= 2; ++j) {
        const int py = clampIdx(y1 + j, H - 1);
        const float* rowPtr = rgb.data() + static_cast<size_t>(py) * W * 3;
        const float s0 = rowPtr[static_cast<size_t>(clampIdx(x1 - 1, W - 1)) * 3 + ch];
        const float s1 = rowPtr[static_cast<size_t>(clampIdx(x1 + 0, W - 1)) * 3 + ch];
        const float s2 = rowPtr[static_cast<size_t>(clampIdx(x1 + 1, W - 1)) * 3 + ch];
        const float s3 = rowPtr[static_cast<size_t>(clampIdx(x1 + 2, W - 1)) * 3 + ch];
        if (j == 0 || j == 1) {
            minV = std::min(minV, std::min(s1, s2));
            maxV = std::max(maxV, std::max(s1, s2));
        }
        rows[j + 1] = catmullRom(s0, s1, s2, s3, u);
    }
    const float val = catmullRom(rows[0], rows[1], rows[2], rows[3], v);
    return std::max(0.0f, std::max(minV, std::min(maxV, val)));
}

inline float sampleChannelBilinear(
        const std::vector<float>& rgb,
        int W,
        int H,
        float fx,
        float fy,
        int ch) {
    if (fx < 0.0f) fx = 0.0f;
    if (fy < 0.0f) fy = 0.0f;
    if (fx > static_cast<float>(W - 1)) fx = static_cast<float>(W - 1);
    if (fy > static_cast<float>(H - 1)) fy = static_cast<float>(H - 1);
    const int x0 = static_cast<int>(fx);
    const int y0 = static_cast<int>(fy);
    const int x1 = std::min(W - 1, x0 + 1);
    const int y1 = std::min(H - 1, y0 + 1);
    const float u = fx - static_cast<float>(x0);
    const float v = fy - static_cast<float>(y0);
    const float p00 = rgb[(static_cast<size_t>(y0) * W + x0) * 3 + ch];
    const float p10 = rgb[(static_cast<size_t>(y0) * W + x1) * 3 + ch];
    const float p01 = rgb[(static_cast<size_t>(y1) * W + x0) * 3 + ch];
    const float p11 = rgb[(static_cast<size_t>(y1) * W + x1) * 3 + ch];
    return (p00 + u * (p10 - p00)) + v * ((p01 + u * (p11 - p01)) - (p00 + u * (p10 - p00)));
}

// Separable 5-tap Gaussian blur [k2, k1, k0, k1, k2] for center optical PSF (sigma ~0.75-1.0 px)
void gaussianBlur5x5(
        const std::vector<float>& src,
        std::vector<float>& tmp,
        std::vector<float>& dst,
        int W,
        int H,
        float sigma,
        int numThreads) {
    const float inv2s2 = 1.0f / (2.0f * sigma * sigma);
    const float w1 = std::exp(-1.0f * inv2s2);
    const float w2 = std::exp(-4.0f * inv2s2);
    const float invSum = 1.0f / (1.0f + 2.0f * w1 + 2.0f * w2);
    const float k0 = invSum;
    const float k1 = w1 * invSum;
    const float k2 = w2 * invSum;

    tmp.resize(src.size());
    dst.resize(src.size());

    parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const float* s = src.data() + static_cast<size_t>(y) * W;
            float* t = tmp.data() + static_cast<size_t>(y) * W;
            for (int x = 0; x < W; ++x) {
                const int xm2 = clampIdx(x - 2, W - 1);
                const int xm1 = clampIdx(x - 1, W - 1);
                const int xp1 = clampIdx(x + 1, W - 1);
                const int xp2 = clampIdx(x + 2, W - 1);
                t[x] = k0 * s[x] + k1 * (s[xm1] + s[xp1]) + k2 * (s[xm2] + s[xp2]);
            }
        }
    });

    parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const float* tM2 = tmp.data() + static_cast<size_t>(clampIdx(y - 2, H - 1)) * W;
            const float* tM1 = tmp.data() + static_cast<size_t>(clampIdx(y - 1, H - 1)) * W;
            const float* t0  = tmp.data() + static_cast<size_t>(y) * W;
            const float* tP1 = tmp.data() + static_cast<size_t>(clampIdx(y + 1, H - 1)) * W;
            const float* tP2 = tmp.data() + static_cast<size_t>(clampIdx(y + 2, H - 1)) * W;
            float* d = dst.data() + static_cast<size_t>(y) * W;
            for (int x = 0; x < W; ++x) {
                d[x] = k0 * t0[x] + k1 * (tM1[x] + tP1[x]) + k2 * (tM2[x] + tP2[x]);
            }
        }
    });
}

// Separable 7-tap Gaussian blur [k3, k2, k1, k0, k1, k2, k3] for corner optical PSF (sigma ~1.2-1.5 px)
void gaussianBlur7x7(
        const std::vector<float>& src,
        std::vector<float>& tmp,
        std::vector<float>& dst,
        int W,
        int H,
        float sigma,
        int numThreads) {
    const float inv2s2 = 1.0f / (2.0f * sigma * sigma);
    const float w1 = std::exp(-1.0f * inv2s2);
    const float w2 = std::exp(-4.0f * inv2s2);
    const float w3 = std::exp(-9.0f * inv2s2);
    const float invSum = 1.0f / (1.0f + 2.0f * (w1 + w2 + w3));
    const float k0 = invSum;
    const float k1 = w1 * invSum;
    const float k2 = w2 * invSum;
    const float k3 = w3 * invSum;

    tmp.resize(src.size());
    dst.resize(src.size());

    parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const float* s = src.data() + static_cast<size_t>(y) * W;
            float* t = tmp.data() + static_cast<size_t>(y) * W;
            for (int x = 0; x < W; ++x) {
                const int xm3 = clampIdx(x - 3, W - 1);
                const int xm2 = clampIdx(x - 2, W - 1);
                const int xm1 = clampIdx(x - 1, W - 1);
                const int xp1 = clampIdx(x + 1, W - 1);
                const int xp2 = clampIdx(x + 2, W - 1);
                const int xp3 = clampIdx(x + 3, W - 1);
                t[x] = k0 * s[x] + k1 * (s[xm1] + s[xp1]) + k2 * (s[xm2] + s[xp2]) + k3 * (s[xm3] + s[xp3]);
            }
        }
    });

    parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const float* tM3 = tmp.data() + static_cast<size_t>(clampIdx(y - 3, H - 1)) * W;
            const float* tM2 = tmp.data() + static_cast<size_t>(clampIdx(y - 2, H - 1)) * W;
            const float* tM1 = tmp.data() + static_cast<size_t>(clampIdx(y - 1, H - 1)) * W;
            const float* t0  = tmp.data() + static_cast<size_t>(y) * W;
            const float* tP1 = tmp.data() + static_cast<size_t>(clampIdx(y + 1, H - 1)) * W;
            const float* tP2 = tmp.data() + static_cast<size_t>(clampIdx(y + 2, H - 1)) * W;
            const float* tP3 = tmp.data() + static_cast<size_t>(clampIdx(y + 3, H - 1)) * W;
            float* d = dst.data() + static_cast<size_t>(y) * W;
            for (int x = 0; x < W; ++x) {
                d[x] = k0 * t0[x] + k1 * (tM1[x] + tP1[x]) + k2 * (tM2[x] + tP2[x]) + k3 * (tM3[x] + tP3[x]);
            }
        }
    });
}

// Spatially-varying radial PSF convolution: smoothly blends center 5x5 PSF into corner 7x7 PSF
// following radial lens MTF roll-off (matches real f/1.88 Sony IMX766 glass behavior).
void radialPsfBlur(
        const std::vector<float>& src,
        std::vector<float>& tmp,
        std::vector<float>& blurCenter,
        std::vector<float>& blurCorner,
        std::vector<float>& dst,
        int W,
        int H,
        float sigmaCenter,
        float sigmaCorner,
        int numThreads) {
    gaussianBlur5x5(src, tmp, blurCenter, W, H, sigmaCenter, numThreads);
    if (std::fabs(sigmaCorner - sigmaCenter) < 0.05f) {
        dst = blurCenter;
        return;
    }
    gaussianBlur7x7(src, tmp, blurCorner, W, H, sigmaCorner, numThreads);
    dst.resize(src.size());

    const float cx = 0.5f * static_cast<float>(W - 1);
    const float cy = 0.5f * static_cast<float>(H - 1);
    const float invMaxR2 = 1.0f / std::max(1.0f, cx * cx + cy * cy);

    parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const float dy = static_cast<float>(y) - cy;
            const float dy2 = dy * dy;
            const size_t row = static_cast<size_t>(y) * W;
            for (int x = 0; x < W; ++x) {
                const float dx = static_cast<float>(x) - cx;
                const float r2 = (dx * dx + dy2) * invMaxR2;
                const float alpha = smoothstep(0.18f, 0.95f, r2);
                const size_t i = row + x;
                dst[i] = blurCenter[i] + alpha * (blurCorner[i] - blurCenter[i]);
            }
        }
    });
}

void downsample2xFloat(
        const std::vector<float>& src,
        int srcW,
        int srcH,
        int numThreads,
        std::vector<float>& dst,
        int& dstW,
        int& dstH) {
    dstW = std::max(1, srcW / 2);
    dstH = std::max(1, srcH / 2);
    dst.resize(static_cast<size_t>(dstW) * dstH);
    parallelFor(0, dstH, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const int sy0 = std::min(srcH - 1, y * 2);
            const int sy1 = std::min(srcH - 1, y * 2 + 1);
            const float* r0 = src.data() + static_cast<size_t>(sy0) * srcW;
            const float* r1 = src.data() + static_cast<size_t>(sy1) * srcW;
            float* out = dst.data() + static_cast<size_t>(y) * dstW;
            for (int x = 0; x < dstW; ++x) {
                const int sx0 = std::min(srcW - 1, x * 2);
                const int sx1 = std::min(srcW - 1, x * 2 + 1);
                out[x] = 0.25f * (r0[sx0] + r0[sx1] + r1[sx0] + r1[sx1]);
            }
        }
    });
}

inline float sampleBilinearFloat(
        const std::vector<float>& img,
        int w,
        int h,
        float fx,
        float fy) {
    if (fx < 0.0f) fx = 0.0f;
    if (fy < 0.0f) fy = 0.0f;
    if (fx > static_cast<float>(w - 1)) fx = static_cast<float>(w - 1);
    if (fy > static_cast<float>(h - 1)) fy = static_cast<float>(h - 1);
    const int x0 = static_cast<int>(fx);
    const int y0 = static_cast<int>(fy);
    const int x1 = std::min(w - 1, x0 + 1);
    const int y1 = std::min(h - 1, y0 + 1);
    const float u = fx - x0;
    const float v = fy - y0;
    const float p00 = img[static_cast<size_t>(y0) * w + x0];
    const float p10 = img[static_cast<size_t>(y0) * w + x1];
    const float p01 = img[static_cast<size_t>(y1) * w + x0];
    const float p11 = img[static_cast<size_t>(y1) * w + x1];
    return (p00 + u * (p10 - p00)) + v * ((p01 + u * (p11 - p01)) - (p00 + u * (p10 - p00)));
}

// Natural Mirrorless Filmic S-Curve (Sony A6000 optical density + silky highlight roll-off):
// Grounded shadow toe (no milky blacks), faithful middle gray, and smooth highlight compression
// up to 3.8x linear so bright white metal roofs / clouds retain natural texture instead of clipping.
inline float filmicTonemapWide(float x, float compression, float whitePoint) {
    if (x <= 0.0f) return 0.0f;
    // Clean optical shadow toe (grounds blacks naturally without crushing shadow detail)
    const float toe = x * (x + 0.010f) / (x + 0.024f);
    // Natural ACES-inspired filmic curve (neutral midtones, gentle contrast, zero harsh white clip)
    const float a = 2.51f;
    const float b = 0.020f;
    const float c = 2.43f;
    const float d = 0.59f;
    const float e = 0.14f;
    const float aces = (toe * (a * toe + b)) / (toe * (c * toe + d) + e);
    // Extended Reinhard highlight shoulder normalized at whitePoint. A larger white point (used for
    // Natural HDR) spreads bright sky radiance across a wider tonal range -> keeps cloud gradation.
    const float whitePt = std::max(2.0f, whitePoint);
    const float comp = std::max(0.35f, compression);
    const float rawReinhard = (toe * (1.0f + toe / (whitePt * whitePt))) / (1.0f + toe * comp);
    const float maxReinhard = (whitePt * (1.0f + 1.0f / whitePt)) / (1.0f + whitePt * comp);
    const float reinhardNorm = rawReinhard / std::max(0.5f, maxReinhard);
    return std::max(0.0f, std::min(1.0f, 0.55f * aces + 0.45f * reinhardNorm));
}

inline uint8_t linearToSrgb8(float v) {
    if (v <= 0.0f) return 0;
    if (v >= 1.0f) return 255;
    float s = (v <= 0.0031308f)
            ? (12.92f * v)
            : (1.055f * std::pow(v, 1.0f / 2.4f) - 0.055f);
    int iv = static_cast<int>(s * 255.0f + 0.5f);
    return static_cast<uint8_t>(iv < 0 ? 0 : (iv > 255 ? 255 : iv));
}

} // namespace

// Auto-Estimated Sub-Pixel Radial Lateral Chromatic Aberration Correction:
// Estimates radial magnification mismatch of Red & Blue vs Green along strong outer-ring edges
// via normalized radial-gradient correlation (immune to object color/tint), then removes fringing
// with sharp anti-ringing 4x4 Catmull-Rom radial warping.
void correctLateralChromaticAberration(
        std::vector<float>& rgbLinear,
        int width,
        int height,
        const UltraRawMetadata& meta,
        const PipelineConfig& cfg,
        float* outCornerShiftR,
        float* outCornerShiftB) {
    if (outCornerShiftR) *outCornerShiftR = 0.0f;
    if (outCornerShiftB) *outCornerShiftB = 0.0f;
    if (cfg.caCorrectionMaxPx <= 0.1f || width < 64 || height < 64) return;

    const float cx = 0.5f * static_cast<float>(width - 1);
    const float cy = 0.5f * static_cast<float>(height - 1);
    const float maxR = std::sqrt(cx * cx + cy * cy);
    if (maxR < 16.0f) return;

    // Collect strong outer-ring edge samples (0.40 <= r/R <= 0.92) for blazing-fast CA estimation
    struct EdgeSample {
        float x, y;
        float ux, uy;  // normalized radial vector (|u| = r / maxR)
        float radGradG;
    };
    std::vector<EdgeSample> samples;
    samples.reserve(8192);

    const int stride = std::max(2, std::min(width, height) / 160);
    for (int y = 4; y < height - 4; y += stride) {
        const float dy = static_cast<float>(y) - cy;
        for (int x = 4; x < width - 4; x += stride) {
            const float dx = static_cast<float>(x) - cx;
            const float rNorm = std::sqrt(dx * dx + dy * dy) / maxR;
            if (rNorm < 0.38f || rNorm > 0.93f) continue;

            const size_t i = static_cast<size_t>(y) * width + x;
            const float r0 = rgbLinear[i * 3 + 0];
            const float g0 = rgbLinear[i * 3 + 1];
            const float b0 = rgbLinear[i * 3 + 2];
            if (g0 < 0.03f || g0 > 0.85f) continue;

            // Avoid strongly chromatic edges where natural color boundaries could mimic CA
            if (std::fabs(r0 - g0) > 0.45f * g0 || std::fabs(b0 - g0) > 0.45f * g0) continue;

            const float gx = 0.5f * (rgbLinear[(i + 1) * 3 + 1] - rgbLinear[(i - 1) * 3 + 1]);
            const float gy = 0.5f * (rgbLinear[(i + width) * 3 + 1] - rgbLinear[(i - width) * 3 + 1]);
            const float ux = dx / maxR;
            const float uy = dy / maxR;
            const float rLen = std::max(1e-4f, rNorm);
            const float radGradG = (gx * (ux / rLen) + gy * (uy / rLen));
            if (std::fabs(radGradG) < 0.025f) continue;

            samples.push_back({static_cast<float>(x), static_cast<float>(y), ux, uy, radGradG});
            if (samples.size() >= 10000) break;
        }
        if (samples.size() >= 10000) break;
    }

    if (samples.size() < 40) {
        return; // insufficient outer edge evidence -> skip safely
    }

    // 1D global search over corner radial shifts in [-maxPx, +maxPx] + parabolic sub-step refinement
    // Maximizing normalized correlation between radial gradient of G and shifted radial gradient of C!
    auto estimateChannelCornerShift = [&](int ch) -> float {
        constexpr int NUM_STEPS = 25;
        const float maxPx = cfg.caCorrectionMaxPx;
        double scores[NUM_STEPS];
        int bestIdx = NUM_STEPS / 2;
        double bestScore = -1e18;

        for (int s = 0; s < NUM_STEPS; ++s) {
            const float shiftPx = -maxPx + (2.0f * maxPx) * (static_cast<float>(s) / (NUM_STEPS - 1));
            double sumGC = 0.0, sumGG = 0.0, sumCC = 0.0;
            for (const auto& smp : samples) {
                const float rLen = std::max(1e-4f, std::sqrt(smp.ux * smp.ux + smp.uy * smp.uy));
                const float dirX = smp.ux / rLen;
                const float dirY = smp.uy / rLen;
                const float sx = smp.x + shiftPx * smp.ux;
                const float sy = smp.y + shiftPx * smp.uy;
                const float cPlus = sampleChannelBilinear(rgbLinear, width, height, sx + dirX, sy + dirY, ch);
                const float cMinus = sampleChannelBilinear(rgbLinear, width, height, sx - dirX, sy - dirY, ch);
                const float radGradC = 0.5f * (cPlus - cMinus);
                sumGC += static_cast<double>(smp.radGradG) * radGradC;
                sumGG += static_cast<double>(smp.radGradG) * smp.radGradG;
                sumCC += static_cast<double>(radGradC) * radGradC;
            }
            const double denom = std::sqrt(std::max(1e-12, sumGG * sumCC));
            scores[s] = sumGC / denom;
            if (scores[s] > bestScore) {
                bestScore = scores[s];
                bestIdx = s;
            }
        }

        const float stepSize = (2.0f * maxPx) / (NUM_STEPS - 1);
        float bestShift = -maxPx + bestIdx * stepSize;
        if (bestIdx > 0 && bestIdx < NUM_STEPS - 1) {
            const double yL = scores[bestIdx - 1];
            const double y0 = scores[bestIdx];
            const double yR = scores[bestIdx + 1];
            const double d = yL - 2.0 * y0 + yR;
            if (d < -1e-9) {
                const double frac = std::max(-0.5, std::min(0.5, 0.5 * (yL - yR) / d));
                bestShift += static_cast<float>(frac) * stepSize;
            }
        }
        // Only apply when correlation actually improves over zero shift & magnitude is meaningful
        const double zeroScore = scores[NUM_STEPS / 2];
        if (bestScore < zeroScore + 1e-4 || std::fabs(bestShift) < 0.10f) {
            return 0.0f;
        }
        return std::max(-maxPx, std::min(maxPx, bestShift));
    };

    const float shiftR = estimateChannelCornerShift(0);
    const float shiftB = estimateChannelCornerShift(2);
    if (outCornerShiftR) *outCornerShiftR = shiftR;
    if (outCornerShiftB) *outCornerShiftB = shiftB;

    if (std::fabs(shiftR) < 0.10f && std::fabs(shiftB) < 0.10f) {
        return;
    }

    const int numThreads = clampNumThreads(meta.numThreads);
    const std::vector<float> srcCopy = rgbLinear;
    const float invMaxR = 1.0f / maxR;

    parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const float uy = (static_cast<float>(y) - cy) * invMaxR;
            const size_t row = static_cast<size_t>(y) * width;
            for (int x = 0; x < width; ++x) {
                const float ux = (static_cast<float>(x) - cx) * invMaxR;
                const size_t idx = (row + x) * 3;
                if (std::fabs(shiftR) >= 0.10f) {
                    rgbLinear[idx + 0] = sampleChannelBicubic(
                            srcCopy, width, height,
                            static_cast<float>(x) + shiftR * ux,
                            static_cast<float>(y) + shiftR * uy, 0);
                }
                if (std::fabs(shiftB) >= 0.10f) {
                    rgbLinear[idx + 2] = sampleChannelBicubic(
                            srcCopy, width, height,
                            static_cast<float>(x) + shiftB * ux,
                            static_cast<float>(y) + shiftB * uy, 2);
                }
            }
        }
    });
}

void restoreOpticalEdgeAcuity(
        std::vector<float>& rgbLinear,
        int width,
        int height,
        const UltraRawMetadata& meta,
        const PipelineConfig& cfg,
        bool* outUsedGpu) {
    if (outUsedGpu) *outUsedGpu = false;
    if (cfg.rlIterations <= 0 || cfg.rlDampStrength <= 0.0f) return;

    const size_t N = static_cast<size_t>(width) * height;
    const int numThreads = clampNumThreads(meta.numThreads);

    // Extract linear luminance Y
    std::vector<float> origY(N);
    parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const size_t row = static_cast<size_t>(y) * width;
            for (int x = 0; x < width; ++x) {
                const size_t idx = (row + x) * 3;
                float lum = 0.2126f * rgbLinear[idx] + 0.7152f * rgbLinear[idx + 1] + 0.0722f * rgbLinear[idx + 2];
                origY[row + x] = std::max(1e-5f, lum);
            }
        }
    });

    // Hybrid GPU Acceleration: run 6-iter Spatially-Varying Radial Damped RL + 3x3 0% halo clamp
    // on Vulkan 1.1 Compute (Adreno 722) in full fp32 precision, keeping 151 MB RGB on CPU.
    std::vector<float> gpuScaleY;
    if (tryGpuRestoreOpticalEdgeAcuity(origY, width, height, meta, cfg, gpuScaleY)) {
        parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                const size_t row = static_cast<size_t>(y) * width;
                for (int x = 0; x < width; ++x) {
                    const size_t i = row + x;
                    const float scale = gpuScaleY[i];
                    const size_t dst = i * 3;
                    rgbLinear[dst + 0] *= scale;
                    rgbLinear[dst + 1] *= scale;
                    rgbLinear[dst + 2] *= scale;
                }
            }
        });
        if (outUsedGpu) *outUsedGpu = true;
        return;
    }

    // Spatially-Varying Radial Damped Richardson-Lucy deconvolution:
    // Center uses delicate 5x5 PSF (sigmaCenter=0.78px); corners smoothly transition to 7x7 PSF (sigmaCorner=1.28px)
    // to restore edge-to-edge prime-lens MTF crispness without over-sharpening the center!
    std::vector<float> estY = origY;
    std::vector<float> blurC(N), blurE(N), blurred(N), ratio(N), corr(N), tmp(N);

    for (int iter = 0; iter < cfg.rlIterations; ++iter) {
        radialPsfBlur(estY, tmp, blurC, blurE, blurred, width, height,
                cfg.rlSigmaCenter, cfg.rlSigmaCorner, numThreads);
        parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                const size_t row = static_cast<size_t>(y) * width;
                for (int x = 0; x < width; ++x) {
                    const size_t i = row + x;
                    float r = origY[i] / std::max(1e-5f, blurred[i]);
                    ratio[i] = std::max(0.65f, std::min(1.45f, r));
                }
            }
        });
        radialPsfBlur(ratio, tmp, blurC, blurE, corr, width, height,
                cfg.rlSigmaCenter, cfg.rlSigmaCorner, numThreads);
        parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                const size_t row = static_cast<size_t>(y) * width;
                for (int x = 0; x < width; ++x) {
                    const size_t i = row + x;
                    estY[i] = std::max(1e-5f, estY[i] * corr[i]);
                }
            }
        });
    }

    // Strict local 3x3 min/max overshoot clamping + noise-floor damping -> 0.0000 halo ringing!
    const float noiseFloor = std::sqrt(std::max(1e-7f, meta.noiseProfileO[1])) * 2.5f + 0.0015f;
    const float strength = std::max(0.0f, std::min(1.0f, cfg.rlDampStrength));

    parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const size_t row = static_cast<size_t>(y) * width;
            const int ym1 = clampIdx(y - 1, height - 1);
            const int yp1 = clampIdx(y + 1, height - 1);
            for (int x = 0; x < width; ++x) {
                const int xm1 = clampIdx(x - 1, width - 1);
                const int xp1 = clampIdx(x + 1, width - 1);

                float localMin = origY[row + x];
                float localMax = localMin;
                const int ys[3] = {ym1, y, yp1};
                const int xs[3] = {xm1, x, xp1};
                for (int dy = 0; dy < 3; ++dy) {
                    const float* rPtr = origY.data() + static_cast<size_t>(ys[dy]) * width;
                    for (int dx = 0; dx < 3; ++dx) {
                        float v = rPtr[xs[dx]];
                        if (v < localMin) localMin = v;
                        if (v > localMax) localMax = v;
                    }
                }

                const size_t i = row + x;
                const float y0 = origY[i];
                const float localRange = localMax - localMin;
                const float edgeGate = localRange / (localRange + noiseFloor);
                float blendedY = y0 + strength * edgeGate * (estY[i] - y0);
                // Hard overshoot clamp strictly within [localMin, localMax] -> 0% halo!
                blendedY = std::max(localMin, std::min(localMax, blendedY));

                const float scale = blendedY / std::max(1e-5f, y0);
                const size_t dst = i * 3;
                rgbLinear[dst + 0] *= scale;
                rgbLinear[dst + 1] *= scale;
                rgbLinear[dst + 2] *= scale;
            }
        }
    });
}

namespace {

// ZEISS color science tables from this device's vivo nice2.0 tuning (PD2529F_EX).
// Layout: 4 lux bins (outer) x 5 CCT bins (inner); index = lux*5 + cct.
static const float kNormalCcm[20][9] = {
    {1.380000f, -0.237000f, -0.143000f, -0.128000f, 1.166000f, -0.038000f, -0.021000f, -0.565000f, 1.586000f},
    {1.380000f, -0.237000f, -0.143000f, -0.128000f, 1.166000f, -0.038000f, -0.021000f, -0.565000f, 1.586000f},
    {1.250000f, -0.305000f, 0.055000f, -0.200000f, 1.221000f, -0.021000f, -0.001000f, -0.407000f, 1.408000f},
    {1.346800f, -0.231700f, -0.119100f, -0.252800f, 1.517800f, -0.265000f, -0.025100f, -0.467900f, 1.493000f},
    {1.346800f, -0.231700f, -0.119100f, -0.252800f, 1.517800f, -0.265000f, -0.025100f, -0.467900f, 1.493000f},
    {1.380000f, -0.237000f, -0.143000f, -0.128000f, 1.166000f, -0.038000f, -0.021000f, -0.565000f, 1.586000f},
    {1.380000f, -0.237000f, -0.143000f, -0.128000f, 1.166000f, -0.038000f, -0.021000f, -0.565000f, 1.586000f},
    {1.250000f, -0.305000f, 0.055000f, -0.200000f, 1.221000f, -0.021000f, -0.001000f, -0.407000f, 1.408000f},
    {1.323800f, -0.211700f, -0.112100f, -0.257800f, 1.517800f, -0.260000f, -0.018000f, -0.413900f, 1.431990f},
    {1.323800f, -0.211700f, -0.112100f, -0.257800f, 1.517800f, -0.260000f, -0.018000f, -0.413900f, 1.431990f},
    {1.380000f, -0.237000f, -0.143000f, -0.128000f, 1.166000f, -0.038000f, -0.021000f, -0.565000f, 1.586000f},
    {1.380000f, -0.237000f, -0.143000f, -0.128000f, 1.166000f, -0.038000f, -0.021000f, -0.565000f, 1.586000f},
    {1.250000f, -0.305000f, 0.055000f, -0.200000f, 1.221000f, -0.021000f, -0.001000f, -0.407000f, 1.408000f},
    {1.293800f, -0.241700f, -0.052100f, -0.287800f, 1.487800f, -0.200000f, -0.018000f, -0.413900f, 1.431990f},
    {1.293800f, -0.241700f, -0.052100f, -0.287800f, 1.487800f, -0.200000f, -0.018000f, -0.413900f, 1.431990f},
    {1.380000f, -0.237000f, -0.143000f, -0.128000f, 1.166000f, -0.038000f, -0.021000f, -0.565000f, 1.586000f},
    {1.380000f, -0.237000f, -0.143000f, -0.128000f, 1.166000f, -0.038000f, -0.021000f, -0.565000f, 1.586000f},
    {1.250000f, -0.305000f, 0.055000f, -0.200000f, 1.221000f, -0.021000f, -0.001000f, -0.407000f, 1.408000f},
    {1.323800f, -0.211700f, -0.112100f, -0.257800f, 1.517800f, -0.260000f, -0.018000f, -0.413900f, 1.431990f},
    {1.323800f, -0.211700f, -0.112100f, -0.257800f, 1.517800f, -0.260000f, -0.018000f, -0.413900f, 1.431990f}
};
static const float kZeissCcm[20][9] = {
    {1.164400f, -0.031000f, -0.133400f, -0.208400f, 1.452300f, -0.243900f, -0.089300f, -0.781800f, 1.871100f},
    {1.164400f, -0.031000f, -0.133400f, -0.208400f, 1.452300f, -0.243900f, -0.089300f, -0.781800f, 1.871100f},
    {1.406050f, -0.326910f, -0.079140f, -0.186250f, 1.438890f, -0.252640f, 0.000190f, -0.468750f, 1.468560f},
    {1.476793f, -0.427175f, -0.049618f, -0.194859f, 1.498609f, -0.303750f, 0.007864f, -0.706618f, 1.698754f},
    {1.476793f, -0.427175f, -0.049618f, -0.194859f, 1.498609f, -0.303750f, 0.007864f, -0.706618f, 1.698754f},
    {1.164400f, -0.031000f, -0.133400f, -0.208400f, 1.452300f, -0.243900f, -0.089300f, -0.781800f, 1.871100f},
    {1.164400f, -0.031000f, -0.133400f, -0.208400f, 1.452300f, -0.243900f, -0.089300f, -0.781800f, 1.871100f},
    {1.406050f, -0.326910f, -0.079140f, -0.186250f, 1.438890f, -0.252640f, 0.000190f, -0.468750f, 1.468560f},
    {1.353180f, -0.220130f, -0.133050f, -0.144340f, 1.369340f, -0.225000f, 0.020640f, -0.382680f, 1.362040f},
    {1.353180f, -0.220130f, -0.133050f, -0.144340f, 1.369340f, -0.225000f, 0.020640f, -0.382680f, 1.362040f},
    {1.164400f, -0.031000f, -0.133400f, -0.208400f, 1.452300f, -0.243900f, -0.089300f, -0.781800f, 1.871100f},
    {1.164400f, -0.031000f, -0.133400f, -0.208400f, 1.452300f, -0.243900f, -0.089300f, -0.781800f, 1.871100f},
    {1.406050f, -0.326910f, -0.079140f, -0.186250f, 1.438890f, -0.252640f, 0.000190f, -0.468750f, 1.468560f},
    {1.353180f, -0.220130f, -0.133050f, -0.144340f, 1.369340f, -0.225000f, 0.020640f, -0.382680f, 1.362040f},
    {1.353180f, -0.220130f, -0.133050f, -0.144340f, 1.369340f, -0.225000f, 0.020640f, -0.382680f, 1.362040f},
    {1.164400f, -0.031000f, -0.133400f, -0.208400f, 1.452300f, -0.243900f, -0.089300f, -0.781800f, 1.871100f},
    {1.164400f, -0.031000f, -0.133400f, -0.208400f, 1.452300f, -0.243900f, -0.089300f, -0.781800f, 1.871100f},
    {1.406050f, -0.326910f, -0.079140f, -0.186250f, 1.438890f, -0.252640f, 0.000190f, -0.468750f, 1.468560f},
    {1.353180f, -0.220130f, -0.133050f, -0.144340f, 1.369340f, -0.225000f, 0.020640f, -0.382680f, 1.362040f},
    {1.353180f, -0.220130f, -0.133050f, -0.144340f, 1.369340f, -0.225000f, 0.020640f, -0.382680f, 1.362040f}
};

static inline bool invert3x3(const float m[9], float inv[9]) {
    const float a = m[0], b = m[1], c = m[2];
    const float d = m[3], e = m[4], f = m[5];
    const float g = m[6], h = m[7], i = m[8];
    const float det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g);
    if (std::fabs(det) < 1e-9f) return false;
    const float idet = 1.0f / det;
    inv[0] = (e * i - f * h) * idet; inv[1] = (c * h - b * i) * idet; inv[2] = (b * f - c * e) * idet;
    inv[3] = (f * g - d * i) * idet; inv[4] = (a * i - c * g) * idet; inv[5] = (c * d - a * f) * idet;
    inv[6] = (d * h - e * g) * idet; inv[7] = (b * g - a * h) * idet; inv[8] = (a * e - b * d) * idet;
    return true;
}
static inline void mul3x3(const float a[9], const float b[9], float out[9]) {
    for (int r = 0; r < 3; ++r)
        for (int c = 0; c < 3; ++c)
            out[r * 3 + c] = a[r * 3 + 0] * b[0 + c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c];
}

// Pick the ZEISS/normal CCM index from scene CCT (via WB gains) and approx lux (via EV100).
static inline int zeissIndexForScene(float wbR, float wbB, float aperture, long long exposureNs, int iso) {
    const float q = (wbB > 1e-5f) ? (wbR / wbB) : 1.0f; // R/B gain; low=warm/low-CCT, high=cool/high-CCT
    int cct;
    if (q < 0.55f) cct = 0;
    else if (q < 0.75f) cct = 1;
    else if (q < 0.95f) cct = 2;
    else if (q < 1.25f) cct = 3;
    else cct = 4;
    const double t = (exposureNs > 0) ? (static_cast<double>(exposureNs) / 1e9) : (1.0 / 60.0);
    const double N = (aperture > 0.05f) ? aperture : 1.8;
    const double ev100 = std::log2((N * N) / t) - std::log2(std::max(1, iso) / 100.0);
    const double L = 2.5 * std::pow(2.0, ev100); // approx scene luminance cd/m^2
    int lux;
    if (L < 180.0) lux = 0;
    else if (L < 350.0) lux = 1;
    else if (L < 530.0) lux = 2;
    else lux = 3;
    int idx = lux * 5 + cct;
    if (idx < 0) idx = 0;
    if (idx > 19) idx = 19;
    return idx;
}

} // namespace

// ---------------------------------------------------------------- iPhone look

// 1 inside [lo, hi] degrees, fading linearly to 0 over `feather` degrees outside (hue wraps at 360).
static inline float hueBand(float h, float lo, float hi, float feather) {
    auto dist = [](float a, float b) {
        float d = std::fabs(a - b);
        return d > 180.0f ? 360.0f - d : d;
    };
    const float centre = 0.5f * (lo + hi);
    const float half = 0.5f * (hi - lo);
    const float d = dist(h, centre) - half;
    if (d <= 0.0f) return 1.0f;
    return std::max(0.0f, 1.0f - d / std::max(1.0f, feather));
}

// Hue (degrees) and saturation measured on gamma ~2 values, so thresholds match what is seen on screen.
static inline void perceptualHueSat(float r, float g, float b, float& h, float& s) {
    const float pr = std::sqrt(std::max(0.0f, r));
    const float pg = std::sqrt(std::max(0.0f, g));
    const float pb = std::sqrt(std::max(0.0f, b));
    const float mx = std::max(pr, std::max(pg, pb));
    const float mn = std::min(pr, std::min(pg, pb));
    const float d = mx - mn;
    s = (mx > 1e-5f) ? d / mx : 0.0f;
    if (d < 1e-6f) { h = 0.0f; return; }
    if (mx == pr) h = 60.0f * std::fmod((pg - pb) / d + 6.0f, 6.0f);
    else if (mx == pg) h = 60.0f * ((pb - pr) / d + 2.0f);
    else h = 60.0f * ((pr - pg) / d + 4.0f);
}

/**
 * Apple Smart HDR 5-inspired tone curve:
 * - Clean, grounded optical toe (true blacks stay crisp without crushing shadows)
 * - Open, luminous midtones (18% gray -> ~0.51 sRGB instead of dull 0.46)
 * - Clean diffuse whites (~0.85-0.91 sRGB) with a long, silky highlight shoulder up to 5x+ linear
 *   so bright skies & clouds retain full color and gradation instead of grey-crushing or clipping.
 */
static inline float iphoneSmartHdrTonemap(float x) {
    if (x <= 0.0f) return 0.0f;
    // Calibrated to the 7 iPhone 16 reference samples (p95 ~ 0.84-0.88, >0.92 < 1.5%):
    // Deep grounded blacks, calm luminous midtones, and dense highlight roll-off without glare.
    const float toe = x * (x + 0.004f) / (x + 0.022f);
    const float k = 1.38f * toe;
    const float y = (k * (1.0f + 0.18f * k)) / (1.0f + 0.92f * k + 0.18f * k * k);
    return std::max(0.0f, std::min(1.0f, y));
}

/**
 * iPhone 16 colour science (calibrated to iPhone 16 reference samples vs Vivo RAW/CCM):
 * - Neutral-clean anti-green base (removes the olive/greenish cast on skin, concrete & whites)
 * - Luminous rosy-peach skin tones (shifts olive-yellow 25-30 deg skin toward healthy 14-19 deg
 *   by trimming green slightly instead of cutting blue)
 * - Rich golden-amber yellows (prevents acid neon green-yellow on yellow clothing/objects)
 * - Fresh natural vibrant emerald-leaf foliage (starts above yellow so it never bleeds onto shirts)
 * - Clean luminous azure-cobalt skies without over-darkening bright pale skies
 * - Vibrant crimson/rose reds & pinks; clean neutral-colorful shadows (no yellow-brown shadow cast)
 * Works in linear light; saturation changes are luminance preserving.
 */
static inline void applyIphoneColor(float& r, float& g, float& b, float lum, float cd) {
    if (lum <= 0.002f) return;

    // 1. Subtle global anti-green clean balance (removes greenish cast without introducing
    //    any purple/magenta tint on neutral greys or shaded surfaces)
    {
        const float preLum = std::max(1e-6f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
        r *= 1.008f;
        g *= 0.994f;
        b *= 1.000f;
        const float postLum = std::max(1e-6f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
        const float norm = preLum / postLum;
        r *= norm;
        g *= norm;
        b *= norm;
    }

    float h, s;
    perceptualHueSat(r, g, b, h, s);

    const float midMask = smoothstep(0.010f, 0.09f, lum) * (1.0f - smoothstep(0.75f, 0.96f, lum));

    // Sky / azure blue: clean, saturated, nudged away from cyan without dingy over-darkening
    // (gate starts at s 0.03 so pale tropical haze skies also get a little clean blue)
    const float skyW = hueBand(h, 198.0f, 236.0f, 18.0f)
            * smoothstep(0.03f, 0.14f, s)
            * smoothstep(0.08f, 0.32f, lum);
    // Foliage green: starts at 74 deg to cover sunlit yellow-green leaves while staying clear of pure yellow
    const float folW = hueBand(h, 74.0f, 154.0f, 10.0f)
            * smoothstep(0.08f, 0.24f, s);
    // Bright yellows: warm golden-amber instead of acid green-yellow
    const float yelW = hueBand(h, 46.0f, 68.0f, 9.0f)
            * smoothstep(0.24f, 0.55f, s);
    // Near-clipping oranges: gentle restraint only at extreme saturation
    const float orW = hueBand(h, 24.0f, 45.0f, 8.0f)
            * smoothstep(0.68f, 0.94f, s);
    // Skin tones: moderate-saturation warm reds/peaches/tans
    const float skinW = hueBand(h, 8.0f, 36.0f, 10.0f)
            * smoothstep(0.08f, 0.20f, s)
            * (1.0f - smoothstep(0.50f, 0.66f, s))
            * smoothstep(0.02f, 0.12f, lum);
    // Vivid reds & rose pinks (high saturation, excludes moderate-sat skin)
    const float redW = std::min(1.0f, hueBand(h, 338.0f, 360.0f, 14.0f) + hueBand(h, 0.0f, 12.0f, 8.0f))
            * smoothstep(0.28f, 0.55f, s)
            * (1.0f - 0.75f * skinW);
    // Shadows: preserve clean colourfulness without yellow-brown shift
    const float shW = (1.0f - smoothstep(0.020f, 0.16f, lum))
            * smoothstep(0.002f, 0.012f, lum);

    // Luminance-preserving vibrance sculpt
    // A bit more general vibrance (foliage excluded from it), and a moderate sky boost that also
    // reaches bright skies outside the midtone mask (0.40 pushed the blue channel into clipping).
    float satScale = 1.0f + cd * 1.25f * midMask * (1.0f - 0.55f * s) * (1.0f - 0.65f * skinW) * (1.0f - folW);
    satScale *= 1.0f
            + 0.20f * skyW * (1.0f - smoothstep(0.55f, 0.85f, s)) * smoothstep(0.04f, 0.20f, lum)
            + 0.10f * redW * (1.0f - smoothstep(0.55f, 0.85f, s))
            - 0.16f * yelW * smoothstep(0.60f, 0.90f, s)
            - 0.18f * orW
            + 0.06f * skinW * (1.0f - smoothstep(0.30f, 0.42f, s))
            + 0.08f * shW * (1.0f - smoothstep(0.38f, 0.68f, s));

    const float curLum = std::max(1e-6f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
    r = std::max(0.0f, curLum + (r - curLum) * satScale);
    g = std::max(0.0f, curLum + (g - curLum) * satScale);
    b = std::max(0.0f, curLum + (b - curLum) * satScale);

    // Subtle, natural iPhone 16 hue sculpt (zero neon leaves, zero synthetic lavender sky)
    if (skyW > 0.0f) {
        const float density = 1.0f - 0.05f * skyW;
        r *= density * (1.0f - 0.015f * skyW);
        g *= density;
        b *= density * (1.0f + 0.010f * skyW);
    }
    // Foliage keeps its natural warm yellow-green (no density/hue shift, no extra desaturation):
    // the user prefers the Sony leaf rendering (hue ~74 deg, sat ~0.55) over a cooler iPhone green.
    if (yelW > 0.0f) {
        // Golden-amber yellow (removes neon acid-green cast on yellow shirts/objects)
        r *= 1.0f + 0.045f * yelW;
        g *= 1.0f - 0.038f * yelW;
    }
    if (skinW > 0.0f) {
        // Clean neutral-peach iPhone skin (gentle red warmth + subtle green trim; B neutral = 0%
        // so shaded skin never turns purple and sunlit skin never turns yellow!)
        r *= 1.0f + 0.018f * skinW;
        g *= 1.0f - 0.012f * skinW;
    }
    if (redW > 0.0f) {
        // Crisp, clean crimson & rose pinks
        r *= 1.0f + 0.042f * redW;
        g *= 1.0f - 0.022f * redW;
        b *= 1.0f + 0.012f * redW;
    }

    // Crisp clean whites & light greys (neutral-warm, zero green cast on walls/buildings)
    if (s < 0.15f && lum > 0.30f) {
        const float neutMask = (1.0f - smoothstep(0.04f, 0.15f, s))
                             * smoothstep(0.30f, 0.65f, lum);
        const float yN = std::max(1e-6f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
        const float pull = 0.28f * neutMask;
        r = r + pull * (yN - r);
        g = g + pull * (yN - g);
        b = b + pull * (yN - b);
    }
}

bool g_debugCapture = false;
std::vector<uint32_t> g_dbgCcm;
std::vector<uint32_t> g_dbgPreColor;
std::string g_debugDir;

static inline uint32_t dbgPackSrgb(float r, float g, float b) {
    auto enc = [](float v) -> uint32_t {
        const float c = std::max(0.0f, std::min(1.0f, v));
        const float s = (c <= 0.0031308f) ? 12.92f * c : 1.055f * std::pow(c, 1.0f / 2.4f) - 0.055f;
        return static_cast<uint32_t>(std::max(0, std::min(255, static_cast<int>(s * 255.0f + 0.5f))));
    };
    return 0xFF000000u | (enc(r) << 16) | (enc(g) << 8) | enc(b);
}

// Separable square min (isMax=false) or max filter of radius r on a w x h float image.
void minMaxFilter(std::vector<float>& img, int w, int h, int r, bool isMax, int numThreads) {
    std::vector<float> tmp(img.size());
    // Whole rows at a time, so that the compiler can use SIMD
    auto merge = [isMax](float* into, const float* from, int n) {
        if (isMax) for (int x = 0; x < n; ++x) into[x] = std::max(into[x], from[x]);
        else for (int x = 0; x < n; ++x) into[x] = std::min(into[x], from[x]);
    };
    parallelFor(0, h, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const float* in = img.data() + static_cast<size_t>(y) * w;
            float* out = tmp.data() + static_cast<size_t>(y) * w;
            std::copy(in, in + w, out);
            for (int k = 1; k <= std::min(r, w - 1); ++k) {
                merge(out, in + k, w - k);
                merge(out + k, in, w - k);
            }
        }
    });
    parallelFor(0, h, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            float* out = img.data() + static_cast<size_t>(y) * w;
            const int y0 = std::max(0, y - r), y1 = std::min(h - 1, y + r);
            std::copy(tmp.data() + static_cast<size_t>(y0) * w, tmp.data() + static_cast<size_t>(y0 + 1) * w, out);
            for (int k = y0 + 1; k <= y1; ++k) merge(out, tmp.data() + static_cast<size_t>(k) * w, w);
        }
    });
}

// Separable Gaussian blur (radius 3 sigma, clamped edges) on a w x h float image.
static void gaussianBlurFloat(std::vector<float>& img, int w, int h, float sigma, int numThreads) {
    const int r = std::max(1, static_cast<int>(std::ceil(3.0f * sigma)));
    std::vector<float> k(2 * r + 1);
    float ks = 0.0f;
    for (int i = -r; i <= r; ++i) { k[i + r] = std::exp(-(i * i) / (2.0f * sigma * sigma)); ks += k[i + r]; }
    for (float& v : k) v /= ks;
    std::vector<float> tmp(img.size());
    parallelFor(0, h, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const size_t row = static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                float acc = 0.0f;
                for (int i = -r; i <= r; ++i) acc += k[i + r] * img[row + std::min(w - 1, std::max(0, x + i))];
                tmp[row + x] = acc;
            }
        }
    });
    parallelFor(0, h, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            for (int x = 0; x < w; ++x) {
                float acc = 0.0f;
                for (int i = -r; i <= r; ++i) {
                    acc += k[i + r] * tmp[static_cast<size_t>(std::min(h - 1, std::max(0, y + i))) * w + x];
                }
                img[static_cast<size_t>(y) * w + x] = acc;
            }
        }
    });
}

// iPhone highlight gamut guard: the gain that brings a pixel's largest channel softly under ~0.985
// (keeps hue and saturation, only lowers brightness; avoids a flat 255 blue channel in skies).
static inline float iphoneGamutGain(float maxC) {
    const float knee = 0.80f, top = 0.985f;
    if (maxC <= knee) return 1.0f;
    const float lim = knee + (top - knee) * (1.0f - std::exp(-(maxC - knee) / (top - knee)));
    return lim / maxC;
}

// ---- Lit screens in dim rooms ------------------------------------------------------------------------------------
// The exposure gain is chosen for the dark room and pushes a TV or laptop into the ceiling, where its picture washes
// out. Lower the screen as a whole, with its own contrast intact, and move it part of the way to its own white.
constexpr float kDimFull = 0.030f, kDimNone = 0.050f;  // median sensor green, as in balanceMixedLight()
constexpr float kScreenLevel = 0.10f, kScreenHold = 0.9f, kScreenWhite = 0.6f;
constexpr float kScreenBlueNone = 0.7f, kScreenBlueFull = 1.4f; // log2(B/R): screens 1.6..2.3, everything else below 0
constexpr int kScreenGrid = 512, kScreenRadius = 10;   // working size (long side) and edge-aware averaging
constexpr float kScreenDepth = 0.65f;                  // how much deeper the dark parts of the picture become
constexpr float kScreenTint[3] = {0.90f, 1.06f, 0.95f}; // takes back the violet cast screens get
constexpr float kScreenRangeNone = 3.8f, kScreenRangeFull = 5.0f; // stops from the darkest to the brightest tenth: deep already
constexpr float kScreenOverNone = 1.3f, kScreenOverFull = 2.2f; // stops above the room at which a screen makes it a night room
constexpr float kNightLightFull = 0.6f, kNightLightNone = 1.5f; // sensor green per ISO 100 and second: night room .. lit room
constexpr float kScreenSensorBlueNone = 0.6f, kScreenSensorBlueFull = 1.1f; // the same before white balance: lamps below 0
constexpr float kScreenAloneNone = 4.5f, kScreenAloneFull = 6.0f; // stops above the room: the screen is its only light
constexpr float kScreenAloneLevel = 0.018f, kScreenAloneLift = 2.5f; // middle such a room is raised to, and the most it is raised
constexpr float kScreenPink = 1.15f;                   // most pink that is taken out of the picture
constexpr float kDayLightNone = 3.0f, kDayLightFull = 5.0f; // in this much light a bright blue area may be the sky
constexpr float kNightPedestal = 0.0006f;             // the sensor black is this much too low, which turns deep shadows red
constexpr float kScreenClipNone = 3.0f, kScreenClipFull = 5.0f; // clipping once the short frames filled in the highlights
constexpr float kScreenRoomLevel = 0.045f;             // brightest middle such a room is raised to
constexpr float kScreenEdge = 4.0f;                    // variance in stops^2 above which an edge is kept

/** 1 in dim scenes, 0 in lit ones. */
static float dimScene(const std::vector<float>& rgbLinear, int W, int H) {
    std::vector<float> greens;
    const int sy = std::max(1, H / 160), sx = std::max(1, W / 160);
    for (int y = 0; y < H; y += sy) for (int x = 0; x < W; x += sx) greens.push_back(rgbLinear[(static_cast<size_t>(y) * W + x) * 3 + 1]);
    std::nth_element(greens.begin(), greens.begin() + greens.size() / 2, greens.end());
    return 1.0f - smoothstep(kDimFull, kDimNone, greens[greens.size() / 2]);
}

std::vector<float> boxMean(const std::vector<float>& src, int w, int h, int radius, int threads) {
    std::vector<float> rows(src.size()), out(src.size());
    const float norm = 1.0f / (2 * radius + 1);
    // Whole rows at a time, so that the compiler can use SIMD
    parallelFor(0, h, threads, [&](int y0, int y1) {
        std::vector<float> line(w + 2 * radius);
        for (int y = y0; y < y1; ++y) {
            const float* in = src.data() + static_cast<size_t>(y) * w;
            float* to = rows.data() + static_cast<size_t>(y) * w;
            std::fill(line.begin(), line.begin() + radius, in[0]);
            std::copy(in, in + w, line.begin() + radius);
            std::fill(line.end() - radius, line.end(), in[w - 1]);
            for (int i = 0; i <= 2 * radius; ++i) {
                const float* from = line.data() + i;
                for (int x = 0; x < w; ++x) to[x] += from[x];
            }
            for (int x = 0; x < w; ++x) to[x] *= norm;
        }
    });
    parallelFor(0, h, threads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            float* to = out.data() + static_cast<size_t>(y) * w;
            for (int i = -radius; i <= radius; ++i) {
                const float* from = rows.data() + static_cast<size_t>(clampIdx(y + i, h - 1)) * w;
                for (int x = 0; x < w; ++x) to[x] += from[x];
            }
            for (int x = 0; x < w; ++x) to[x] *= norm;
        }
    });
    return out;
}

static inline float clampUnit(float v) { return std::max(0.0f, std::min(1.0f, v)); }

/** Marks the convex outline of a screen, dark parts of its picture included, with its middle brightness. */
static void addPicture(const std::vector<int>& area, int w, int h, const std::vector<float>& stops, float strength,
        std::vector<float>& picture, std::vector<float>& middle, std::vector<float>& depth) {
    std::vector<std::pair<int, int>> p, hull;
    for (int k : area) p.push_back({k % w, k / w});
    std::sort(p.begin(), p.end());
    auto turn = [](const std::pair<int, int>& o, const std::pair<int, int>& a, const std::pair<int, int>& b) {
        return static_cast<long long>(a.first - o.first) * (b.second - o.second) - static_cast<long long>(a.second - o.second) * (b.first - o.first);
    };
    for (int pass = 0; pass < 2; ++pass) {
        const size_t base = hull.size();
        for (const auto& q : p) {
            while (hull.size() >= base + 2 && turn(hull[hull.size() - 2], hull.back(), q) <= 0) hull.pop_back();
            hull.push_back(q);
        }
        hull.pop_back();
        std::reverse(p.begin(), p.end());
    }
    if (hull.size() < 3) return;
    std::vector<int> inside;
    std::vector<float> level;
    for (int y = 0; y < h; ++y) {
        float x0 = 1e9f, x1 = -1e9f;
        for (size_t i = 0; i < hull.size(); ++i) {
            const auto &a = hull[i], &b = hull[(i + 1) % hull.size()];
            if (y < std::min(a.second, b.second) || y > std::max(a.second, b.second)) continue;
            const float t = a.second == b.second ? 0.0f : (y - a.second) / static_cast<float>(b.second - a.second);
            const float x = a.first + t * (b.first - a.first);
            x0 = std::min(x0, a.second == b.second ? std::min(a.first, b.first) : x);
            x1 = std::max(x1, a.second == b.second ? static_cast<float>(std::max(a.first, b.first)) : x);
        }
        for (int x = std::max(0, static_cast<int>(std::ceil(x0))); x <= std::min(w - 1, static_cast<int>(x1)); ++x) {
            inside.push_back(y * w + x);
            level.push_back(stops[inside.back()]);
        }
    }
    if (area.size() < 0.6f * inside.size()) return; // not a screen-like shape
    std::nth_element(level.begin(), level.begin() + level.size() / 2, level.end());
    const float mid = level[level.size() / 2];
    std::nth_element(level.begin(), level.begin() + level.size() / 10, level.end());
    const float dark = level[level.size() / 10];
    std::nth_element(level.begin(), level.begin() + level.size() * 9 / 10, level.end());
    // a picture with deep shadows of its own keeps the detail in them
    const float deepen = kScreenDepth * (1.0f - smoothstep(kScreenRangeNone, kScreenRangeFull, level[level.size() * 9 / 10] - dark));
    for (int k : inside) { picture[k] = strength; middle[k] = mid; depth[k] = deepen; }
}

/**
 * Calls found(area, mean blueness) for each connected area above knee, except small lamps and reflections. When found
 * returns false, the blue parts of that area are offered on their own: a screen may touch a wall that is as bright.
 */
template <class Found>
static void brightAreas(const std::vector<float>& stops, const std::vector<float>& blue, int w, int h, float knee, Found found) {
    std::vector<uint8_t> seen(stops.size(), 0), seenBlue(stops.size(), 0);
    std::vector<int> stack, area, part;
    auto grow = [&](int start, float minBlue, std::vector<uint8_t>& done, std::vector<int>& out) { // returns the mean blueness
        auto open = [&](int k) { return !done[k] && stops[k] >= knee && blue[k] >= minBlue; };
        out.clear();
        if (!open(start)) return 0.0f;
        stack.assign(1, start);
        done[start] = 1;
        double sum = 0.0;
        while (!stack.empty()) {
            const int k = stack.back(), x = k % w, y = k / w;
            stack.pop_back();
            out.push_back(k);
            sum += blue[k];
            const int next[4] = {x > 0 ? k - 1 : k, x < w - 1 ? k + 1 : k, y > 0 ? k - w : k, y < h - 1 ? k + w : k};
            for (int q : next) if (open(q)) {
                done[q] = 1;
                stack.push_back(q);
            }
        }
        return static_cast<float>(sum / out.size());
    };
    for (size_t start = 0; start < stops.size(); ++start) {
        const float mean = grow(static_cast<int>(start), -10.0f, seen, area);
        if (area.size() * 500 < stops.size() || area.empty() || found(area, mean)) continue;
        for (int k : area) {
            const float partMean = grow(k, kScreenBlueNone, seenBlue, part);
            if (part.size() * 200 >= stops.size()) found(part, partMean);
        }
    }
}

/** Brightness in stops; a pure blue counts by its strongest channel. */
static inline float screenStops(float r, float g, float b) {
    return std::log2(std::max(1e-3f, std::max(0.2126f * r + 0.7152f * g + 0.0722f * b, 0.5f * std::max(r, std::max(g, b)))));
}

static inline float blueness(float r, float b) {
    return std::max(-3.0f, std::min(3.0f, std::log2(std::max(1e-3f, b) / std::max(1e-3f, r))));
}

struct ScreenRoom {
    float lit = 0.0f;         // 1 when a screen far outshines the room around it, however long the exposure
    float alone = 0.0f;       // 1 when it is the only light, so white balance makes it look neutral instead of blue
    float night = 0.0f;       // 1 in a night room, 0 in a lit one
    float pink = 1.0f;        // red and blue above green in its picture: white balance misses when a screen is alone
    int cell = 1, w = 0, h = 0;
    std::vector<float> mask;  // where highlights are real colour from the short frames, not clipping
};

/** kNightPedestal as it looks after lens shading and white balance. */
static float pedestalAt(const UltraRawMetadata& meta, int x, int y, int c) {
    const int w = meta.lscWidth, h = meta.lscHeight, raw = c == 2 ? 3 : c;
    float shading = 1.0f;
    if (w > 1 && h > 1 && static_cast<int>(meta.lscMap.size()) >= w * h * 4) {
        const float u = static_cast<float>(x) / std::max(1, meta.width - 1) * (w - 1), v = static_cast<float>(y) / std::max(1, meta.height - 1) * (h - 1);
        const int x0 = std::min(w - 2, static_cast<int>(u)), y0 = std::min(h - 2, static_cast<int>(v));
        const float fx = u - x0, fy = v - y0, *m = &meta.lscMap[(y0 * w + x0) * 4 + raw];
        shading = (m[0] * (1 - fx) + m[4] * fx) * (1 - fy) + (m[w * 4] * (1 - fx) + m[w * 4 + 4] * fx) * fy;
    }
    return kNightPedestal * shading * meta.wbGains[raw];
}

static float screenStrength(float blue, float alone, const UltraRawMetadata& meta) {
    const float sensorBlue = blue + std::log2(std::max(1e-3f, meta.wbGains[0]) / std::max(1e-3f, meta.wbGains[3]));
    return std::max(smoothstep(kScreenBlueNone, kScreenBlueFull, blue), alone * smoothstep(kScreenSensorBlueNone, kScreenSensorBlueFull, sensorBlue));
}

static ScreenRoom screenRoom(const std::vector<float>& rgbLinear, const UltraRawMetadata& meta, float exposure) {
    const int W = meta.width, H = meta.height, cell = std::max(2, std::max(W, H) / kScreenGrid), w = W / cell, h = H / cell;
    std::vector<float> stops(static_cast<size_t>(w) * h), blue(stops.size());
    const float* m = meta.sensorToSrgb;
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
        float in[3] = {0, 0, 0}, out[3];
        for (int j = 0; j < 2; ++j) for (int i = 0; i < 2; ++i) for (int c = 0; c < 3; ++c)
            in[c] += 0.25f * rgbLinear[(static_cast<size_t>(y * cell + j * (cell / 2)) * W + x * cell + i * (cell / 2)) * 3 + c];
        for (int c = 0; c < 3; ++c) out[c] = std::max(0.0f, (m[c * 3] * in[0] + m[c * 3 + 1] * in[1] + m[c * 3 + 2] * in[2]) * exposure);
        const size_t k = static_cast<size_t>(y) * w + x;
        stops[k] = screenStops(out[0], out[1], out[2]);
        blue[k] = blueness(out[0], out[2]);
    }
    ScreenRoom room;
    room.cell = cell; room.w = w; room.h = h;
    room.mask.assign(stops.size(), 0.0f);
    std::vector<float> greens;
    for (size_t p = 0; p < rgbLinear.size() / 3; p += 97) greens.push_back(rgbLinear[p * 3 + 1]);
    std::nth_element(greens.begin(), greens.begin() + greens.size() / 2, greens.end());
    const double seconds = std::max<int64_t>(1, meta.exposureTimeNs) * 1e-9;
    const float light = static_cast<float>(greens[greens.size() / 2] / (std::max(1, meta.iso) * 0.01 * seconds));
    if (light >= kDayLightFull) return room;
    room.night = 1.0f - smoothstep(kNightLightFull, kNightLightNone, light);
    std::vector<float> rest, level;
    brightAreas(stops, blue, w, h, std::log2(0.5f * kScreenLevel), [&](const std::vector<int>& area, float blueMean) {
        if (screenStrength(blueMean, 1.0f, meta) <= 0.0f) return false;
        std::vector<uint8_t> inside(stops.size(), 0);
        level.clear();
        rest.clear();
        for (int k : area) { inside[k] = 1; level.push_back(stops[k]); }
        for (size_t k = 0; k < stops.size(); ++k) if (!inside[k]) rest.push_back(stops[k]);
        if (rest.empty()) return true;
        std::nth_element(level.begin(), level.begin() + level.size() / 2, level.end());
        std::nth_element(rest.begin(), rest.begin() + rest.size() / 2, rest.end());
        const float over = level[level.size() / 2] - rest[rest.size() / 2];
        const float alone = smoothstep(kScreenAloneNone, kScreenAloneFull, over) * room.night;
        const float strength = screenStrength(blueMean, alone, meta) * smoothstep(kScreenOverNone, kScreenOverFull, over)
                * (1.0f - smoothstep(kDayLightNone, kDayLightFull, light));
        room.lit = std::max(room.lit, strength);
        room.alone = std::max(room.alone, alone * strength * (1.0f - smoothstep(1.0f, kScreenBlueFull, blueMean)));
        float peak = 0.0f; // brightest sensor value: only above 1 when short frames filled in
        for (int k : area) for (int c = 0; c < 3; ++c)
            peak = std::max(peak, rgbLinear[(static_cast<size_t>(k / w * cell) * W + k % w * cell) * 3 + c] / std::max(1.0f, meta.wbGains[c == 2 ? 3 : c]));
        const float filled = smoothstep(1.05f, 1.3f, peak);
        for (int k : area) room.mask[k] = strength * filled;
        if (alone * strength > 0.0f) { // pink left in the brighter half of the picture; warm or blue pictures have none
            std::vector<float> pink;
            for (int k : area) {
                if (stops[k] < level[level.size() / 2]) continue;
                const float* p = &rgbLinear[(static_cast<size_t>(k / w * cell) * W + k % w * cell) * 3];
                if (p[1] > 0.0f) pink.push_back(std::min(p[0], p[2]) / p[1]);
            }
            if (!pink.empty()) {
                std::nth_element(pink.begin(), pink.begin() + pink.size() / 2, pink.end());
                room.pink = std::max(1.0f, std::min(kScreenPink, pink[pink.size() / 2]));
            }
        }
        return true;
    });
    return room;
}

/** Returns whether a screen was found; rgb (linear sRGB) and logLuma are changed only then. */
static bool holdScreens(std::vector<float>& rgb, std::vector<float>& logLuma, const UltraRawMetadata& meta, const std::vector<uint8_t>& whitened, float dim, float alone, float lift, int threads) {
    const int W = meta.width, H = meta.height, cell = std::max(2, std::max(W, H) / kScreenGrid), w = W / cell, h = H / cell;
    if (dim <= 0.0f || std::min(w, h) < 2 * kScreenRadius) return false;
    const size_t n = static_cast<size_t>(w) * h;
    auto level = [&](size_t i) { return screenStops(rgb[i], rgb[i + 1], rgb[i + 2]); };
    std::vector<float> stops(n), blue(n);
    parallelFor(0, h, threads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) for (int x = 0; x < w; ++x) {
            float sum = 0.0f;
            for (int j = 0; j < cell; ++j) for (int i = 0; i < cell; ++i)
                sum += level((static_cast<size_t>(y * cell + j) * W + x * cell + i) * 3);
            stops[static_cast<size_t>(y) * w + x] = sum / (cell * cell);
            const size_t i = (static_cast<size_t>(y * cell + cell / 2) * W + x * cell + cell / 2) * 3;
            blue[static_cast<size_t>(y) * w + x] = blueness(rgb[i], rgb[i + 2]);
        }
    });

    // Decided per connected bright area, so a wall lit by a lamp right next to the screen stays as it is.
    const float knee = std::log2(kScreenLevel), holdKnee = knee - std::log2(lift); // the room is raised later, the screen is not
    std::vector<float> bright(n, 0.0f), screen(n, 0.0f), picture(n, 0.0f), middle(n, 0.0f), depth(n, 0.0f);
    for (size_t k = 0; k < n; ++k) if (stops[k] >= knee) bright[k] = 1.0f;
    bool found = false;
    brightAreas(stops, blue, w, h, knee, [&](const std::vector<int>& area, float blueMean) {
        const float strength = screenStrength(blueMean, alone, meta);
        if (strength <= 0.0f) return false;
        found = true;
        for (int k : area) screen[k] = dim * strength;
        addPicture(area, w, h, stops, dim * strength, picture, middle, depth);
        return true;
    });
    if (!found) return false;
    { // dark parts of the picture follow the screen around them
        const std::vector<float> near = boxMean(bright, w, h, kScreenRadius, threads), sum = boxMean(screen, w, h, kScreenRadius, threads),
                edge = boxMean(bright, w, h, 2, threads);
        for (size_t k = 0; k < n; ++k) if (bright[k] == 0.0f) {
            // with the raised room the wall beside the screen would be held too: there only the picture and its rim count
            screen[k] = near[k] > 1e-3f ? sum[k] / near[k] : 0.0f;
            screen[k] *= 1.0f - alone * (1.0f - std::max(picture[k], clampUnit(edge[k] * 6.0f)));
        }
    }

    // Local average that follows edges (guided filter), so no halo forms around the screen.
    std::vector<float> a(n), b(n);
    {
        for (size_t k = 0; k < n; ++k) a[k] = stops[k] * stops[k];
        const std::vector<float> mean = boxMean(stops, w, h, kScreenRadius, threads), square = boxMean(a, w, h, kScreenRadius, threads);
        for (size_t k = 0; k < n; ++k) {
            const float variance = std::max(0.0f, square[k] - mean[k] * mean[k]);
            a[k] = variance / (variance + kScreenEdge);
            b[k] = mean[k] * (1.0f - a[k]);
        }
        a = boxMean(a, w, h, kScreenRadius, threads);
        b = boxMean(b, w, h, kScreenRadius, threads);
    }

    // White balance the camera picks under a cool screen (see balanceMixedLight), as a matrix on linear sRGB.
    const float green = 0.5f * (meta.wbGains[1] + meta.wbGains[2]);
    const float gain[3] = {std::max(1.0f, 1.92f * green / std::max(1e-3f, meta.wbGains[0])), 1.0f,
            std::min(1.0f, 1.59f * green / std::max(1e-3f, meta.wbGains[3]))};
    float inverse[9], scaled[9], cool[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    if (invert3x3(meta.sensorToSrgb, inverse)) {
        for (int i = 0; i < 9; ++i) scaled[i] = meta.sensorToSrgb[i] * gain[i % 3];
        mul3x3(scaled, inverse, cool);
    }

    parallelFor(0, H, threads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) for (int x = 0; x < W; ++x) {
            const float fx = (x + 0.5f) / cell - 0.5f, fy = (y + 0.5f) / cell - 0.5f;
            const float s = sampleBilinearFloat(screen, w, h, fx, fy);
            const float inPicture = sampleBilinearFloat(picture, w, h, fx, fy);
            if (s <= 0.0f && inPicture <= 0.0f) continue;
            const size_t p = static_cast<size_t>(y) * W + x, i = p * 3;
            const float over = sampleBilinearFloat(a, w, h, fx, fy) * level(i) + sampleBilinearFloat(b, w, h, fx, fy) - holdKnee;
            const size_t cellAt = static_cast<size_t>(std::min(h - 1, y / cell)) * w + std::min(w - 1, x / cell);
            float change = over > 0.0f ? -s * kScreenHold * over * over / (over + 0.5f) : 0.0f;
            if (inPicture > 0.0f) { // the room's gain and stray light flatten the picture: give its dark parts their depth back
                const float below = middle[cellAt] - level(i) - 0.3f;
                if (middle[cellAt] != 0.0f && below > 0.0f) change -= inPicture * (1.0f - alone) * depth[cellAt] * below * below / (below + 0.5f);
            }
            if (change == 0.0f && over <= 0.0f) continue;
            const float lower = std::exp2(change);
            // clipped parts were turned white already: tinting them would make them yellow
            const float tint = std::max(s * clampUnit(over * 3.0f), inPicture) * (1.0f - whitened[p] / 255.0f) * (1.0f - alone), white = tint * kScreenWhite;
            const float in[3] = {rgb[i], rgb[i + 1], rgb[i + 2]};
            for (int c = 0; c < 3; ++c) {
                const float own = std::max(0.0f, cool[c * 3] * in[0] + cool[c * 3 + 1] * in[1] + cool[c * 3 + 2] * in[2]);
                rgb[i + c] = lower * (in[c] + white * (own - in[c])) * (1.0f + tint * (kScreenTint[c] - 1.0f));
            }
            logLuma[p] = std::log2(std::max(1e-5f, 0.2126f * rgb[i] + 0.7152f * rgb[i + 1] + 0.0722f * rgb[i + 2]) + 1e-4f);
        }
    });
    return true;
}

void applyColorScienceAndToneMap(        const std::vector<float>& rgbLinear,
        const UltraRawMetadata& meta,
        const PipelineConfig& cfg,
        std::vector<uint32_t>& outArgb8888,
        bool* outUsedGpu) {
    if (outUsedGpu) *outUsedGpu = false;
    const int W = meta.width;
    const int H = meta.height;
    const size_t N = static_cast<size_t>(W) * H;
    const int numThreads = clampNumThreads(meta.numThreads);

    // Step 1: Apply calibrated 3x3 Sensor-to-sRGB matrix * base exposure * Camera2 post-RAW boost
    std::vector<float> srgbLin(N * 3);
    std::vector<float> logLuma(N);
    const float* m = meta.sensorToSrgb;
    const float postBoost = std::max(0.5f, std::min(4.0f, meta.postRawSensitivityBoost));
    const float expBoost = cfg.exposureBoost * postBoost;

    // ZEISS: select the device's ZEISS-vs-normal CCM delta for this scene's CCT/lux and precompute
    // the 3x3 delta once (applied per pixel on top of our calibrated sensorToSrgb).
    const bool useZeiss = (cfg.colorProfile == COLOR_PROFILE_ZEISS);
    float zeissD[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    if (useZeiss) {
        const int zIdx = zeissIndexForScene(meta.wbGains[0], meta.wbGains[3],
                1.8f, meta.exposureTimeNs, meta.iso);
        float invN[9];
        if (invert3x3(kNormalCcm[zIdx], invN)) {
            mul3x3(kZeissCcm[zIdx], invN, zeissD);
        }
    }

    const float invHalfW = 2.0f / static_cast<float>(std::max(1, W));
    const float invHalfH = 2.0f / static_cast<float>(std::max(1, H));
    // rear Vivid only
    const ScreenRoom room = cfg.balanceMixedLight ? screenRoom(rgbLinear, meta, expBoost) : ScreenRoom();
    const float dimRoom = cfg.balanceMixedLight ? dimScene(rgbLinear, W, H) * (1.0f - cfg.daylight) : 0.0f;
    const float dim = std::max(room.lit, dimRoom);
    const float wbGreen = 0.5f * (meta.wbGains[1] + meta.wbGains[2]);
    const float unWbR = std::min(1.0f, wbGreen / std::max(1e-3f, meta.wbGains[0]));
    const float unWbB = std::min(1.0f, wbGreen / std::max(1e-3f, meta.wbGains[3]));
    std::vector<uint8_t> whitened(dim > 0.0f ? N : 0, 0); // how far each pixel was turned white below

    parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const size_t row = static_cast<size_t>(y) * W;
            const float ny = static_cast<float>(y) * invHalfH - 1.0f;
            const float ny2 = ny * ny;
            for (int x = 0; x < W; ++x) {
                const size_t idx = (row + x) * 3;
                float r = rgbLinear[idx + 0];
                float g = rgbLinear[idx + 1];
                float b = rgbLinear[idx + 2];
                if (room.alone > 0.0f) {
                    const float unpink = 1.0f + room.alone * (1.0f / room.pink - 1.0f) * sampleBilinearFloat(room.mask, room.w, room.h,
                            (x + 0.5f) / room.cell - 0.5f, (y + 0.5f) / room.cell - 0.5f);
                    r = std::max(0.2f * r, r - room.alone * pedestalAt(meta, x, y, 0)) * unpink;
                    g = std::max(0.2f * g, g - room.alone * pedestalAt(meta, x, y, 1));
                    b = std::max(0.2f * b, b - room.alone * pedestalAt(meta, x, y, 2)) * unpink;
                }

                // Fix #1: Physics-exact RAW Highlight Color Reconstruction (Sony BIONZ X / Lightroom style).
                // On Bayer sensors, Green clips first while WB-boosted R & B exceed G -> magenta/pink highlights!
                // Detect G-clipped highlights before CCM and reconstruct cleanly toward pure neutral white.
                float maxRaw = std::max(r, std::max(g, b));
                // The sensor clips before white balance: a blue screen is far from clipping when its balanced blue is 1.
                const float onScreen = room.lit > 0.0f && maxRaw > 0.85f
                        ? sampleBilinearFloat(room.mask, room.w, room.h, (x + 0.5f) / room.cell - 0.5f, (y + 0.5f) / room.cell - 0.5f) : 0.0f;
                if (dim > 0.0f && maxRaw > 0.85f) maxRaw += std::max(dimRoom, onScreen) * (std::max(r * unWbR, std::max(g, b * unWbB)) - maxRaw);
                if (cfg.daylight > 0.0f && g > 0.85f * cfg.headroom) {
                    // Green clips first, so a cloud turns purple just before it is white. In an unclipped cloud green lies midway
                    // between red and blue; the limit leaves strong colours alone.
                    const float cloudGreen = std::min(0.5f * (r + b), 1.15f * std::min(r, b));
                    g += cfg.daylight * smoothstep(0.85f, 0.95f, g / cfg.headroom) * std::max(0.0f, cloudGreen - g);
                }
                if (maxRaw > 0.85f) {
                    // Strongest trigger when R & B both exceed G in bright highlights (classic magenta clip)
                    const float rbMin = std::min(r, b);
                    const float magExcess = std::max(0.0f, rbMin - g);
                    // Gate on overall brightness (maxRaw) rather than G alone: on white plastic that
                    // clips green first, G can already be lower than R/B, so gating on g would miss it
                    // and leave a purple cast. magExcess still requires R and B both above G.
                    const float magTrigger = smoothstep(0.75f, 0.95f, maxRaw) * smoothstep(0.01f, 0.10f, magExcess);
                    // General highlight roll-off desaturation when any sensor channel exceeds 0.96
                    // By day the short frames keep clouds far above 1 unclipped: only what clips them too has lost its colour.
                    const float ownClip = std::max(r * unWbR, std::max(g, b * unWbB)) / cfg.headroom;
                    const float clipTrigger = smoothstep(0.94f, 1.28f, maxRaw + cfg.daylight * (ownClip - maxRaw)) * 0.85f;
                    const float hlDesat = std::min(1.0f, std::max(magTrigger, clipTrigger))
                            * (1.0f - onScreen * (1.0f - smoothstep(kScreenClipNone, kScreenClipFull, maxRaw)));
                    if (hlDesat > 0.001f) {
                        if (dim > 0.0f) whitened[row + x] = static_cast<uint8_t>(hlDesat * 255.0f + 0.5f);
                        const float hlTarget = std::max(g, 0.5f * (r + b));
                        r = r + hlDesat * (hlTarget - r);
                        g = g + hlDesat * (hlTarget - g);
                        b = b + hlDesat * (hlTarget - b);
                    }
                }

                float sr = std::max(0.0f, (m[0] * r + m[1] * g + m[2] * b) * expBoost);
                float sg = std::max(0.0f, (m[3] * r + m[4] * g + m[5] * b) * expBoost);
                float sb = std::max(0.0f, (m[6] * r + m[7] * g + m[8] * b) * expBoost);

                // ZEISS color profile: apply the scene-adaptive ZEISS-vs-normal CCM delta on top of
                // our calibrated sensorToSrgb (device white balance preserved, ZEISS rendering added).
                if (useZeiss) {
                    const float zR = zeissD[0] * sr + zeissD[1] * sg + zeissD[2] * sb;
                    const float zG = zeissD[3] * sr + zeissD[4] * sg + zeissD[5] * sb;
                    const float zB = zeissD[6] * sr + zeissD[7] * sg + zeissD[8] * sb;
                    sr = std::max(0.0f, zR);
                    sg = std::max(0.0f, zG);
                    sb = std::max(0.0f, zB);
                }

                srgbLin[idx + 0] = sr;
                srgbLin[idx + 1] = sg;
                srgbLin[idx + 2] = sb;

                const float lum = std::max(1e-5f, 0.2126f * sr + 0.7152f * sg + 0.0722f * sb);
                logLuma[row + x] = std::log2(lum + 1e-4f);
            }
        }
    });

    // Subsample scene statistics: 1st-percentile veiling glare floor + median/p98 luminance for
    // highlight-safe auto-exposure anchor (corrects conservative Camera2 ETTR underexposure!)
    float veilingFloor = 0.0f;
    float p50Lum = cfg.targetMidtoneLinear;
    float p98Lum = 0.85f;
    {
        std::array<int, 256> hist{};
        std::vector<float> lumSamples;
        const int stepY = std::max(1, H / 160);
        const int stepX = std::max(1, W / 160);
        lumSamples.reserve(static_cast<size_t>((H / stepY + 1) * (W / stepX + 1)));
        int totalSamples = 0;
        for (int y = 0; y < H; y += stepY) {
            const size_t row = static_cast<size_t>(y) * W;
            for (int x = 0; x < W; x += stepX) {
                const size_t idx = (row + x) * 3;
                const float sr = srgbLin[idx + 0];
                const float sg = srgbLin[idx + 1];
                const float sb = srgbLin[idx + 2];
                const float lum = 0.2126f * sr + 0.7152f * sg + 0.0722f * sb;
                lumSamples.push_back(lum);

                const float darkCh = std::min(sr, std::min(sg, sb));
                int bin = static_cast<int>(darkCh * 255.0f / 0.12f);
                if (bin < 0) bin = 0;
                if (bin > 255) bin = 255;
                hist[bin]++;
                totalSamples++;
            }
        }
        if (cfg.dehazeStrength > 0.0f && totalSamples > 0) {
            int target = std::max(1, totalSamples / 100); // 1st percentile
            int acc = 0;
            int p1Bin = 0;
            for (int b = 0; b < 256; ++b) {
                acc += hist[b];
                if (acc >= target) {
                    p1Bin = b;
                    break;
                }
            }
            const float p1Lin = (static_cast<float>(p1Bin) / 255.0f) * 0.12f;
            // Adaptive black-point anchor: removes milky telephoto/daylight atmospheric veil
            // so distant foliage & shadows stay crisp & 3D while protecting deep shadow detail.
            const bool strongDehaze = (cfg.zoomSrScale >= 2 || cfg.dehazeStrength >= 0.24f);
            const float veilCap = (cfg.colorProfile == COLOR_PROFILE_IPHONE && !strongDehaze)
                    ? 0.005f
                    : (strongDehaze ? 0.028f : 0.014f);
            // Respect the configured (now gentle) dehaze at 1x instead of clamping up to 0.30;
            // telephoto still needs the stronger atmospheric anchor.
            const float veilGain = strongDehaze ? std::max(cfg.dehazeStrength, 0.42f)
                                                : cfg.dehazeStrength;
            veilingFloor = std::min(veilCap, p1Lin * veilGain);
        }
        if (lumSamples.size() >= 16) {
            const size_t midIdx = lumSamples.size() / 2;
            std::nth_element(lumSamples.begin(), lumSamples.begin() + midIdx, lumSamples.end());
            p50Lum = lumSamples[midIdx];
            const size_t hiIdx = (lumSamples.size() * 98) / 100;
            std::nth_element(lumSamples.begin() + midIdx, lumSamples.begin() + hiIdx, lumSamples.end());
            p98Lum = lumSamples[hiIdx];
        }
    }

    if (g_debugCapture) {
        // plain rendering of the CCM output: median scaled to 18% grey, straight sRGB encode, no curve
        const float k = std::max(0.25f, std::min(16.0f, 0.18f / std::max(1e-4f, p50Lum)));
        g_dbgCcm.resize(N);
        parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y)
                for (int x = 0; x < W; ++x) {
                    const size_t i = static_cast<size_t>(y) * W + x;
                    g_dbgCcm[i] = dbgPackSrgb(srgbLin[i * 3] * k, srgbLin[i * 3 + 1] * k, srgbLin[i * 3 + 2] * k);
                }
        });
        g_dbgPreColor.assign(N, 0xFF000000u);
        if (!g_debugDir.empty()) {
            // half-resolution linear sRGB-primaries float32 (2x2 box), header: int32 w, h
            const int hw = W / 2, hh = H / 2;
            std::vector<float> half(static_cast<size_t>(hw) * hh * 3);
            for (int y = 0; y < hh; ++y)
                for (int x = 0; x < hw; ++x)
                    for (int c = 0; c < 3; ++c) {
                        const size_t a = (static_cast<size_t>(2 * y) * W + 2 * x) * 3 + c;
                        const size_t b = a + static_cast<size_t>(W) * 3;
                        half[(static_cast<size_t>(y) * hw + x) * 3 + c] =
                                0.25f * (srgbLin[a] + srgbLin[a + 3] + srgbLin[b] + srgbLin[b + 3]);
                    }
            if (FILE* f = std::fopen((g_debugDir + "/rear_lin_half.f32").c_str(), "wb")) {
                const int32_t hdr[2] = {hw, hh};
                std::fwrite(hdr, sizeof(hdr), 1, f);
                std::fwrite(half.data(), sizeof(float), half.size(), f);
                std::fclose(f);
            }
            if (FILE* f = std::fopen((g_debugDir + "/rear_tone_stats.txt").c_str(), "w")) {
                std::fprintf(f, "p50=%.6f p98=%.6f veil=%.6f iso=%d midTarget=%.4f shadowRec=%.3f lc=%.3f ft=%.3f gd=%.3f cd=%.3f dehaze=%.3f zoomSr=%d\n",
                        p50Lum, p98Lum, veilingFloor, meta.iso, cfg.targetMidtoneLinear, cfg.shadowRecoveryStrength,
                        cfg.localContrastStrength, cfg.fineTextureStrength, cfg.globalDepthStrength,
                        cfg.colorDepthStrength, cfg.dehazeStrength, cfg.zoomSrScale);
                std::fclose(f);
            }
        }
    }

    // Highlight-safe adaptive midtone anchor + smart Sony DRO shadow recovery:
    // - Protects bright sunlit outdoor scenes (prevents blown-out white roofs / over-bright leaves)
    // - Still lifts dark backlit foregrounds smoothly when p50Lum is genuinely dark
    float autoExpGain = 1.0f;
    if (cfg.targetMidtoneLinear > 0.05f && p50Lum > 0.005f) {
        if (p50Lum < cfg.targetMidtoneLinear) {
            const float wantGain = std::pow(cfg.targetMidtoneLinear / p50Lum, 0.65f);
            // Keep the conservative highlight-headroom cap even in Natural HDR: raising it lifted
            // the whole sky to flat white. Brightness for the subject comes from local shadow
            // recovery instead, so the sky keeps its gradient.
            float hlHeadroomCap = (p98Lum > 0.60f)
                    ? std::max(1.0f, std::min(1.30f, 1.15f / std::max(0.60f, p98Lum)))
                    : 1.85f;
            // only a genuinely dark scene (no bright sky/lamp); a backlit dawn has a dark p50 too
            if (cfg.colorProfile == COLOR_PROFILE_IPHONE && p50Lum < 0.03f && p98Lum < 0.25f) {
                // iPhone keeps the mood of dark scenes (faces are lifted separately from the masks)
                hlHeadroomCap = std::min(hlHeadroomCap, 1.30f);
            }
            autoExpGain = std::max(1.0f, std::min(hlHeadroomCap, wantGain));
        } else if (!cfg.naturalHdr && p50Lum > 0.20f && p98Lum > 0.72f) {
            // Gently pull down over-bright midday outdoor scenes to preserve highlight & foliage richness
            // (disabled in Natural HDR so it doesn't undo the brightening).
            const float pull = std::pow(0.20f / p50Lum, 0.45f);
            autoExpGain = std::max(0.78f, std::min(1.0f, pull));
        }
    }
    if (cfg.darkScene) {
        // Anchor the bright end, not the median, so a lamp in the frame keeps the scene from being
        // lifted. Mostly matters when shaky hands shortened the exposure.
        autoExpGain = std::max(autoExpGain, std::min(5.0f, 0.14f / std::max(1e-4f, p98Lum)));
    }
    if (cfg.extraExposureEv > 0.0f) {
        // Vivid +0.4 EV default brightness. Capped so the bright end (p98) does not go past ~0.92
        // linear: indoor/dim scenes get the full lift, bright skies/lamps keep their gradation.
        const float want = std::exp2(cfg.extraExposureEv);
        const float p98After = std::max(1e-4f, p98Lum * autoExpGain);
        const float cap = std::max(1.0f, 0.92f / p98After);
        autoExpGain *= std::min(want, cap);
    }
    const float nightScreen = room.lit * room.night; // a lit room keeps its brightness
    if (nightScreen > 0.0f && p50Lum * autoExpGain > kScreenRoomLevel) { // a night room stays a night room, however long the exposure
        autoExpGain += nightScreen * (std::max(std::min(1.0f, autoExpGain), kScreenRoomLevel / p50Lum) - autoExpGain);
    }
    // The headroom cap above guards the screen, which is held on its own: let the room be seen.
    const float roomLift = 1.0f + room.alone * (std::max(1.0f, std::min(kScreenAloneLift, kScreenAloneLevel / std::max(1e-4f, p50Lum * autoExpGain))) - 1.0f);
    autoExpGain *= roomLift;
    const float drRatio = (p98Lum * autoExpGain) / std::max(0.015f, p50Lum * autoExpGain);
    // Only add extra backlight lift when foreground is actually dark (not already bright midday sun)
    const float darkSceneMask = 1.0f - smoothstep(0.11f, 0.22f, p50Lum * autoExpGain);
    const float backlightExtraEv = (cfg.targetMidtoneLinear > 0.05f)
            ? (0.30f * smoothstep(7.0f, 18.0f, drRatio) * darkSceneMask)
            : 0.0f;
    const float shadowLiftEv = cfg.shadowRecoveryStrength
            * (0.38f + 0.62f * smoothstep(3.5f, 11.0f, drRatio)) * (0.45f + 0.55f * darkSceneMask)
            + backlightExtraEv;

    if (veilingFloor > 1e-5f || std::fabs(autoExpGain - 1.0f) > 0.008f) {
        parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                const size_t row = static_cast<size_t>(y) * W;
                for (int x = 0; x < W; ++x) {
                    const size_t idx = (row + x) * 3;
                    float r = srgbLin[idx + 0];
                    float g = srgbLin[idx + 1];
                    float b = srgbLin[idx + 2];
                    if (veilingFloor > 1e-5f) {
                        const float minC = std::min(r, std::min(g, b));
                        const float sub = veilingFloor * smoothstep(0.0f, 0.04f, minC);
                        r = std::max(0.0f, r - sub);
                        g = std::max(0.0f, g - sub);
                        b = std::max(0.0f, b - sub);
                    }
                    r *= autoExpGain;
                    g *= autoExpGain;
                    b *= autoExpGain;
                    srgbLin[idx + 0] = r;
                    srgbLin[idx + 1] = g;
                    srgbLin[idx + 2] = b;
                    const float lum = std::max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                    logLuma[row + x] = std::log2(lum + 1e-4f);
                }
            }
        });
    }

    const bool screenHeld = holdScreens(srgbLin, logLuma, meta, whitened, dim, room.alone, roomLift, numThreads);
    if (g_debugCapture && !g_debugDir.empty()) {
        if (FILE* f = std::fopen((g_debugDir + "/rear_tone_stats.txt").c_str(), "a")) {
            std::fprintf(f, "screenDim=%.2f screenRoom=%.2f alone=%.2f night=%.2f pink=%.2f gain=%.2f lift=%.2f screenHeld=%d\n", dim, room.lit, room.alone, room.night, room.pink, autoExpGain, roomLift, screenHeld ? 1 : 0);
            std::fclose(f);
        }
    }

    balanceDaylight(srgbLin, logLuma, W, H, cfg.daylight, cfg.doorway, numThreads);

    // Step 2: 3-Scale Edge-Preserving Local Contrast ("Mirrorless 3D Pop"):
    //   - Fine micro-texture (5x5 Gaussian residual)
    //   - Mid-scale clarity (pyramid L2/L3)
    //   - Broad macro-depth (pyramid L4/L5)
    std::vector<float> fineBlur, tmpBlur;
    gaussianBlur5x5(logLuma, tmpBlur, fineBlur, W, H, 1.35f, numThreads);
    tmpBlur.clear();
    tmpBlur.shrink_to_fit();

    std::vector<float> l1, l2, l3, l4, l5;
    int w1 = 0, h1 = 0, w2 = 0, h2 = 0, w3 = 0, h3 = 0, w4 = 0, h4 = 0, w5 = 0, h5 = 0;
    downsample2xFloat(logLuma, W, H, numThreads, l1, w1, h1);
    downsample2xFloat(l1, w1, h1, numThreads, l2, w2, h2);
    downsample2xFloat(l2, w2, h2, numThreads, l3, w3, h3);
    downsample2xFloat(l3, w3, h3, numThreads, l4, w4, h4);
    downsample2xFloat(l4, w4, h4, numThreads, l5, w5, h5);

    // Step 2.5: Auto Low-Light / Night Mode Enhancement
    // Activates smoothly from ISO 320 -> 2400+ (and on long exposures >= 0.5s):
    //   - 4-neighbor impulse / hot-pixel suppression (zero effect on real stars or edges)
    //   - ISO-adaptive 5x5 Gaussian chroma denoiser in opponent Cr/Cb space (zero luminance smear)
    //   - High-ISO fine-texture guard so sensor grain is never over-sharpened
    const float lowLightFactor = smoothstep(320.0f, 2400.0f, static_cast<float>(meta.iso));
    const bool isLongExposure = (meta.exposureTimeNs >= 500000000LL);
    if (lowLightFactor > 0.10f || isLongExposure) {
        std::vector<float> hpCopy(srgbLin);
        parallelFor(1, H - 1, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                const size_t row = static_cast<size_t>(y) * W;
                const size_t rowUp = static_cast<size_t>(y - 1) * W;
                const size_t rowDn = static_cast<size_t>(y + 1) * W;
                for (int x = 1; x < W - 1; ++x) {
                    const size_t idx = (row + x) * 3;
                    const size_t iL = (row + x - 1) * 3;
                    const size_t iR = (row + x + 1) * 3;
                    const size_t iU = (rowUp + x) * 3;
                    const size_t iD = (rowDn + x) * 3;
                    for (int c = 0; c < 3; ++c) {
                        const float v = hpCopy[idx + c];
                        const float n0 = hpCopy[iL + c];
                        const float n1 = hpCopy[iR + c];
                        const float n2 = hpCopy[iU + c];
                        const float n3 = hpCopy[iD + c];
                        const float maxN = std::max(std::max(n0, n1), std::max(n2, n3));
                        if (v > maxN * 2.2f + 0.03f) {
                            srgbLin[idx + c] = 0.25f * (n0 + n1 + n2 + n3);
                        }
                    }
                }
            }
        });
    }

    // Step 2.6: Luma-guided chroma denoise (1/4 grid joint-bilateral).
    // - iPhone: all luminances (ISO >= 150)
    // - Vivid (extraShadowEv > 0): strictly shadow pixels (lum < 0.28) so lifted darks have zero
    //   colour speckle while bright areas / sky (lum >= 0.28) are 0% touched!
    const bool vividShadowClean = (cfg.extraShadowEv > 0.0f);
    if (cfg.colorProfile == COLOR_PROFILE_IPHONE || vividShadowClean) {
        const float isoStart = vividShadowClean ? 80.0f : 150.0f;
        const float isoSpan  = vividShadowClean ? 720.0f : 1450.0f;
        const float isoT = std::max(0.0f, std::min(1.0f, (static_cast<float>(meta.iso) - isoStart) / isoSpan));
        const float cdnStrength = vividShadowClean
                ? (0.35f + 0.65f * isoT * isoT * (3.0f - 2.0f * isoT))
                : (isoT * isoT * (3.0f - 2.0f * isoT));
        if (cdnStrength > 0.01f && W >= 64 && H >= 64) {
            constexpr int F = 4;
            constexpr int R = 3;
            constexpr float kEps = 0.004f;
            const int ws = W / F, hs = H / F;
            const size_t Ns = static_cast<size_t>(ws) * hs;
            std::vector<float> Ls(Ns), crs(Ns), cbs(Ns), crs2(Ns), cbs2(Ns);
            parallelFor(0, hs, numThreads, [&](int yBegin, int yEnd) {
                for (int y = yBegin; y < yEnd; ++y)
                    for (int x = 0; x < ws; ++x) {
                        float sl = 0.0f, sr = 0.0f, sb = 0.0f;
                        for (int dy = 0; dy < F; ++dy)
                            for (int dx = 0; dx < F; ++dx) {
                                const size_t i = static_cast<size_t>(y * F + dy) * W + (x * F + dx);
                                const float r = srgbLin[i * 3], g = srgbLin[i * 3 + 1], b = srgbLin[i * 3 + 2];
                                const float lum = std::max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                                sl += logLuma[i];
                                sr += (r - lum) / (lum + kEps);
                                sb += (b - lum) / (lum + kEps);
                            }
                        const size_t o = static_cast<size_t>(y) * ws + x;
                        constexpr float inv = 1.0f / (F * F);
                        Ls[o] = sl * inv; crs[o] = sr * inv; cbs[o] = sb * inv;
                    }
            });
            constexpr float inv2Ss = 1.0f / (2.0f * 2.0f * 2.0f);
            constexpr float inv2Sl = 1.0f / (2.0f * 0.30f * 0.30f);
            constexpr float inv2Sc = 1.0f / (2.0f * 0.25f * 0.25f);
            parallelFor(0, hs, numThreads, [&](int yBegin, int yEnd) {
                for (int y = yBegin; y < yEnd; ++y)
                    for (int x = 0; x < ws; ++x) {
                        const size_t o = static_cast<size_t>(y) * ws + x;
                        float acc = 0.0f, ar = 0.0f, ab = 0.0f;
                        for (int dy = -R; dy <= R; ++dy) {
                            const int yy = clampIdx(y + dy, hs - 1);
                            for (int dx = -R; dx <= R; ++dx) {
                                const size_t q = static_cast<size_t>(yy) * ws + clampIdx(x + dx, ws - 1);
                                const float dl = Ls[q] - Ls[o];
                                const float dcr = crs[q] - crs[o], dcb = cbs[q] - cbs[o];
                                const float w = std::exp(-static_cast<float>(dx * dx + dy * dy) * inv2Ss
                                        - dl * dl * inv2Sl - (dcr * dcr + dcb * dcb) * inv2Sc);
                                acc += w; ar += w * crs[q]; ab += w * cbs[q];
                            }
                        }
                        crs2[o] = ar / acc; cbs2[o] = ab / acc;
                    }
            });
            constexpr float inv2Se = 1.0f / (2.0f * 0.35f * 0.35f);
            const float blendMax = 0.90f * cdnStrength;
            parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
                for (int y = yBegin; y < yEnd; ++y) {
                    const float fy = (static_cast<float>(y) + 0.5f) / F - 0.5f;
                    for (int x = 0; x < W; ++x) {
                        const float fx = (static_cast<float>(x) + 0.5f) / F - 0.5f;
                        const size_t i = static_cast<size_t>(y) * W + x;
                        const float lup = sampleBilinearFloat(Ls, ws, hs, fx, fy);
                        const float dl = logLuma[i] - lup;
                        const float k = blendMax * std::exp(-dl * dl * inv2Se);
                        if (k < 0.01f) continue;
                        float r = srgbLin[i * 3], g = srgbLin[i * 3 + 1], b = srgbLin[i * 3 + 2];
                        const float lum = std::max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                        const float darkGate = vividShadowClean ? (1.0f - smoothstep(0.12f, 0.28f, lum)) : 1.0f;
                        const float ke = k * darkGate;
                        if (ke < 0.01f) continue;
                        const float ncr = (r - lum) / (lum + kEps), ncb = (b - lum) / (lum + kEps);
                        const float ncr2 = ncr + ke * (sampleBilinearFloat(crs2, ws, hs, fx, fy) - ncr);
                        const float ncb2 = ncb + ke * (sampleBilinearFloat(cbs2, ws, hs, fx, fy) - ncb);
                        r = std::max(0.0f, lum + ncr2 * (lum + kEps));
                        b = std::max(0.0f, lum + ncb2 * (lum + kEps));
                        g = std::max(0.0f, (lum - 0.2126f * r - 0.0722f * b) / 0.7152f);
                        srgbLin[i * 3] = r; srgbLin[i * 3 + 1] = g; srgbLin[i * 3 + 2] = b;
                    }
                }
            });
        }
    }

    // Step 2.65 (Vivid high-ISO >= 700, shadow-only): Coarse 1/2-res 7x7 joint-bilateral luma + chroma
    // denoise (effective 14x14 px footprint) to erase 8-16 px medium-frequency wall/shadow blotches at
    // ISO 900-3200 while keeping edges, furniture & bright areas (lum >= 0.28) 100% razor-sharp!
    if (vividShadowClean && meta.iso >= 700 && W >= 64 && H >= 64) {
        const float hiIsoT = std::max(0.0f, std::min(1.0f, (static_cast<float>(meta.iso) - 700.0f) / 1100.0f));
        const float hiStr = hiIsoT * hiIsoT * (3.0f - 2.0f * hiIsoT);
        if (hiStr > 0.01f) {
            const int wh = W / 2, hh = H / 2;
            const size_t Nh = static_cast<size_t>(wh) * hh;
            constexpr float kEps = 0.004f;
            std::vector<float> Lh(Nh), Crh(Nh), Cbh(Nh), Lh2(Nh), Crh2(Nh), Cbh2(Nh);
            parallelFor(0, hh, numThreads, [&](int yBegin, int yEnd) {
                for (int y = yBegin; y < yEnd; ++y) {
                    for (int x = 0; x < wh; ++x) {
                        float sl = 0.0f, sr = 0.0f, sb = 0.0f;
                        for (int dy = 0; dy < 2; ++dy) {
                            const size_t row = static_cast<size_t>(y * 2 + dy) * W + x * 2;
                            for (int dx = 0; dx < 2; ++dx) {
                                const size_t i = row + dx;
                                const float r = srgbLin[i * 3], g = srgbLin[i * 3 + 1], b = srgbLin[i * 3 + 2];
                                const float lum = std::max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                                sl += logLuma[i];
                                sr += (r - lum) / (lum + kEps);
                                sb += (b - lum) / (lum + kEps);
                            }
                        }
                        const size_t o = static_cast<size_t>(y) * wh + x;
                        Lh[o] = 0.25f * sl; Crh[o] = 0.25f * sr; Cbh[o] = 0.25f * sb;
                    }
                }
            });
            const float sigL = 0.20f + 0.14f * hiStr;
            const float inv2SigL2 = 1.0f / (2.0f * sigL * sigL);
            const float inv2SigC2 = 1.0f / (2.0f * 0.28f * 0.28f);

            // Run 7x7 joint-bilateral on Adreno 722 Vulkan GPU (~15ms vs ~2s on CPU!), fallback to CPU
            if (!tryGpuShadowCoarseDenoise(Lh, Crh, Cbh, wh, hh, inv2SigL2, inv2SigC2, Lh2, Crh2, Cbh2)) {
                constexpr int LUT_N = 256;
                constexpr float LUT_MAX = 6.0f;
                constexpr float LUT_SCALE = (LUT_N - 1) / LUT_MAX;
                float expLut[LUT_N];
                for (int k = 0; k < LUT_N; ++k) expLut[k] = std::exp(-static_cast<float>(k) / LUT_SCALE);
                float spW7[7][7];
                for (int dy = -3; dy <= 3; ++dy)
                    for (int dx = -3; dx <= 3; ++dx)
                        spW7[dy + 3][dx + 3] = std::exp(-static_cast<float>(dx * dx + dy * dy) / (2.0f * 2.1f * 2.1f));

                parallelFor(0, hh, numThreads, [&](int yBegin, int yEnd) {
                    for (int y = yBegin; y < yEnd; ++y) {
                        const size_t row = static_cast<size_t>(y) * wh;
                        for (int x = 0; x < wh; ++x) {
                            const size_t o = row + x;
                            const float l0 = Lh[o];
                            if (l0 >= -1.80f) { // exp2(-1.80) ~= 0.29 -> skip bright regions!
                                Lh2[o] = l0; Crh2[o] = Crh[o]; Cbh2[o] = Cbh[o];
                                continue;
                            }
                            const float cr0 = Crh[o], cb0 = Cbh[o];
                            float wSumL = 0.0f, aL = 0.0f;
                            float wSumC = 0.0f, aCr = 0.0f, aCb = 0.0f;
                            for (int dy = -3; dy <= 3; ++dy) {
                                const int ny = clampIdx(y + dy, hh - 1);
                                const size_t nRow = static_cast<size_t>(ny) * wh;
                                for (int dx = -3; dx <= 3; ++dx) {
                                    const size_t q = nRow + clampIdx(x + dx, wh - 1);
                                    const float sw = spW7[dy + 3][dx + 3];
                                    const float dl = Lh[q] - l0;
                                    const float argL = dl * dl * inv2SigL2;
                                    const int li = std::min(LUT_N - 1, static_cast<int>(argL * LUT_SCALE));
                                    const float wl = sw * expLut[li];
                                    wSumL += wl; aL += wl * Lh[q];

                                    const float dcr = Crh[q] - cr0, dcb = Cbh[q] - cb0;
                                    const float argC = argL * 0.6f + (dcr * dcr + dcb * dcb) * inv2SigC2;
                                    const int ci = std::min(LUT_N - 1, static_cast<int>(argC * LUT_SCALE));
                                    const float wc2 = sw * expLut[ci];
                                    wSumC += wc2; aCr += wc2 * Crh[q]; aCb += wc2 * Cbh[q];
                                }
                            }
                            Lh2[o]  = (wSumL > 1e-5f) ? (aL / wSumL) : l0;
                            Crh2[o] = (wSumC > 1e-5f) ? (aCr / wSumC) : cr0;
                            Cbh2[o] = (wSumC > 1e-5f) ? (aCb / wSumC) : cb0;
                        }
                    }
                });
            }

            const float blendLMax = 0.25f * hiStr;
            const float blendCMax = 0.90f * hiStr;
            const float inv2Edge2 = 1.0f / (2.0f * 0.24f * 0.24f);
            parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
                for (int y = yBegin; y < yEnd; ++y) {
                    const float fy = (static_cast<float>(y) + 0.5f) * 0.5f - 0.5f;
                    const size_t row = static_cast<size_t>(y) * W;
                    for (int x = 0; x < W; ++x) {
                        const size_t i = row + x;
                        const float l0 = logLuma[i];
                        if (l0 >= -1.84f) continue; // exp2(-1.84) ~= 0.28 -> bright areas/sky 0% touched!
                        const float lum = std::exp2(l0);
                        const float darkGate = 1.0f - smoothstep(0.10f, 0.28f, lum);
                        if (darkGate < 0.01f) continue;
                        const float fx = (static_cast<float>(x) + 0.5f) * 0.5f - 0.5f;
                        const float lup = sampleBilinearFloat(Lh, wh, hh, fx, fy);
                        const float dl = l0 - lup;
                        const float edgeKeep = std::exp(-dl * dl * inv2Edge2);
                        const float kl = blendLMax * darkGate * edgeKeep;
                        const float kc = blendCMax * darkGate * edgeKeep;
                        if (kl < 0.01f && kc < 0.01f) continue;

                        const float targetL = sampleBilinearFloat(Lh2, wh, hh, fx, fy);
                        const float newL = l0 + kl * (targetL - l0);
                        const float ratio = std::exp2(newL - l0);
                        logLuma[i] = newL;

                        float r = srgbLin[i * 3] * ratio;
                        float g = srgbLin[i * 3 + 1] * ratio;
                        float b = srgbLin[i * 3 + 2] * ratio;
                        const float nLum = std::max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                        const float ncr = (r - nLum) / (nLum + kEps), ncb = (b - nLum) / (nLum + kEps);
                        const float ncr2 = ncr + kc * (sampleBilinearFloat(Crh2, wh, hh, fx, fy) - ncr);
                        const float ncb2 = ncb + kc * (sampleBilinearFloat(Cbh2, wh, hh, fx, fy) - ncb);
                        r = std::max(0.0f, nLum + ncr2 * (nLum + kEps));
                        b = std::max(0.0f, nLum + ncb2 * (nLum + kEps));
                        g = std::max(0.0f, (nLum - 0.2126f * r - 0.0722f * b) / 0.7152f);
                        srgbLin[i * 3] = r; srgbLin[i * 3 + 1] = g; srgbLin[i * 3 + 2] = b;
                    }
                }
            });
        }
    }

    // Step 2.7 (Vivid shadow-only): Edge-preserving 5x5 bilateral luma denoise strictly in darks
    // (lum < 0.26) BEFORE the shadow lift so raising shadows by +0.65 EV never amplifies grain,
    // while bright areas & sky (lum >= 0.26) stay 100% untouched and razor-sharp!
    // Runs on Adreno 722 Vulkan GPU (~25ms, ice-cool!) with automatic CPU fallback.
    if (vividShadowClean && W >= 32 && H >= 32) {
        const float isoN = std::max(0.0f, std::min(1.0f, (static_cast<float>(meta.iso) - 80.0f) / 1120.0f));
        const float sigmaLog = 0.16f + 0.16f * isoN; // edge-preserving threshold in EV stops
        const float maxBlend = 0.40f + 0.45f * isoN;
        if (!tryGpuShadowLumaDenoise(srgbLin, logLuma, W, H, sigmaLog, maxBlend)) {
            const float inv2SigLog2 = 1.0f / (2.0f * sigmaLog * sigmaLog);
            constexpr int LUT_N = 256;
            constexpr float LUT_MAX = 6.0f;
            constexpr float LUT_SCALE = (LUT_N - 1) / LUT_MAX;
            float expLut[LUT_N];
            for (int k = 0; k < LUT_N; ++k) expLut[k] = std::exp(-static_cast<float>(k) / LUT_SCALE);
            float spW[5][5];
            for (int dy = -2; dy <= 2; ++dy)
                for (int dx = -2; dx <= 2; ++dx)
                    spW[dy + 2][dx + 2] = std::exp(-static_cast<float>(dx * dx + dy * dy) / (2.0f * 1.45f * 1.45f));

            std::vector<float> cleanLog(logLuma);
            parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
                for (int y = yBegin; y < yEnd; ++y) {
                    const size_t row = static_cast<size_t>(y) * W;
                    for (int x = 0; x < W; ++x) {
                        const size_t i = row + x;
                        const float l0 = logLuma[i];
                        if (l0 >= -1.94f) continue; // exp2(-1.94) ~= 0.26 -> skip all midtones, brights & sky!
                        const float lum = std::exp2(l0);
                        const float darkW = maxBlend * (1.0f - smoothstep(0.08f, 0.26f, lum));
                        if (darkW < 0.01f) continue;
                        float sumL = 0.0f, sumW = 0.0f;
                        for (int dy = -2; dy <= 2; ++dy) {
                            const int ny = clampIdx(y + dy, H - 1);
                            const size_t nRow = static_cast<size_t>(ny) * W;
                            for (int dx = -2; dx <= 2; ++dx) {
                                const int nx = clampIdx(x + dx, W - 1);
                                const float nl = logLuma[nRow + nx];
                                const float d = nl - l0;
                                const int li = std::min(LUT_N - 1, static_cast<int>(d * d * inv2SigLog2 * LUT_SCALE));
                                const float w = spW[dy + 2][dx + 2] * expLut[li];
                                sumL += nl * w;
                                sumW += w;
                            }
                        }
                        const float filtL = (sumW > 1e-5f) ? (sumL / sumW) : l0;
                        const float newL = l0 + darkW * (filtL - l0);
                        cleanLog[i] = newL;
                        const float ratio = std::exp2(newL - l0);
                        srgbLin[i * 3 + 0] *= ratio;
                        srgbLin[i * 3 + 1] *= ratio;
                        srgbLin[i * 3 + 2] *= ratio;
                    }
                }
            });
            logLuma.swap(cleanLog);
        }
    }

    // Step 3: Chroma-only denoise (deep shadow clean at base ISO; ISO-adaptive 5x5 at night)
    std::vector<float> shadowCr(N), shadowCb(N);
    parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const size_t row = static_cast<size_t>(y) * W;
            for (int x = 0; x < W; ++x) {
                const size_t idx = (row + x) * 3;
                const float r = srgbLin[idx + 0];
                const float g = srgbLin[idx + 1];
                const float b = srgbLin[idx + 2];
                const float lum = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                shadowCr[row + x] = r - lum;
                shadowCb[row + x] = b - lum;
            }
        }
    });

    std::vector<float> smoothCr, smoothCb;
    const bool useNightChroma = (lowLightFactor > 0.05f);
    if (useNightChroma) {
        std::vector<float> tmpC;
        const float chromaSigma = 1.45f + 1.15f * lowLightFactor;
        gaussianBlur5x5(shadowCr, tmpC, smoothCr, W, H, chromaSigma, numThreads);
        gaussianBlur5x5(shadowCb, tmpC, smoothCb, W, H, chromaSigma, numThreads);
    }
    const float chromaCeiling = 0.045f + 0.42f * lowLightFactor;
    const float chromaMaxBlend = 0.65f + 0.27f * lowLightFactor;

    // Step 4: 3-scale 3D pop + chroma clean + AgX/filmic highlight roll-off + Film Simulation profile
    outArgb8888.resize(N);
    const int colorProfile = cfg.colorProfile;
    const float ft = cfg.fineTextureStrength * (1.0f - 0.40f * lowLightFactor);
    const float lc = cfg.localContrastStrength * (1.0f - 0.22f * lowLightFactor);
    const float gd = cfg.globalDepthStrength;
    const float cd = cfg.colorDepthStrength;
    const float comp = (colorProfile == COLOR_PROFILE_CLASSIC_CHROME)
            ? (cfg.highlightCompression + 0.06f)
            : cfg.highlightCompression;
    const float effectiveShadowLiftEv = (colorProfile == COLOR_PROFILE_RICH_WARM)
            ? (shadowLiftEv + 0.12f)
            : ((colorProfile == COLOR_PROFILE_CLASSIC_CHROME)
                    ? (shadowLiftEv * 0.78f)
                    : ((colorProfile == COLOR_PROFILE_A6000_VIVID) ? (shadowLiftEv * 0.74f)
                    : ((colorProfile == COLOR_PROFILE_IPHONE)
                            // daylight: open the shadows (iPhone p5 ~0.06-0.23); dark scenes: keep them dark
                            // "lit" = bright midtones OR bright regions in frame (daylight / backlit sky);
                            // backlit scenes (high DR) get the extra lift too
                            ? cfg.shadowRecoveryStrength
                                    * std::max(smoothstep(0.03f, 0.10f, p50Lum * autoExpGain),
                                               smoothstep(0.25f, 0.60f, p98Lum * autoExpGain))
                                    * (0.55f + 0.45f * smoothstep(3.5f, 11.0f, drRatio))
                                    + 1.6f * backlightExtraEv
                            : shadowLiftEv)));

    // Smart HDR halo-free regional shadow lift for BOTH iPhone and ZEISS Natural HDR:
    // - Well-lit low-DR scenes: gentle lift so shadows stay crisp and 3D (ZEISS slightly gentler)
    // - Backlit / high-DR scenes: strong natural lift so dark areas aren't crushed black
    const float iphoneLitScene = std::max(
            smoothstep(0.025f, 0.10f, p50Lum * autoExpGain),
            smoothstep(0.25f, 0.60f, p98Lum * autoExpGain));
    const float iphoneBacklitNeed = smoothstep(4.5f, 14.0f, drRatio)
            * (1.0f - smoothstep(0.14f, 0.28f, p50Lum * autoExpGain));
    const bool useRegionalHdrShadow = (colorProfile == COLOR_PROFILE_IPHONE || colorProfile == COLOR_PROFILE_ZEISS);
    const float regionalHdrScale = (colorProfile == COLOR_PROFILE_ZEISS) ? 0.85f : 1.0f;
    // iPhone: 0.50x because the deep toe is lifted too (blackAnchor below); more flattened
    // walls/foliage and washed out sunlit wood (gate ~2x a Sony render), less left shadows heavy.
    const float iphoneRegionalScale = (colorProfile == COLOR_PROFILE_IPHONE) ? 0.50f : 1.0f;
    const float iphoneLocalShadowEv = useRegionalHdrShadow
            ? regionalHdrScale * iphoneRegionalScale
                    * (0.12f + (0.28f + 0.78f * iphoneBacklitNeed) * iphoneLitScene + 1.10f * backlightExtraEv)
            : 0.0f;
    // iPhone regional highlight compression: big bright regions (overcast/bright sky, sunlit walls)
    // are pulled down locally, edge-guided, so they keep gradation instead of piling up near white.
    const float iphoneRegionalHlEv = (colorProfile == COLOR_PROFILE_IPHONE)
            ? 0.30f * smoothstep(0.8f, 3.0f, p98Lum * autoExpGain)
            : 0.0f;

    // iPhone 16 highlight density: keep p95 calm & rich (~0.72 linear = ~0.865 sRGB) like the 7 iPhone 16 samples
    float iphoneWhiteGain = 1.0f;
    if (colorProfile == COLOR_PROFILE_IPHONE) {
        const float hi = iphoneSmartHdrTonemap(p98Lum * autoExpGain);
        if (hi > 0.04f && hi < 0.72f) {
            const float cap = (p50Lum * autoExpGain < 0.025f && p98Lum * autoExpGain < 0.25f) ? 1.15f : 1.35f;
            iphoneWhiteGain = std::min(cap, 0.72f / hi);
        }
    }

    // iPhone: region luminance for the shadow lift that ignores thin dark structures. A grey closing
    // (max then min, 9 px at half res) erases wires, cables and twigs against a bright sky while large
    // dark areas (gate, door, trees) keep their own level, so only real shadow regions get lifted.
    const float extraShadowEv = cfg.extraShadowEv;
    const bool iphoneThinGuard = ((colorProfile == COLOR_PROFILE_IPHONE) && useRegionalHdrShadow)
            || extraShadowEv > 0.0f;
    std::vector<float> regionLumHalf;
    const int wc = (W + 1) / 2, hc = (H + 1) / 2;
    if (iphoneThinGuard) {
        regionLumHalf.assign(static_cast<size_t>(wc) * hc, 0.0f);
        parallelFor(0, hc, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                for (int x = 0; x < wc; ++x) {
                    float acc = 0.0f;
                    for (int dy = 0; dy < 2; ++dy) {
                        for (int dx = 0; dx < 2; ++dx) {
                            const size_t j = (static_cast<size_t>(std::min(H - 1, 2 * y + dy)) * W
                                    + std::min(W - 1, 2 * x + dx)) * 3;
                            acc += 0.2126f * srgbLin[j] + 0.7152f * srgbLin[j + 1] + 0.0722f * srgbLin[j + 2];
                        }
                    }
                    regionLumHalf[static_cast<size_t>(y) * wc + x] = 0.25f * acc;
                }
            }
        });
        minMaxFilter(regionLumHalf, wc, hc, 4, true, numThreads);
        minMaxFilter(regionLumHalf, wc, hc, 4, false, numThreads);
        gaussianBlurFloat(regionLumHalf, wc, hc, 2.25f, numThreads);
    }
    // iPhone: final linear RGB is kept so the highlight gamut guard can use a smooth gain map
    const bool iphoneGamut = (colorProfile == COLOR_PROFILE_IPHONE);
    std::vector<float> iphonePost;
    if (iphoneGamut) iphonePost.resize(N * 3);

    // GPU Acceleration: execute entire Step-4 per-pixel 3D pop + chroma clean + Filmic S-curve +
    // all 5 Film Profiles + AgX highlight roll-off + sRGB ARGB8888 pack on Vulkan 1.1 GPU (Adreno 722).
    // Automatically falls through to CPU below if Vulkan is unavailable.
    const std::vector<float>& activeCr = useNightChroma ? smoothCr : shadowCr;
    const std::vector<float>& activeCb = useNightChroma ? smoothCb : shadowCb;
    // Run Step-4 on Adreno 722 Vulkan GPU for Vivid (with or without HDR toggle!) & all Sony profiles!
    // Only ZEISS & legacy iPhone regional-HDR paths stay on CPU.
    const bool gpuSupportedProfile = (colorProfile != COLOR_PROFILE_ZEISS && colorProfile != COLOR_PROFILE_IPHONE);
    if (gpuSupportedProfile && tryGpuApplyToneMapAndColorScience(
            srgbLin, logLuma, fineBlur,
            l2, w2, h2, l3, w3, h3, l4, w4, h4, l5, w5, h5,
            activeCr, activeCb, W, H,
            colorProfile, useNightChroma,
            ft, lc, gd, cd, comp, cfg.highlightWhitePoint, effectiveShadowLiftEv,
            chromaCeiling, chromaMaxBlend,
            regionLumHalf, wc, hc, extraShadowEv, outArgb8888)) {
        if (outUsedGpu) *outUsedGpu = true;
        return;
    }

    parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const size_t row = static_cast<size_t>(y) * W;
            const int ym1 = clampIdx(y - 1, H - 1);
            const int yp1 = clampIdx(y + 1, H - 1);
            const float fy2 = (static_cast<float>(y) + 0.5f) * 0.25f - 0.5f;
            const float fy3 = (static_cast<float>(y) + 0.5f) * 0.125f - 0.5f;
            const float fy4 = (static_cast<float>(y) + 0.5f) * 0.0625f - 0.5f;
            const float fy5 = (static_cast<float>(y) + 0.5f) * 0.03125f - 0.5f;

            for (int x = 0; x < W; ++x) {
                const size_t i = row + x;
                const size_t idx = i * 3;
                float r = srgbLin[idx + 0];
                float g = srgbLin[idx + 1];
                float b = srgbLin[idx + 2];
                const float lum = std::max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b);

                // Clean chroma noise (deep shadows at base ISO; shadows + midtones at high ISO night)
                if (lum < chromaCeiling) {
                    float avgCr, avgCb;
                    if (useNightChroma) {
                        avgCr = smoothCr[i];
                        avgCb = smoothCb[i];
                    } else {
                        const int xm1 = clampIdx(x - 1, W - 1);
                        const int xp1 = clampIdx(x + 1, W - 1);
                        avgCr = 0.2f * (shadowCr[i]
                                + shadowCr[static_cast<size_t>(ym1) * W + x]
                                + shadowCr[static_cast<size_t>(yp1) * W + x]
                                + shadowCr[row + xm1] + shadowCr[row + xp1]);
                        avgCb = 0.2f * (shadowCb[i]
                                + shadowCb[static_cast<size_t>(ym1) * W + x]
                                + shadowCb[static_cast<size_t>(yp1) * W + x]
                                + shadowCb[row + xm1] + shadowCb[row + xp1]);
                    }
                    const float blend = (chromaCeiling - lum) / chromaCeiling;
                    const float newCr = shadowCr[i] + blend * chromaMaxBlend * (avgCr - shadowCr[i]);
                    const float newCb = shadowCb[i] + blend * chromaMaxBlend * (avgCb - shadowCb[i]);
                    r = std::max(0.0f, lum + newCr);
                    b = std::max(0.0f, lum + newCb);
                    g = std::max(0.0f, (lum - 0.2126f * r - 0.0722f * b) / 0.7152f);
                }

                // 3-scale edge-preserving local contrast (fine micro-texture + mid clarity + broad depth)
                const float shadowGate = lum / (lum + 0.012f);
                // Gently taper boost in extreme linear highlights (> 1.2) so recovered HDR highlights stay silky
                const float hlGate = 1.0f / (1.0f + 0.35f * std::max(0.0f, lum - 1.0f));
                const float scaleGate = shadowGate * hlGate;

                float totalLogBoost = 0.0f;
                // Natural mirrorless shadow recovery (Sony DRO / Fujifilm DR style) or iPhone Smart HDR
                // multi-scale regional tone lift (driven by broad macro luminance so shadow contrast stays crisp!)
                if (useRegionalHdrShadow && iphoneLocalShadowEv > 0.0f && w5 >= 2 && h5 >= 2) {
                    const float fx4s = (static_cast<float>(x) + 0.5f) * 0.0625f - 0.5f;
                    const float fx5s = (static_cast<float>(x) + 0.5f) * 0.03125f - 0.5f;
                    const float b4s = sampleBilinearFloat(l4, w4, h4, fx4s, fy4);
                    const float b5s = sampleBilinearFloat(l5, w5, h5, fx5s, fy5);
                    const float macroLog = 0.5f * (b4s + b5s);
                    // Edge-preserving bilateral guide: across high-contrast boundaries (mattress/door
                    // against bright road/sky), smoothly fall back to pixel lum so ZERO bright/dark
                    // halo can ever form along edges, while uniform shadow regions keep full micro-contrast!
                    const float logDiff = logLuma[i] - macroLog;
                    const float bilatW = std::exp(-(logDiff * logDiff) / (2.0f * 0.65f * 0.65f));
                    float effLum = std::max(lum, std::exp2(logLuma[i] + bilatW * (macroLog - logLuma[i])));
                    if (iphoneThinGuard) {
                        effLum = std::max(effLum, sampleBilinearFloat(regionLumHalf, wc, hc,
                                (static_cast<float>(x) + 0.5f) * 0.5f - 0.5f,
                                (static_cast<float>(y) + 0.5f) * 0.5f - 0.5f));
                    }
                    const float regionMask = 1.0f - smoothstep(0.025f, 0.22f, effLum);
                    const float pixelHlGuard = 1.0f - smoothstep(0.20f, 0.45f, lum);
                    // iPhone: smooth toe, deep shadows (black motorbike, under-car) get lifted with
                    // their surroundings instead of being pinned to black (was a broken, blotchy toe)
                    const float blackAnchor = (colorProfile == COLOR_PROFILE_IPHONE)
                            ? smoothstep(0.0015f, 0.010f, lum)
                            : smoothstep(0.005f, 0.032f, lum);
                    totalLogBoost += iphoneLocalShadowEv * regionMask * pixelHlGuard * blackAnchor;
                    if (iphoneRegionalHlEv > 0.0f) {
                        const float effHi = std::exp2(logLuma[i] + bilatW * (macroLog - logLuma[i]));
                        totalLogBoost -= iphoneRegionalHlEv * smoothstep(0.35f, 1.6f, effHi)
                                * smoothstep(0.10f, 0.40f, lum);
                    }
                } else if (effectiveShadowLiftEv > 0.0f) {
                    // Toe anchor: never lift the deepest blacks (prevents a grey "fog" in dark rooms).
                    // Lift ramps in only above ~0.3% and reaches full effect around 5% luminance, so
                    // mid-shadows (fan/table/floor) brighten but true black walls stay grounded.
                    const float shadowMask = (1.0f - smoothstep(0.02f, 0.26f, lum))
                                           * smoothstep(0.003f, 0.050f, lum);
                    totalLogBoost += effectiveShadowLiftEv * shadowMask;
                }
                float shadowLiftFrac = 0.0f;
                if (extraShadowEv > 0.0f && w5 >= 2 && h5 >= 2) {
                    // Vivid shadow-only region lift: strictly dark regions (lum < 0.28, regLum < 0.20).
                    // Grey-closed regionLumHalf ensures thin dark wires/twigs against bright sky stay dark,
                    // and bright areas/sky (lum >= 0.28) receive EXACTLY 0.0 EV (100% identical to Sony!).
                    const float fx4e = (static_cast<float>(x) + 0.5f) * 0.0625f - 0.5f;
                    const float fx5e = (static_cast<float>(x) + 0.5f) * 0.03125f - 0.5f;
                    const float macroLogE = 0.5f * (sampleBilinearFloat(l4, w4, h4, fx4e, fy4)
                            + sampleBilinearFloat(l5, w5, h5, fx5e, fy5));
                    const float dE = logLuma[i] - macroLogE;
                    const float bwE = std::exp(-(dE * dE) / (2.0f * 0.65f * 0.65f));
                    float regLum = std::max(lum, std::exp2(logLuma[i] + bwE * (macroLogE - logLuma[i])));
                    regLum = std::max(regLum, sampleBilinearFloat(regionLumHalf, wc, hc,
                            (static_cast<float>(x) + 0.5f) * 0.5f - 0.5f,
                            (static_cast<float>(y) + 0.5f) * 0.5f - 0.5f));
                    shadowLiftFrac = (1.0f - smoothstep(0.025f, 0.20f, regLum))
                                   * (1.0f - smoothstep(0.12f, 0.28f, lum))
                                   * smoothstep(0.010f, 0.055f, lum);
                    totalLogBoost += extraShadowEv * shadowLiftFrac;
                }
                if (ft > 0.0f) {
                    const float fineDetail = logLuma[i] - fineBlur[i];
                    const float mag = std::fabs(fineDetail);
                    const float texGate = mag / (mag + 0.025f);
                    // Keep full micro-sharpening in Vivid shadows so detail matches Sony
                    const float ftDamp = 1.0f;
                    totalLogBoost += std::max(-0.22f, std::min(0.22f, fineDetail * ft * ftDamp * texGate * scaleGate));
                }
                if (lc > 0.0f) {
                    const float fx2 = (static_cast<float>(x) + 0.5f) * 0.25f - 0.5f;
                    const float fx3 = (static_cast<float>(x) + 0.5f) * 0.125f - 0.5f;
                    const float base2 = sampleBilinearFloat(l2, w2, h2, fx2, fy2);
                    const float base3 = sampleBilinearFloat(l3, w3, h3, fx3, fy3);
                    const float midDetail = logLuma[i] - (0.55f * base2 + 0.45f * base3);
                    // Edge-preserving halo guard for iPhone & ZEISS HDR: suppress boost on large step edges
                    const float edgeDamp = useRegionalHdrShadow
                            ? (1.0f / (1.0f + (midDetail * midDetail) / (0.42f * 0.42f)))
                            : 1.0f;
                    totalLogBoost += std::max(-0.28f, std::min(0.28f, midDetail * lc * scaleGate * edgeDamp));
                }
                if (gd > 0.0f && w5 >= 2 && h5 >= 2) {
                    const float fx4 = (static_cast<float>(x) + 0.5f) * 0.0625f - 0.5f;
                    const float fx5 = (static_cast<float>(x) + 0.5f) * 0.03125f - 0.5f;
                    const float base4 = sampleBilinearFloat(l4, w4, h4, fx4, fy4);
                    const float base5 = sampleBilinearFloat(l5, w5, h5, fx5, fy5);
                    const float macroDetail = (0.5f * (base4 + base5));
                    const float depthDiff = logLuma[i] - macroDetail;
                    const float edgeDampG = useRegionalHdrShadow
                            ? (1.0f / (1.0f + (depthDiff * depthDiff) / (0.45f * 0.45f)))
                            : 1.0f;
                    totalLogBoost += std::max(-0.14f, std::min(0.14f, depthDiff * gd * scaleGate * edgeDampG));
                }
                if (totalLogBoost != 0.0f) {
                    const float boost = std::exp2(totalLogBoost);
                    r *= boost;
                    g *= boost;
                    b *= boost;
                }

                // Wide-latitude luminance-preserving filmic highlight roll-off
                const float lumBoosted = std::max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                float mappedLum = (colorProfile == COLOR_PROFILE_IPHONE)
                        ? iphoneSmartHdrTonemap(lumBoosted)
                        : filmicTonemapWide(lumBoosted, comp, cfg.highlightWhitePoint);
                // Natural mirrorless S-curve contrast: grounded true blacks + subtle clean midtone clarity
                if (colorProfile == COLOR_PROFILE_SONY_STANDARD) {
                    const float brillMask = smoothstep(0.16f, 0.44f, mappedLum)
                                          * (1.0f - smoothstep(0.68f, 0.90f, mappedLum));
                    const float deepAnchor = 1.0f - smoothstep(0.01f, 0.13f, mappedLum);
                    mappedLum = std::max(0.0f, std::min(1.0f,
                            mappedLum * (1.0f + 0.032f * brillMask - 0.048f * deepAnchor)));
                } else if (colorProfile == COLOR_PROFILE_IPHONE) {
                    // iPhone 16 Smart HDR 5: dense, calm highlights (p95 ~ 0.84-0.88), rich midtones, crisp blacks.
                    const float midLift = smoothstep(0.08f, 0.30f, mappedLum)
                                        * (1.0f - smoothstep(0.55f, 0.85f, mappedLum));
                    const float deepAnchor = 1.0f - smoothstep(0.006f, 0.085f, mappedLum);
                    const float wgMask = smoothstep(0.025f, 0.28f, mappedLum);
                    const float effWhiteGain = 1.0f + (iphoneWhiteGain - 1.0f) * wgMask;
                    // deep anchor 0.14 -> 0.05: it crushed the toe (p8 0.03-0.06 vs iPhone 0.09-0.20)
                    float mm = mappedLum * (1.0f + 0.03f * midLift - 0.05f * deepAnchor) * effWhiteGain;
                    if (mm > 0.78f) mm = 0.78f + 0.22f * (1.0f - std::exp(-(mm - 0.78f) / 0.22f)); // calm silky highlight shoulder
                    mappedLum = std::max(0.0f, std::min(1.0f, mm));
                } else if (colorProfile == COLOR_PROFILE_ZEISS) {
                    // ZEISS Natural HDR: keep authentic ZEISS color science while lifting darks/midtones
                    // gently and naturally so shadows aren't crushed dark and highlights roll off smoothly.
                    const float midOpen = smoothstep(0.02f, 0.28f, mappedLum)
                                        * (1.0f - smoothstep(0.58f, 0.88f, mappedLum));
                    const float deepAnchor = 1.0f - smoothstep(0.003f, 0.045f, mappedLum);
                    mappedLum = std::max(0.0f, std::min(1.0f,
                            mappedLum * (1.0f + 0.08f * midOpen - 0.05f * deepAnchor)));
                } else if (colorProfile == COLOR_PROFILE_A6000_VIVID) {
                    // Sony A6000 Vivid (calibrated to daylight APS-C reference samples):
                    // Grounded shadow depth + clean sunlit midtone pop without blowing out highlights
                    const float brillMask = smoothstep(0.14f, 0.42f, mappedLum)
                                          * (1.0f - smoothstep(0.68f, 0.91f, mappedLum));
                    const float deepAnchor = 1.0f - smoothstep(0.01f, 0.15f, mappedLum);
                    mappedLum = std::max(0.0f, std::min(1.0f,
                            mappedLum * (1.0f + 0.045f * brillMask - 0.068f * deepAnchor)));
                }
                const float lumRatio = mappedLum / lumBoosted;
                r *= lumRatio;
                g *= lumRatio;
                b *= lumRatio;

                // High-contrast backlit edge defringe (removes axial/LoCA blue & purple fringing on
                // thin black power lines, tree branches & lamp rims against bright sky across all
                // color profiles without touching real blue sky or blue objects).
                // By day balanceDaylight() has done this already, and this one greys the rim of clouds.
                if (colorProfile != COLOR_PROFILE_MONOCHROME && mappedLum < 0.72f && cfg.daylight <= 0.0f) {
                    const float maxRG = std::max(r, g);
                    const float blueEx = b - maxRG;
                    const float purpEx = std::min(r, b) - g;
                    if (blueEx > 0.014f || purpEx > 0.012f) {
                        const float centerRawY = 0.2126f * srgbLin[idx + 0]
                                               + 0.7152f * srgbLin[idx + 1]
                                               + 0.0722f * srgbLin[idx + 2];
                        float maxNbY = centerRawY;
                        static constexpr int kOff[8][2] = {
                            {-2, 0}, {2, 0}, {0, -2}, {0, 2},
                            {-4, -4}, {4, -4}, {-4, 4}, {4, 4}
                        };
                        for (int k = 0; k < 8; ++k) {
                            const int nx = clampIdx(x + kOff[k][0], W - 1);
                            const int ny = clampIdx(y + kOff[k][1], H - 1);
                            const size_t nIdx = (static_cast<size_t>(ny) * W + nx) * 3;
                            const float nyY = 0.2126f * srgbLin[nIdx + 0]
                                            + 0.7152f * srgbLin[nIdx + 1]
                                            + 0.0722f * srgbLin[nIdx + 2];
                            if (nyY > maxNbY) maxNbY = nyY;
                        }
                        // Trigger ONLY on high-contrast dark-next-to-bright-sky edges
                        const float contrastRatio = maxNbY / std::max(0.015f, centerRawY);
                        const float edgeMask = smoothstep(0.45f, 0.90f, maxNbY)
                                             * smoothstep(1.40f, 2.50f, contrastRatio)
                                             * (1.0f - smoothstep(0.50f, 0.72f, mappedLum));
                        if (edgeMask > 0.02f) {
                            const float fringeStrength = std::max(
                                    smoothstep(0.012f, 0.07f, blueEx),
                                    smoothstep(0.010f, 0.05f, purpEx));
                            const float defringe = 0.95f * edgeMask * fringeStrength;
                            const float neutralY = 0.2126f * r + 0.7152f * g + 0.0722f * std::min(b, maxRG);
                            r = r + defringe * (neutralY - r);
                            g = g + defringe * (neutralY - g);
                            b = b + defringe * (neutralY - b);
                        }
                    }
                }

                // Color Science / Film Simulation Profile (processed in linear space before sRGB)
                if (g_debugCapture) g_dbgPreColor[i] = dbgPackSrgb(r, g, b);
                if (colorProfile == COLOR_PROFILE_IPHONE) {
                    applyIphoneColor(r, g, b, mappedLum, cd);
                } else if (colorProfile == COLOR_PROFILE_MONOCHROME) {
                    // Leica Monochrom / Acros-inspired B&W:
                    // Orange-yellow filter luminance mix darkens blue skies & gives luminous skin
                    const float monoRaw = std::max(0.0f, 0.36f * r + 0.56f * g + 0.08f * b);
                    // Crisp silver-gelatin S-curve contrast with deep blacks
                    const float mono = std::max(0.0f, std::min(1.0f,
                            monoRaw * (0.94f + 0.14f * smoothstep(0.18f, 0.72f, monoRaw))
                            - 0.008f * (1.0f - smoothstep(0.0f, 0.12f, monoRaw))));
                    r = mono;
                    g = mono;
                    b = mono;
                } else if (colorProfile == COLOR_PROFILE_CLASSIC_CHROME) {
                    // Fujifilm Classic Chrome documentary look:
                    // - Muted earthy greens, cool cyan-leaning sky, rich rust/crimson reds
                    // - Slightly deeper shadows & subtle matte highlight ceiling
                    if (mappedLum > 0.015f && mappedLum < 0.92f) {
                        const float maxC = std::max(r, std::max(g, b));
                        const float minC = std::min(r, std::min(g, b));
                        const float sat = (maxC > 1e-4f) ? ((maxC - minC) / maxC) : 0.0f;
                        if (sat > 0.05f) {
                            if (b > r && b > g) {
                                // Cool teal-cyan documentary sky
                                const float blueDom = std::min(1.0f, (b - std::max(r, g)) / std::max(1e-4f, b));
                                const float skyMask = smoothstep(0.08f, 0.40f, mappedLum) * blueDom;
                                r *= (1.0f - 0.07f * skyMask);
                                g *= (1.0f + 0.02f * skyMask);
                                b *= (1.0f - 0.02f * skyMask);
                            } else if (g > r && g > b) {
                                // Muted earthy sage-olive foliage
                                const float greenDom = std::min(1.0f, (g - std::max(r, b)) / std::max(1e-4f, g));
                                const float folMask = smoothstep(0.03f, 0.30f, mappedLum) * greenDom;
                                const float desatG = 0.24f * folMask;
                                r = r + desatG * (mappedLum - r);
                                g = g + desatG * (mappedLum - g);
                                b = b + desatG * (mappedLum - b);
                            } else if (r > g && r > b) {
                                // Deep editorial crimson / rust reds
                                const float redDom = std::min(1.0f, (r - g) / std::max(1e-4f, r));
                                const float redMask = smoothstep(0.16f, 0.55f, redDom)
                                                    * (1.0f - smoothstep(0.65f, 0.88f, mappedLum));
                                r *= (1.0f + 0.055f * redMask);
                                g *= (1.0f - 0.025f * redMask);
                                b *= (1.0f - 0.020f * redMask);
                            }
                        }
                        // Global Classic Chrome restrained saturation (~0.88x) + subtle shadow density
                        const float curLum = std::max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                        const float ccSat = 0.88f;
                        r = std::max(0.0f, curLum + (r - curLum) * ccSat);
                        g = std::max(0.0f, curLum + (g - curLum) * ccSat);
                        b = std::max(0.0f, curLum + (b - curLum) * ccSat);
                    }
                    // Subtle matte shadow punch + soft highlight roll-off
                    const float shPunch = 1.0f - 0.06f * (1.0f - smoothstep(0.02f, 0.16f, mappedLum));
                    r *= shPunch;
                    g *= shPunch;
                    b *= shPunch;
                } else if (colorProfile == COLOR_PROFILE_RICH_WARM) {
                    // Kodak Portra / Golden-Hour look:
                    // - Creamy warm golden midtones & highlights, flattering natural skin
                    // - Organic soft vibrance, gentle warm shadows
                    const float warmMask = smoothstep(0.04f, 0.55f, mappedLum);
                    r *= (1.0f + 0.045f * warmMask);
                    g *= (1.0f + 0.012f * warmMask);
                    b *= (1.0f - 0.045f * warmMask);
                    if (cd > 0.0f && mappedLum > 0.015f && mappedLum < 0.90f) {
                        const float maxC = std::max(r, std::max(g, b));
                        const float minC = std::min(r, std::min(g, b));
                        const float sat = (maxC > 1e-4f) ? ((maxC - minC) / maxC) : 0.0f;
                        const float midMask = smoothstep(0.02f, 0.16f, mappedLum)
                                            * (1.0f - smoothstep(0.62f, 0.88f, mappedLum));
                        const float vib = (cd * 0.82f) * midMask * (1.0f - 0.50f * sat);
                        const float curLum = std::max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                        r = std::max(0.0f, curLum + (r - curLum) * (1.0f + vib));
                        g = std::max(0.0f, curLum + (g - curLum) * (1.0f + vib));
                        b = std::max(0.0f, curLum + (b - curLum) * (1.0f + vib));
                    }
                } else if (colorProfile == COLOR_PROFILE_ZEISS) {
                    // ZEISS Natural HDR: keep authentic ZEISS color science while lifting darks/midtones
                    // gently and naturally so shadows aren't crushed dark and highlights roll off smoothly.
                    const float midOpen = smoothstep(0.02f, 0.28f, mappedLum)
                                        * (1.0f - smoothstep(0.58f, 0.88f, mappedLum));
                    const float deepAnchor = 1.0f - smoothstep(0.003f, 0.045f, mappedLum);
                    mappedLum = std::max(0.0f, std::min(1.0f,
                            mappedLum * (1.0f + 0.08f * midOpen - 0.05f * deepAnchor)));
                } else if (colorProfile == COLOR_PROFILE_A6000_VIVID) {
                    // Sony A6000 Vivid (Natural Pop) — calibrated to Sony A6000 daylight reference samples:
                    // - Deep cobalt-cerulean skies & blue accents with polarizer-like density (non-cyan)
                    // - Rich emerald grass while preserving warm sunlit yellow-green spring foliage separation
                    // - Vivid, delicate sakura pink / plum purple / crimson & rust tones with skin protection
                    // - Crisp, cool-clean D65 neutral whites & concrete greys + subtractive depth (non-neon)
                    if (mappedLum > 0.012f && mappedLum < 0.92f) {
                        const float maxC = std::max(r, std::max(g, b));
                        const float minC = std::min(r, std::min(g, b));
                        const float sat = (maxC > 1e-4f) ? ((maxC - minC) / maxC) : 0.0f;

                        // 1. Hue-selective Sony A6000 Vivid color sculpt
                        if (sat > 0.05f) {
                            if (b > r && b > g) {
                                // Deep cobalt sky & blue trim (CPL-like luminance density, zero cyan drift)
                                const float blueDom = std::min(1.0f, (b - std::max(r, g)) / std::max(1e-4f, b));
                                const float skyMask = smoothstep(0.06f, 0.34f, mappedLum) * blueDom;
                                const float skyDensity = 1.0f - 0.082f * skyMask;
                                r *= skyDensity * (1.0f - 0.025f * skyMask);
                                g *= skyDensity;
                                b *= (skyDensity + 0.072f * skyMask);
                            } else if (g > r && g > b) {
                                // Lush emerald grass & crisp sunlit yellow-green canopy separation
                                const float greenDom = std::min(1.0f, (g - std::max(r, b)) / std::max(1e-4f, g));
                                const float folMask = smoothstep(0.025f, 0.24f, mappedLum) * greenDom;
                                const float yellowWarmth = std::min(1.0f, r / std::max(1e-4f, g));
                                // Keep sunlit yellow-green leaves warm; deepen pure shaded grass toward emerald
                                const float rShift = (yellowWarmth > 0.78f) ? 0.015f : -0.042f;
                                r = std::max(0.0f, r * (1.0f + rShift * folMask));
                                g *= (1.0f + 0.052f * folMask);
                                b *= (1.0f - 0.014f * folMask);
                            } else if (r > g) {
                                if (b >= g * 0.88f) {
                                    // Sakura pink, rhododendron, & plum-purple organic tones
                                    const float magDom = std::min(1.0f, (std::min(r, b) - g) / std::max(1e-4f, maxC));
                                    const float pinkMask = smoothstep(0.04f, 0.35f, magDom + 0.25f * sat)
                                                         * (1.0f - smoothstep(0.68f, 0.90f, mappedLum));
                                    r *= (1.0f + 0.060f * pinkMask);
                                    g *= (1.0f - 0.022f * pinkMask);
                                    b *= (1.0f + 0.052f * pinkMask);
                                } else {
                                    // Deep crimson / rust / terracotta (guards mid-saturation skin tones)
                                    const float redDom = std::min(1.0f, (r - g) / std::max(1e-4f, r));
                                    const float redMask = smoothstep(0.18f, 0.52f, redDom)
                                                        * (1.0f - smoothstep(0.66f, 0.89f, mappedLum));
                                    r *= (1.0f + 0.058f * redMask);
                                    g *= (1.0f - 0.018f * redMask);
                                    b *= (1.0f - 0.012f * redMask);
                                }
                            }
                        }

                        // 2. Subtractive midtone vibrance (rich, natural APS-C pop without neon clipping)
                        const float midMask = smoothstep(0.018f, 0.14f, mappedLum)
                                            * (1.0f - smoothstep(0.64f, 0.90f, mappedLum));
                        const float baseCd = std::max(cd, 0.16f);
                        const float vib = (baseCd * 1.38f) * midMask * (1.0f - 0.48f * sat);
                        const float satScale = 1.0f + vib;
                        const float curLum = std::max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                        // Gentle optical density on saturated colors (prevents phone-like neon glow)
                        const float density = 1.0f - 0.028f * sat * midMask;
                        r = std::max(0.0f, (curLum + (r - curLum) * satScale) * density);
                        g = std::max(0.0f, (curLum + (g - curLum) * satScale) * density);
                        b = std::max(0.0f, (curLum + (b - curLum) * satScale) * density);

                        // 3. Crisp cool-clean D65 neutral whites & concrete greys
                        if (sat < 0.16f && mappedLum > 0.25f) {
                            const float neutMask = (1.0f - smoothstep(0.05f, 0.16f, sat))
                                                 * smoothstep(0.25f, 0.62f, mappedLum);
                            const float curLumN = std::max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                            const float pull = 0.36f * neutMask;
                            r = (r + pull * (curLumN - r)) * (1.0f - 0.004f * neutMask);
                            g = g + pull * (curLumN - g);
                            b = (b + pull * (curLumN - b)) * (1.0f + 0.008f * neutMask);
                        }
                    }
                } else if (colorProfile != COLOR_PROFILE_ZEISS && cd > 0.0f && mappedLum > 0.015f && mappedLum < 0.90f) {
                    // Default: Sony A6000 (BIONZ X Standard) Color Science:
                    // - Clean cobalt sky blues with subtle polarizer-like luminance density
                    // - Natural deep emerald-pine foliage greens (removes muddy yellow-olive cast)
                    // - Rich terracotta/reds with skin-tone protection
                    // - Subtractive midtone depth without neon clipping
                    const float maxC = std::max(r, std::max(g, b));
                    const float minC = std::min(r, std::min(g, b));
                    const float sat = (maxC > 1e-4f) ? ((maxC - minC) / maxC) : 0.0f;

                    // 1. Hue-selective Sony A6000 color refinement
                    if (sat > 0.06f) {
                        // Sky blue & cyan depth (b dominant)
                        if (b > r && b > g) {
                            const float blueDom = std::min(1.0f, (b - std::max(r, g)) / std::max(1e-4f, b));
                            const float skyMask = smoothstep(0.08f, 0.35f, mappedLum) * blueDom;
                            const float skyDensity = 1.0f - 0.055f * skyMask;
                            r *= skyDensity;
                            g *= skyDensity;
                            b *= (skyDensity + 0.045f * skyMask);
                        }
                        // Foliage green refinement (g dominant): deeper, warmer emerald (no cool-dusty cast)
                        else if (g > r && g > b) {
                            const float greenDom = std::min(1.0f, (g - std::max(r, b)) / std::max(1e-4f, g));
                            const float folMask = smoothstep(0.03f, 0.25f, mappedLum) * greenDom;
                            r = std::max(0.0f, r * (1.0f - 0.035f * folMask));
                            g *= (1.0f + 0.045f * folMask);
                            b *= (1.0f - 0.030f * folMask);
                        }
                        // Deep terracotta / red richness (r dominant, gently guarding mid-saturation skin tones)
                        else if (r > g && r > b) {
                            const float redDom = std::min(1.0f, (r - g) / std::max(1e-4f, r));
                            const float redMask = smoothstep(0.18f, 0.55f, redDom)
                                                * (1.0f - smoothstep(0.65f, 0.88f, mappedLum));
                            r *= (1.0f + 0.040f * redMask);
                            g *= (1.0f - 0.015f * redMask);
                        }
                    }

                    // 2. Subtractive midtone vibrance (rich Sony Standard look, protects highlights & skin)
                    const float midMask = smoothstep(0.02f, 0.14f, mappedLum)
                                        * (1.0f - smoothstep(0.62f, 0.88f, mappedLum));
                    const float vib = cd * midMask * (1.0f - 0.55f * sat);
                    const float satScale = 1.0f + vib;
                    const float curLum = std::max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                    r = std::max(0.0f, curLum + (r - curLum) * satScale);
                    g = std::max(0.0f, curLum + (g - curLum) * satScale);
                    b = std::max(0.0f, curLum + (b - curLum) * satScale);
                    // 3. Clean neutral whites & greys, with a whisper of warmth on concrete/roofs
                    //    (keeps daylight neutrals organic instead of cool washed-out blue-grey)
                    if (sat < 0.14f && mappedLum > 0.30f) {
                        const float neutMask = (1.0f - smoothstep(0.05f, 0.14f, sat))
                                             * smoothstep(0.30f, 0.65f, mappedLum);
                        const float curLumN = std::max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                        const float pull = 0.24f * neutMask;
                        r = r + pull * (curLumN - r);
                        g = g + pull * (curLumN - g);
                        b = b + pull * (curLumN - b);
                        // Subtle subtractive warmth: lift R slightly, trim B (no global yellow cast)
                        r *= (1.0f + 0.010f * neutMask);
                        b *= (1.0f - 0.014f * neutMask);
                    }
                }

                // Near-white magenta/purple cleanup (Bayer green-clip fringe on white plastic).
                // If a bright pixel has both R and B above G, pull it toward its luminance. Genuine
                // warm highlights (B<G) or cyan (R<G) are untouched. Runs after the film profile so
                // it also neutralises any pink boost re-introduced by A6000 Vivid.
                // For iPhone profile, only trigger on true near-white highlights (>0.80 linear) so
                // vibrant pink/rose petals and rosy cheeks stay rich and clean.
                if (colorProfile != COLOR_PROFILE_MONOCHROME) {
                    const float maxC = std::max(r, std::max(g, b));
                    const float rbMin = std::min(r, b);
                    const float magEx = rbMin - g;
                    const float magFloor = (colorProfile == COLOR_PROFILE_IPHONE) ? 0.78f : 0.40f;
                    const float magCeil = (colorProfile == COLOR_PROFILE_IPHONE) ? 0.96f : 0.80f;
                    if (maxC > magFloor && magEx > 0.0f) {
                        const float brightMask = smoothstep(magFloor, magCeil, maxC);
                        const float magMask = smoothstep(0.0f, 0.06f, magEx);
                        const float desat = 0.92f * brightMask * magMask;
                        const float y = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                        r = r + desat * (y - r);
                        g = g + desat * (y - g);
                        b = b + desat * (y - b);
                    }
                }

                // AgX-style soft highlight desaturation near white -> natural lens highlight roll-off.
                // Gentle onset & lower ceiling keep bright white metal roofs / clouds gradated
                // (they fade toward white gradually) instead of snapping to a flat white patch.
                if (colorProfile != COLOR_PROFILE_MONOCHROME) {
                    const float maxC = std::max(r, std::max(g, b));
                    if (maxC > 0.84f) {
                        const float t = std::min(1.0f, (maxC - 0.84f) / 0.55f);
                        const float desat = t * t * 0.40f;
                        r = r + desat * (mappedLum - r);
                        g = g + desat * (mappedLum - g);
                        b = b + desat * (mappedLum - b);
                    }
                }

                if (iphoneGamut) {
                    iphonePost[idx + 0] = r;
                    iphonePost[idx + 1] = g;
                    iphonePost[idx + 2] = b;
                    continue;
                }
                const uint8_t R = linearToSrgb8(r);
                const uint8_t G = linearToSrgb8(g);
                const uint8_t B = linearToSrgb8(b);
                outArgb8888[i] = (0xFFu << 24) | (static_cast<uint32_t>(R) << 16)
                               | (static_cast<uint32_t>(G) << 8) | static_cast<uint32_t>(B);
            }
        }
    });

    if (iphoneGamut) {
        // Gain map at half res: per-pixel gamut gain, opened (min then max, 9 px) so thin dark wires
        // take the gain of the sky around them (no bright rim along cables), then smoothed.
        std::vector<float> gainHalf(static_cast<size_t>(wc) * hc, 1.0f);
        parallelFor(0, hc, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                for (int x = 0; x < wc; ++x) {
                    float mx = 0.0f;
                    for (int c = 0; c < 3; ++c) {
                        float acc = 0.0f;
                        for (int dy = 0; dy < 2; ++dy) {
                            for (int dx = 0; dx < 2; ++dx) {
                                acc += iphonePost[(static_cast<size_t>(std::min(H - 1, 2 * y + dy)) * W
                                        + std::min(W - 1, 2 * x + dx)) * 3 + c];
                            }
                        }
                        mx = std::max(mx, 0.25f * acc);
                    }
                    gainHalf[static_cast<size_t>(y) * wc + x] = iphoneGamutGain(mx);
                }
            }
        });
        minMaxFilter(gainHalf, wc, hc, 4, false, numThreads);
        minMaxFilter(gainHalf, wc, hc, 4, true, numThreads);
        gaussianBlurFloat(gainHalf, wc, hc, 3.0f, numThreads);
        parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                const float fy = (static_cast<float>(y) + 0.5f) * 0.5f - 0.5f;
                for (int x = 0; x < W; ++x) {
                    const size_t i = static_cast<size_t>(y) * W + x;
                    const float gk = sampleBilinearFloat(gainHalf, wc, hc, (static_cast<float>(x) + 0.5f) * 0.5f - 0.5f, fy);
                    const uint8_t R = linearToSrgb8(iphonePost[i * 3 + 0] * gk);
                    const uint8_t G = linearToSrgb8(iphonePost[i * 3 + 1] * gk);
                    const uint8_t B = linearToSrgb8(iphonePost[i * 3 + 2] * gk);
                    outArgb8888[i] = (0xFFu << 24) | (static_cast<uint32_t>(R) << 16)
                                   | (static_cast<uint32_t>(G) << 8) | static_cast<uint32_t>(B);
                }
            }
        });
    }
}

} // namespace ultraraw
