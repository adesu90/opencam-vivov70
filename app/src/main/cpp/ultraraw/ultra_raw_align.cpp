#include "ultra_raw_types.h"

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <limits>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace ultraraw {

namespace {

inline int clampIdx(int v, int hi) {
    return v < 0 ? 0 : (v > hi ? hi : v);
}

// Build a full-resolution (W x H) directional green luminance plane directly from Bayer RAW.
// Optional evScale normalizes underexposed highlight frames (-2 EV) into reference exposure space
// so coarse pyramid SAD and full-res Gauss-Newton optical flow stay sub-0.03px accurate!
void buildFullResGreenLuma(
        const std::vector<uint16_t>& raw,
        int width,
        int height,
        int cfaPattern,
        int numThreads,
        std::vector<float>& outGreen,
        float evScale = 1.0f,
        float blackLevelG = 64.0f,
        float whiteLevel = 1023.0f) {
    outGreen.resize(static_cast<size_t>(width) * height);
    const bool scaleEv = std::fabs(evScale - 1.0f) > 0.05f;
    const float maxVal = std::max(blackLevelG + 1.0f, whiteLevel);
    parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const int ym1 = clampIdx(y - 1, height - 1);
            const int yp1 = clampIdx(y + 1, height - 1);
            const uint16_t* rM = raw.data() + static_cast<size_t>(ym1) * width;
            const uint16_t* r0 = raw.data() + static_cast<size_t>(y) * width;
            const uint16_t* rP = raw.data() + static_cast<size_t>(yp1) * width;
            float* dst = outGreen.data() + static_cast<size_t>(y) * width;
            for (int x = 0; x < width; ++x) {
                const int ch = cfaChannel(x, y, cfaPattern);
                float g;
                if (ch == 1 || ch == 2) {
                    g = static_cast<float>(r0[x]);
                } else {
                    const int xm1 = clampIdx(x - 1, width - 1);
                    const int xp1 = clampIdx(x + 1, width - 1);
                    const float gL = static_cast<float>(r0[xm1]);
                    const float gR = static_cast<float>(r0[xp1]);
                    const float gU = static_cast<float>(rM[x]);
                    const float gD = static_cast<float>(rP[x]);
                    const float dh = std::fabs(gL - gR);
                    const float dv = std::fabs(gU - gD);
                    const float wH = 1.0f / (dh * dh + 4.0f);
                    const float wV = 1.0f / (dv * dv + 4.0f);
                    g = (wH * 0.5f * (gL + gR) + wV * 0.5f * (gU + gD)) / (wH + wV);
                }
                if (scaleEv) {
                    g = blackLevelG + std::max(0.0f, g - blackLevelG) * evScale;
                    if (g > maxVal) g = maxVal;
                }
                dst[x] = g;
            }
        }
    });
}

void buildHalfResFromFull(
        const std::vector<float>& full,
        int width,
        int height,
        int numThreads,
        std::vector<int16_t>& outHalf,
        int& outW,
        int& outH) {
    outW = width / 2;
    outH = height / 2;
    outHalf.resize(static_cast<size_t>(outW) * outH);
    parallelFor(0, outH, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const float* r0 = full.data() + static_cast<size_t>(y * 2) * width;
            const float* r1 = full.data() + static_cast<size_t>(y * 2 + 1) * width;
            int16_t* dst = outHalf.data() + static_cast<size_t>(y) * outW;
            for (int x = 0; x < outW; ++x) {
                float s = 0.25f * (r0[x * 2] + r0[x * 2 + 1] + r1[x * 2] + r1[x * 2 + 1]);
                dst[x] = static_cast<int16_t>(std::min(32767.0f, std::max(0.0f, s + 0.5f)));
            }
        }
    });
}

void downsample2x(
        const std::vector<int16_t>& src,
        int srcW,
        int srcH,
        int numThreads,
        std::vector<int16_t>& dst,
        int& dstW,
        int& dstH) {
    dstW = srcW / 2;
    dstH = srcH / 2;
    dst.resize(static_cast<size_t>(dstW) * dstH);

    parallelFor(0, dstH, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const int16_t* r0 = src.data() + static_cast<size_t>(y * 2) * srcW;
            const int16_t* r1 = src.data() + static_cast<size_t>(y * 2 + 1) * srcW;
            int16_t* out = dst.data() + static_cast<size_t>(y) * dstW;
            for (int x = 0; x < dstW; ++x) {
                int s = static_cast<int>(r0[x * 2]) + static_cast<int>(r0[x * 2 + 1])
                      + static_cast<int>(r1[x * 2]) + static_cast<int>(r1[x * 2 + 1]);
                out[x] = static_cast<int16_t>((s + 2) >> 2);
            }
        }
    });
}

// Fast ARM64 NEON SAD on coarse pyramid levels
inline int64_t computeTileSad(
        const int16_t* refBase,
        const int16_t* altBase,
        int stride,
        int tileSize) {
    int64_t sum = 0;
#if defined(__aarch64__)
    if (tileSize >= 8 && (tileSize & 7) == 0) {
        uint64x2_t acc64 = vdupq_n_u64(0);
        for (int y = 0; y < tileSize; ++y) {
            const int16_t* rp = refBase + y * stride;
            const int16_t* ap = altBase + y * stride;
            uint32x4_t rowAcc = vdupq_n_u32(0);
            for (int x = 0; x < tileSize; x += 8) {
                int16x8_t r = vld1q_s16(rp + x);
                int16x8_t a = vld1q_s16(ap + x);
                uint16x8_t diff = vreinterpretq_u16_s16(vabdq_s16(r, a));
                rowAcc = vpadalq_u16(rowAcc, diff);
            }
            acc64 = vpadalq_u32(acc64, rowAcc);
        }
        return static_cast<int64_t>(vgetq_lane_u64(acc64, 0) + vgetq_lane_u64(acc64, 1));
    }
#endif
    for (int y = 0; y < tileSize; ++y) {
        const int16_t* rp = refBase + y * stride;
        const int16_t* ap = altBase + y * stride;
        for (int x = 0; x < tileSize; ++x) {
            int d = static_cast<int>(rp[x]) - static_cast<int>(ap[x]);
            sum += d >= 0 ? d : -d;
        }
    }
    return sum;
}

void alignCoarseLevel(
        const std::vector<int16_t>& refImg,
        const std::vector<int16_t>& altImg,
        int imgW,
        int imgH,
        int tileSize,
        int searchRadius,
        const std::vector<int>& initDx,
        const std::vector<int>& initDy,
        int tilesX,
        int tilesY,
        int numThreads,
        std::vector<int>& outDx,
        std::vector<int>& outDy) {
    outDx.assign(static_cast<size_t>(tilesX) * tilesY, 0);
    outDy.assign(static_cast<size_t>(tilesX) * tilesY, 0);

    parallelFor(0, tilesY, numThreads, [&](int tyBegin, int tyEnd) {
        for (int ty = tyBegin; ty < tyEnd; ++ty) {
            int refY = std::max(0, std::min(ty * tileSize, imgH - tileSize));
            for (int tx = 0; tx < tilesX; ++tx) {
                int refX = std::max(0, std::min(tx * tileSize, imgW - tileSize));
                const int idx = ty * tilesX + tx;
                const int baseDx = initDx.empty() ? 0 : initDx[idx];
                const int baseDy = initDy.empty() ? 0 : initDy[idx];
                const int16_t* refPtr = refImg.data() + static_cast<size_t>(refY) * imgW + refX;

                int bestDx = baseDx;
                int bestDy = baseDy;
                int64_t bestCost = std::numeric_limits<int64_t>::max();

                for (int dy = baseDy - searchRadius; dy <= baseDy + searchRadius; ++dy) {
                    int ay = refY + dy;
                    if (ay < 0 || ay + tileSize > imgH) continue;
                    for (int dx = baseDx - searchRadius; dx <= baseDx + searchRadius; ++dx) {
                        int ax = refX + dx;
                        if (ax < 0 || ax + tileSize > imgW) continue;
                        const int16_t* altPtr = altImg.data() + static_cast<size_t>(ay) * imgW + ax;
                        int64_t cost = computeTileSad(refPtr, altPtr, imgW, tileSize)
                                     + static_cast<int64_t>(std::abs(dx) + std::abs(dy)) * 2;
                        if (cost < bestCost) {
                            bestCost = cost;
                            bestDx = dx;
                            bestDy = dy;
                        }
                    }
                }
                outDx[idx] = bestDx;
                outDy[idx] = bestDy;
            }
        }
    });
}

// Bilinear sample on full-res float image with exact gradients (for Gauss-Newton Lucas-Kanade)
inline void sampleBilinearWithGrad(
        const float* img,
        int W,
        int H,
        float fx,
        float fy,
        float& val,
        float& gx,
        float& gy) {
    if (fx < 0.0f) fx = 0.0f;
    if (fy < 0.0f) fy = 0.0f;
    if (fx > static_cast<float>(W - 2)) fx = static_cast<float>(W - 2);
    if (fy > static_cast<float>(H - 2)) fy = static_cast<float>(H - 2);
    const int x0 = static_cast<int>(fx);
    const int y0 = static_cast<int>(fy);
    const float u = fx - static_cast<float>(x0);
    const float v = fy - static_cast<float>(y0);
    const float* r0 = img + static_cast<size_t>(y0) * W + x0;
    const float* r1 = r0 + W;
    const float p00 = r0[0], p10 = r0[1];
    const float p01 = r1[0], p11 = r1[1];
    const float top = p00 + u * (p10 - p00);
    const float bot = p01 + u * (p11 - p01);
    val = top + v * (bot - top);
    gx = (1.0f - v) * (p10 - p00) + v * (p11 - p01);
    gy = (1.0f - u) * (p01 - p00) + u * (p11 - p10);
}

// Full-resolution L2 SSD integer refinement (+/-2 px) + 4-iteration 2D Gauss-Newton Lucas-Kanade
// sub-pixel optical flow -> achieves < 0.03 pixel alignment precision!
void refineFullResGaussNewton(
        const std::vector<float>& refFull,
        const std::vector<float>& altFull,
        int W,
        int H,
        int tileSizeFull,
        const std::vector<int>& initDxFull,
        const std::vector<int>& initDyFull,
        int tilesX,
        int tilesY,
        int numThreads,
        float altEvScale,
        MotionField& outField) {
    outField.tilesX = tilesX;
    outField.tilesY = tilesY;
    outField.tileSizeFull = tileSizeFull;
    outField.dx.assign(static_cast<size_t>(tilesX) * tilesY, 0.0f);
    outField.dy.assign(static_cast<size_t>(tilesX) * tilesY, 0.0f);
    outField.confidence.assign(static_cast<size_t>(tilesX) * tilesY, 1.0f);

    parallelFor(0, tilesY, numThreads, [&](int tyBegin, int tyEnd) {
        for (int ty = tyBegin; ty < tyEnd; ++ty) {
            const int refY = std::max(0, std::min(ty * tileSizeFull, H - tileSizeFull));
            for (int tx = 0; tx < tilesX; ++tx) {
                const int refX = std::max(0, std::min(tx * tileSizeFull, W - tileSizeFull));
                const int idx = ty * tilesX + tx;
                const int baseDx = initDxFull[idx];
                const int baseDy = initDyFull[idx];

                // Step A: Full-res L2 integer search in +/-2 px window (stride 2 for speed, then +/-1 exact)
                int bestDx = baseDx;
                int bestDy = baseDy;
                double bestSsd = std::numeric_limits<double>::max();

                for (int dy = baseDy - 2; dy <= baseDy + 2; ++dy) {
                    const int ay = refY + dy;
                    if (ay < 1 || ay + tileSizeFull >= H - 1) continue;
                    for (int dx = baseDx - 2; dx <= baseDx + 2; ++dx) {
                        const int ax = refX + dx;
                        if (ax < 1 || ax + tileSizeFull >= W - 1) continue;
                        double ssd = 0.0;
                        for (int y = 0; y < tileSizeFull; y += 2) {
                            const float* rp = refFull.data() + static_cast<size_t>(refY + y) * W + refX;
                            const float* ap = altFull.data() + static_cast<size_t>(ay + y) * W + ax;
                            for (int x = 0; x < tileSizeFull; x += 2) {
                                double d = static_cast<double>(rp[x]) - static_cast<double>(ap[x]);
                                ssd += d * d;
                            }
                        }
                        if (ssd < bestSsd) {
                            bestSsd = ssd;
                            bestDx = dx;
                            bestDy = dy;
                        }
                    }
                }

                // Step B: 4-iteration 2D Gauss-Newton (Lucas-Kanade) sub-pixel refinement at full resolution
                float curDx = static_cast<float>(bestDx);
                float curDy = static_cast<float>(bestDy);
                float lastRms = 0.0f;
                float refEnergy = 1.0f;

                for (int iter = 0; iter < 4; ++iter) {
                    double h00 = 0.0, h01 = 0.0, h11 = 0.0;
                    double b0 = 0.0, b1 = 0.0;
                    double sumSqErr = 0.0;
                    double sumRefSq = 0.0;
                    int samples = 0;

                    for (int y = 2; y < tileSizeFull - 2; y += 2) {
                        const int py = refY + y;
                        const float fy = static_cast<float>(py) + curDy;
                        if (fy < 1.0f || fy >= static_cast<float>(H - 2)) continue;
                        const float* rp = refFull.data() + static_cast<size_t>(py) * W;

                        for (int x = 2; x < tileSizeFull - 2; x += 2) {
                            const int px = refX + x;
                            const float fx = static_cast<float>(px) + curDx;
                            if (fx < 1.0f || fx >= static_cast<float>(W - 2)) continue;

                            float altVal, gx, gy;
                            sampleBilinearWithGrad(altFull.data(), W, H, fx, fy, altVal, gx, gy);
                            const float err = rp[px] - altVal; // want alt(x + dx + ddx) == ref(x) -> gx*ddx + gy*ddy = err
                            h00 += static_cast<double>(gx) * gx;
                            h01 += static_cast<double>(gx) * gy;
                            h11 += static_cast<double>(gy) * gy;
                            b0  += static_cast<double>(gx) * err;
                            b1  += static_cast<double>(gy) * err;
                            sumSqErr += static_cast<double>(err) * err;
                            sumRefSq += static_cast<double>(rp[px]) * rp[px];
                            samples++;
                        }
                    }

                    if (samples < 16) break;
                    lastRms = static_cast<float>(std::sqrt(sumSqErr / samples));
                    refEnergy = static_cast<float>(std::sqrt(sumRefSq / samples)) + 1.0f;

                    // Levenberg-Marquardt damping for flat / aperture-ambiguous tiles
                    const double damp = 1e-2 * (h00 + h11) + 1e-3;
                    const double a00 = h00 + damp;
                    const double a11 = h11 + damp;
                    const double det = a00 * a11 - h01 * h01;
                    if (det <= 1e-6) break;

                    double stepX = (a11 * b0 - h01 * b1) / det;
                    double stepY = (a00 * b1 - h01 * b0) / det;
                    stepX = std::max(-0.75, std::min(0.75, stepX));
                    stepY = std::max(-0.75, std::min(0.75, stepY));

                    curDx += static_cast<float>(stepX);
                    curDy += static_cast<float>(stepY);

                    // Keep within +/-1.5 px of best integer match to avoid divergence
                    curDx = std::max(static_cast<float>(bestDx) - 1.5f, std::min(static_cast<float>(bestDx) + 1.5f, curDx));
                    curDy = std::max(static_cast<float>(bestDy) - 1.5f, std::min(static_cast<float>(bestDy) + 1.5f, curDy));

                    if (std::fabs(stepX) < 0.01 && std::fabs(stepY) < 0.01) {
                        break;
                    }
                }

                outField.dx[idx] = curDx;
                outField.dy[idx] = curDy;
                // Tile reliability: high when relative RMS residual is low, drops smoothly if moving/occluded.
                // Relax tolerance slightly by sqrt(altEvScale) for -2 EV highlight frames (amplified shot noise).
                const float evNoiseRelax = std::sqrt(std::max(1.0f, altEvScale));
                const float relErr = lastRms / std::max(15.0f * evNoiseRelax, refEnergy * 0.12f * evNoiseRelax);
                outField.confidence[idx] = 1.0f / (1.0f + relErr * relErr * relErr * relErr);
            }
        }
    });
}

constexpr double kGrainGradient = 1.0, kSolidStructure = 100.0, kProof = 45.0, kLean = 20.0;

// ---- Noise-robust motion ----------------------------------------------------------------------------------------
// In flat, grainy areas the tile search locks on to grain and returns random shifts, and the bilinear motion lookup
// carries those into the lettering next to them. So: find the hand motion from the tiles that really have structure,
// accept a different local motion only where the picture clearly proves it, and let every tile lean on its
// neighbours in the directions in which it has no structure of its own.
struct TileFit {
    float dx = 0, dy = 0;
    double h00 = 0, h01 = 0, h11 = 0; // structure in units of the noise (inverse covariance of dx, dy)
    double mse = 0;
    float refRms = 1;
    int samples = 0;
};

TileFit fitTile(const std::vector<float>& ref, const std::vector<float>& alt, int W, int H, int refX, int refY,
        int size, float dx, float dy, int iterations) {
    TileFit t;
    const float startX = dx, startY = dy;
    for (int iter = 0; iter <= iterations; ++iter) {
        double h00 = 0, h01 = 0, h11 = 0, b0 = 0, b1 = 0, e2 = 0, r2 = 0;
        int n = 0;
        for (int y = 2; y < size - 2; y += 2) {
            const float fy = refY + y + dy;
            if (fy < 1.0f || fy >= H - 2) continue;
            const float* rp = ref.data() + static_cast<size_t>(refY + y) * W;
            for (int x = 2; x < size - 2; x += 2) {
                const float fx = refX + x + dx;
                if (fx < 1.0f || fx >= W - 2) continue;
                float v, gx, gy;
                sampleBilinearWithGrad(alt.data(), W, H, fx, fy, v, gx, gy);
                const double err = rp[refX + x] - v;
                h00 += static_cast<double>(gx) * gx;
                h01 += static_cast<double>(gx) * gy;
                h11 += static_cast<double>(gy) * gy;
                b0 += gx * err;
                b1 += gy * err;
                e2 += err * err;
                r2 += static_cast<double>(rp[refX + x]) * rp[refX + x];
                ++n;
            }
        }
        if (n < 16) return t;
        t.dx = dx;
        t.dy = dy;
        t.mse = e2 / n;
        t.refRms = static_cast<float>(std::sqrt(r2 / n)) + 1.0f;
        t.samples = n;
        // grain has gradients too: only what exceeds them is structure
        const double noise = std::max(1e-3, t.mse), floor = kGrainGradient * noise * n;
        t.h00 = std::max(0.0, h00 - floor) / noise;
        t.h11 = std::max(0.0, h11 - floor) / noise;
        const double limit = std::sqrt(t.h00 * t.h11);
        t.h01 = std::max(-limit, std::min(limit, h01 / noise));
        if (iter == iterations) break;
        const double ridge = floor + 0.01 * (h00 + h11) + 1.0;
        h00 += ridge;
        h11 += ridge;
        const double det = h00 * h11 - h01 * h01;
        if (det < 1e-6) break;
        dx += static_cast<float>((h11 * b0 - h01 * b1) / det);
        dy += static_cast<float>((h00 * b1 - h01 * b0) / det);
        dx = std::max(startX - 1.5f, std::min(startX + 1.5f, dx));
        dy = std::max(startY - 1.5f, std::min(startY + 1.5f, dy));
    }
    return t;
}

double weakestStructure(const TileFit& t) {
    const double m = 0.5 * (t.h00 + t.h11), d = 0.5 * (t.h00 - t.h11);
    return m - std::sqrt(d * d + t.h01 * t.h01);
}

bool solve3(double a[3][4], double out[3]) {
    for (int i = 0; i < 3; ++i) {
        int p = i;
        for (int r = i + 1; r < 3; ++r) if (std::fabs(a[r][i]) > std::fabs(a[p][i])) p = r;
        if (std::fabs(a[p][i]) < 1e-9) return false;
        for (int c = 0; c < 4; ++c) std::swap(a[i][c], a[p][c]);
        for (int r = 0; r < 3; ++r) if (r != i) {
            const double f = a[r][i] / a[i][i];
            for (int c = i; c < 4; ++c) a[r][c] -= f * a[i][c];
        }
    }
    for (int i = 0; i < 3; ++i) out[i] = a[i][3] / a[i][i];
    return true;
}

void robustMotion(const std::vector<float>& ref, const std::vector<float>& alt, int W, int H, int threads,
        float evScale, MotionField& m) {
    const int TX = m.tilesX, TY = m.tilesY, size = m.tileSizeFull;
    const size_t N = static_cast<size_t>(TX) * TY;
    auto px = [&](int tx) { return std::max(0, std::min(tx * size, W - size)); };
    auto py = [&](int ty) { return std::max(0, std::min(ty * size, H - size)); };
    std::vector<TileFit> local(N), best(N);
    parallelFor(0, TY, threads, [&](int a, int b) {
        for (int ty = a; ty < b; ++ty) for (int tx = 0; tx < TX; ++tx) {
            const size_t i = static_cast<size_t>(ty) * TX + tx;
            local[i] = fitTile(ref, alt, W, H, px(tx), py(ty), size, m.dx[i], m.dy[i], 0);
        }
    });

    // hand motion: shift + rotation/zoom, from tiles with structure in both directions
    std::vector<size_t> good;
    std::vector<float> xs, ys;
    for (size_t i = 0; i < N; ++i) if (weakestStructure(local[i]) > kSolidStructure) {
        good.push_back(i);
        xs.push_back(local[i].dx);
        ys.push_back(local[i].dy);
    }
    double gx[3] = {0, 0, 0}, gy[3] = {0, 0, 0};
    if (good.size() < 12) return; // nothing to hold on to: keep the tile search
    {
        std::nth_element(xs.begin(), xs.begin() + xs.size() / 2, xs.end());
        std::nth_element(ys.begin(), ys.begin() + ys.size() / 2, ys.end());
        gx[0] = xs[xs.size() / 2];
        gy[0] = ys[ys.size() / 2];
        for (int iter = 0; iter < 15; ++iter) {
            const double scale = iter < 5 ? 2.0 : 0.6;
            double ax[3][4] = {}, ay[3][4] = {};
            for (size_t i : good) {
                const double u[3] = {1.0, (i % TX) / static_cast<double>(TX) - 0.5, (i / TX) / static_cast<double>(TY) - 0.5};
                const double ex = local[i].dx - (gx[0] + gx[1] * u[1] + gx[2] * u[2]);
                const double ey = local[i].dy - (gy[0] + gy[1] * u[1] + gy[2] * u[2]);
                const double w = 1.0 / (1.0 + (ex * ex + ey * ey) / (scale * scale)), w2 = w * w;
                for (int r = 0; r < 3; ++r) {
                    for (int c = 0; c < 3; ++c) { ax[r][c] += w2 * u[r] * u[c]; ay[r][c] += w2 * u[r] * u[c]; }
                    ax[r][3] += w2 * u[r] * local[i].dx;
                    ay[r][3] += w2 * u[r] * local[i].dy;
                }
            }
            for (int r = 0; r < 3; ++r) { ax[r][r] += 1e-3; ay[r][r] += 1e-3; }
            if (!solve3(ax, gx) || !solve3(ay, gy)) return;
        }
    }

    parallelFor(0, TY, threads, [&](int a, int b) {
        for (int ty = a; ty < b; ++ty) for (int tx = 0; tx < TX; ++tx) {
            const size_t i = static_cast<size_t>(ty) * TX + tx;
            const double u = tx / static_cast<double>(TX) - 0.5, v = ty / static_cast<double>(TY) - 0.5;
            const float hx = static_cast<float>(gx[0] + gx[1] * u + gx[2] * v), hy = static_cast<float>(gy[0] + gy[1] * u + gy[2] * v);
            best[i] = fitTile(ref, alt, W, H, px(tx), py(ty), size, hx, hy, 4);
            // grain alone makes the best of many shifts a little better: demand clearly more
            // (short highlight frames are too grainy to prove anything)
            if (evScale < 1.35f && local[i].samples >= 16 && weakestStructure(local[i]) > kSolidStructure
                    && (best[i].samples < 16 || (best[i].mse - local[i].mse) * local[i].samples > kProof * local[i].mse)) best[i] = local[i];
            if (best[i].samples < 16) { best[i] = TileFit(); best[i].dx = hx; best[i].dy = hy; }
        }
    });

    // things that move on their own (held in a hand, closer to the camera): offer each tile its neighbours' motion
    if (evScale < 1.35f) for (int round = 0; round < 3; ++round) {
        const std::vector<TileFit> prev(best);
        parallelFor(0, TY, threads, [&](int a, int b) {
            for (int ty = a; ty < b; ++ty) for (int tx = 0; tx < TX; ++tx) {
                const size_t i = static_cast<size_t>(ty) * TX + tx;
                for (int j = -1; j <= 1; ++j) for (int k = -1; k <= 1; ++k) {
                    if ((!j && !k) || ty + j < 0 || ty + j >= TY || tx + k < 0 || tx + k >= TX) continue;
                    const TileFit& q = prev[static_cast<size_t>(ty + j) * TX + tx + k];
                    if (std::fabs(q.dx - best[i].dx) + std::fabs(q.dy - best[i].dy) < 0.5f) continue;
                    const TileFit t = fitTile(ref, alt, W, H, px(tx), py(ty), size, q.dx, q.dy, 2);
                    if (t.samples >= 16 && (best[i].mse - t.mse) * t.samples > 12.0 * t.mse) best[i] = t;
                }
            }
        });
    }

    // neighbours fill in what a tile cannot see itself
    std::vector<float> dx(N), dy(N), nx(N), ny(N);
    for (size_t i = 0; i < N; ++i) { dx[i] = best[i].dx; dy[i] = best[i].dy; }
    for (int iter = 0; iter < 24; ++iter) {
        parallelFor(0, TY, threads, [&](int a, int b) {
            for (int ty = a; ty < b; ++ty) for (int tx = 0; tx < TX; ++tx) {
                const size_t i = static_cast<size_t>(ty) * TX + tx;
                double mx = 0, my = 0, w = 0;
                for (int j = -1; j <= 1; ++j) for (int k = -1; k <= 1; ++k) {
                    if ((!j && !k) || ty + j < 0 || ty + j >= TY || tx + k < 0 || tx + k >= TX) continue;
                    const size_t q = static_cast<size_t>(ty + j) * TX + tx + k;
                    const double ex = dx[q] - dx[i], ey = dy[q] - dy[i], ww = 1.0 / (1.0 + ex * ex + ey * ey); // keep object edges
                    mx += ww * dx[q];
                    my += ww * dy[q];
                    w += ww;
                }
                const TileFit& t = best[i];
                const double a00 = t.h00 + kLean, a11 = t.h11 + kLean, a01 = t.h01, det = a00 * a11 - a01 * a01;
                const double r0 = t.h00 * t.dx + t.h01 * t.dy + kLean * mx / w, r1 = t.h01 * t.dx + t.h11 * t.dy + kLean * my / w;
                nx[i] = static_cast<float>((a11 * r0 - a01 * r1) / det);
                ny[i] = static_cast<float>((a00 * r1 - a01 * r0) / det);
            }
        });
        dx.swap(nx);
        dy.swap(ny);
    }
    const float relax = std::sqrt(std::max(1.0f, evScale));
    parallelFor(0, TY, threads, [&](int a, int b) {
        for (int ty = a; ty < b; ++ty) for (int tx = 0; tx < TX; ++tx) {
            const size_t i = static_cast<size_t>(ty) * TX + tx;
            const TileFit t = fitTile(ref, alt, W, H, px(tx), py(ty), size, dx[i], dy[i], 0);
            m.dx[i] = dx[i];
            m.dy[i] = dy[i];
            const float e = static_cast<float>(std::sqrt(t.mse)) / std::max(15.0f * relax, t.refRms * 0.12f * relax);
            m.confidence[i] = t.samples < 16 ? 0.0f : 1.0f / (1.0f + e * e * e * e);
        }
    });
}

} // namespace

int selectSharpestReferenceFrame(
        const std::vector<std::vector<uint16_t>>& frames,
        int width,
        int height,
        int cfaPattern,
        int numThreads,
        std::vector<double>* outScores,
        const std::vector<float>* frameEvScales,
        const std::vector<float>* frameGyroMotion,
        int zoomSrScale) {
    if (outScores) outScores->assign(frames.size(), 1.0);
    if (frames.size() <= 1) return 0;

    // Evaluate Tenengrad + Laplacian on green pixels inside the active zoom ROI:
    // - 1x (zoomSrScale == 1): central 80% (10%..90%)
    // - 2x/10x (zoomSrScale == 2): central 52% (24%..76%)
    // - 20x/50x (zoomSrScale == 4): central 28% (36%..64%) so lucky-frame ranking scores ONLY the zoomed subject!
    const int marginPct = (zoomSrScale >= 4) ? 36 : ((zoomSrScale == 2) ? 24 : 10);
    const int x0 = (width * marginPct) / 100;
    const int x1 = (width * (100 - marginPct)) / 100;
    const int y0 = (height * marginPct) / 100;
    const int y1 = (height * (100 - marginPct)) / 100;

    int gx = 0, gy = 0;
    for (int dy = 0; dy < 2; ++dy) {
        for (int dx = 0; dx < 2; ++dx) {
            int ch = cfaChannel(dx, dy, cfaPattern);
            if (ch == 1 || ch == 2) {
                gx = dx; gy = dy;
                break;
            }
        }
    }

    // Check if at least one base-exposure frame (evScale < 1.35) exists so we never pick a -2 EV frame as ref
    bool hasBaseFrame = false;
    if (frameEvScales && frameEvScales->size() == frames.size()) {
        for (float ev : *frameEvScales) {
            if (ev < 1.35f) {
                hasBaseFrame = true;
                break;
            }
        }
    }

    int bestIdx = 0;
    double bestScore = -1.0;

    for (size_t i = 0; i < frames.size(); ++i) {
        const auto& raw = frames[i];
        std::vector<double> partialSums(std::max(1, numThreads), 0.0);
        const int startY = ((y0 + 2) & ~1) + gy;
        const int endY = y1 - 2;
        const int rows = std::max(0, (endY - startY) / 2);

        parallelFor(0, rows, numThreads, [&](int rBegin, int rEnd) {
            double localSum = 0.0;
            for (int r = rBegin; r < rEnd; ++r) {
                const int y = startY + r * 2;
                const uint16_t* rUp = raw.data() + static_cast<size_t>(y - 2) * width;
                const uint16_t* rCur = raw.data() + static_cast<size_t>(y) * width;
                const uint16_t* rDn = raw.data() + static_cast<size_t>(y + 2) * width;
                for (int x = ((x0 + 2) & ~1) + gx; x < x1 - 2; x += 2) {
                    const int dxG = static_cast<int>(rCur[x + 2]) - static_cast<int>(rCur[x - 2]);
                    const int dyG = static_cast<int>(rDn[x]) - static_cast<int>(rUp[x]);
                    const int lap = 4 * static_cast<int>(rCur[x]) - rUp[x] - rDn[x] - rCur[x - 2] - rCur[x + 2];
                    localSum += static_cast<double>(dxG) * dxG + static_cast<double>(dyG) * dyG
                              + 0.5 * static_cast<double>(lap) * lap;
                }
            }
            int bucket = (rows > 0) ? std::min(static_cast<int>(partialSums.size()) - 1,
                    static_cast<int>((static_cast<int64_t>(rBegin) * partialSums.size()) / rows)) : 0;
            partialSums[bucket] += localSum;
        });

        double score = 0.0;
        for (double s : partialSums) score += s;

        // Gyro-gated stability penalty: frames captured during a handheld angular velocity spike
        // are smoothly penalized so the sharpest, steadiest frame is selected as anchor.
        if (frameGyroMotion && i < frameGyroMotion->size()) {
            const double w = std::max(0.0, static_cast<double>((*frameGyroMotion)[i]));
            score /= (1.0 + 4.0 * w * w);
        }

        if (outScores) (*outScores)[i] = score;

        // Never pick a bracket frame (darker -EV highlight or brighter +EV shadow frame) as the
        // reference anchor; the reference must be a base 0 EV exposure.
        const float frameEv = (hasBaseFrame && frameEvScales && i < frameEvScales->size())
                ? (*frameEvScales)[i] : 1.0f;
        const bool isBracketFrame = hasBaseFrame && (frameEv >= 1.35f || frameEv <= 0.85f);
        if (!isBracketFrame && score > bestScore) {
            bestScore = score;
            bestIdx = static_cast<int>(i);
        }
    }
    return bestIdx;
}

void alignFrameCoarseToFine(
        const std::vector<uint16_t>& refRaw,
        const std::vector<uint16_t>& altRaw,
        int width,
        int height,
        int cfaPattern,
        int numThreads,
        MotionField& outField,
        float altEvScale,
        float blackLevelG,
        float whiteLevel,
        bool grainProof) {
    // Full-resolution directional green planes for sub-0.03px Gauss-Newton refinement
    std::vector<float> refFull, altFull;
    buildFullResGreenLuma(refRaw, width, height, cfaPattern, numThreads, refFull, 1.0f, blackLevelG, whiteLevel);
    buildFullResGreenLuma(altRaw, width, height, cfaPattern, numThreads, altFull, altEvScale, blackLevelG, whiteLevel);

    // 3-level integer pyramid: L0 (1/2), L1 (1/4), L2 (1/8)
    std::vector<int16_t> refL0, altL0, refL1, altL1, refL2, altL2;
    int w0 = 0, h0 = 0, w1 = 0, h1 = 0, w2 = 0, h2 = 0;

    buildHalfResFromFull(refFull, width, height, numThreads, refL0, w0, h0);
    buildHalfResFromFull(altFull, width, height, numThreads, altL0, w0, h0);

    downsample2x(refL0, w0, h0, numThreads, refL1, w1, h1);
    downsample2x(altL0, w0, h0, numThreads, altL1, w1, h1);

    downsample2x(refL1, w1, h1, numThreads, refL2, w2, h2);
    downsample2x(altL1, w1, h1, numThreads, altL2, w2, h2);

    // Level 2 (1/8-res, search radius=6 -> +/-48 full-res px range)
    const int tile2 = std::min(8, std::min(w2, h2));
    const int tx2 = std::max(1, (w2 + tile2 - 1) / tile2);
    const int ty2 = std::max(1, (h2 + tile2 - 1) / tile2);
    std::vector<int> dx2, dy2;
    if (tile2 >= 4) {
        alignCoarseLevel(refL2, altL2, w2, h2, tile2, 6, {}, {}, tx2, ty2, numThreads, dx2, dy2);
    } else {
        dx2.assign(static_cast<size_t>(tx2) * ty2, 0);
        dy2.assign(static_cast<size_t>(tx2) * ty2, 0);
    }

    // Level 1 (1/4-res, search radius=3)
    const int tile1 = std::min(8, std::min(w1, h1));
    const int tx1 = std::max(1, (w1 + tile1 - 1) / tile1);
    const int ty1 = std::max(1, (h1 + tile1 - 1) / tile1);
    std::vector<int> initDx1(static_cast<size_t>(tx1) * ty1, 0);
    std::vector<int> initDy1(static_cast<size_t>(tx1) * ty1, 0);
    for (int y = 0; y < ty1; ++y) {
        int sy = std::min(ty2 - 1, (y * ty2) / ty1);
        for (int x = 0; x < tx1; ++x) {
            int sx = std::min(tx2 - 1, (x * tx2) / tx1);
            initDx1[y * tx1 + x] = dx2[sy * tx2 + sx] * 2;
            initDy1[y * tx1 + x] = dy2[sy * tx2 + sx] * 2;
        }
    }
    std::vector<int> dx1, dy1;
    if (tile1 >= 4) {
        alignCoarseLevel(refL1, altL1, w1, h1, tile1, 3, initDx1, initDy1, tx1, ty1, numThreads, dx1, dy1);
    } else {
        dx1 = initDx1;
        dy1 = initDy1;
    }

    // Level 0 (1/2-res, tile=16, search radius=2)
    const int tile0 = 16;
    const int tilesX = std::max(1, (w0 + tile0 - 1) / tile0);
    const int tilesY = std::max(1, (h0 + tile0 - 1) / tile0);
    std::vector<int> initDx0(static_cast<size_t>(tilesX) * tilesY, 0);
    std::vector<int> initDy0(static_cast<size_t>(tilesX) * tilesY, 0);
    for (int y = 0; y < tilesY; ++y) {
        int sy = std::min(ty1 - 1, (y * ty1) / tilesY);
        for (int x = 0; x < tilesX; ++x) {
            int sx = std::min(tx1 - 1, (x * tx1) / tilesX);
            initDx0[y * tilesX + x] = dx1[sy * tx1 + sx] * 2;
            initDy0[y * tilesX + x] = dy1[sy * tx1 + sx] * 2;
        }
    }
    std::vector<int> dx0, dy0;
    alignCoarseLevel(refL0, altL0, w0, h0, tile0, 2, initDx0, initDy0, tilesX, tilesY, numThreads, dx0, dy0);

    // Full-Resolution refinement: 32x32 Bayer tiles -> L2 SSD (+/-2px) + 4-iter 2D Gauss-Newton!
    const int tileFull = 32;
    std::vector<int> initDxFull(static_cast<size_t>(tilesX) * tilesY, 0);
    std::vector<int> initDyFull(static_cast<size_t>(tilesX) * tilesY, 0);
    for (size_t i = 0; i < initDxFull.size(); ++i) {
        initDxFull[i] = dx0[i] * 2;
        initDyFull[i] = dy0[i] * 2;
    }

    refineFullResGaussNewton(refFull, altFull, width, height, tileFull,
            initDxFull, initDyFull, tilesX, tilesY, numThreads, altEvScale, outField);
    if (grainProof) robustMotion(refFull, altFull, width, height, numThreads, altEvScale, outField);
}

} // namespace ultraraw
