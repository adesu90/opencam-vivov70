#include "ultra_raw_types.h"
#include "ultra_raw_denoise.h"

#include <cassert>
#include <cmath>
#include <cstdio>
#include <random>
#include <vector>

using namespace ultraraw;

static void testReferenceSelectionPicksSharpest() {
    const int W = 128, H = 128;
    std::vector<std::vector<uint16_t>> frames(4, std::vector<uint16_t>(W * H, 200));
    // Frame 1 = sharpest base (steady); Frame 2 = equally sharp base but heavy gyro shake;
    // Frame 3 = crisp -2 EV highlight bracket (must NEVER be picked as reference!)
    for (int y = 0; y < H; ++y) {
        for (int x = 0; x < W; ++x) {
            bool hi = ((x / 8) + (y / 8)) % 2 == 0;
            frames[0][y * W + x] = hi ? 240 : 200;
            frames[1][y * W + x] = hi ? 700 : 120;
            frames[2][y * W + x] = hi ? 700 : 120;
            frames[3][y * W + x] = hi ? 850 : 100;
        }
    }
    std::vector<float> evScales = {1.0f, 1.0f, 1.0f, 4.0f};
    std::vector<float> gyro = {0.02f, 0.03f, 0.90f, 0.01f};
    std::vector<double> scores;
    int ref = selectSharpestReferenceFrame(frames, W, H, CFA_RGGB, 2, &scores, &evScales, &gyro);
    assert(ref == 1);
    assert(scores[1] > scores[2] * 3.0); // gyro shake strongly penalized
    std::printf("[PASS] testReferenceSelectionPicksSharpest (ref=%d, gyroSteady=%.0f vs shook=%.0f)\n",
            ref, scores[1], scores[2]);
}

static void testTileAlignmentAccuracyAndEvNormalized() {
    const int W = 256, H = 256;
    const float trueDx = 5.35f;
    const float trueDy = -3.65f;

    std::mt19937 rng(12345);
    std::uniform_real_distribution<float> dist(120.0f, 880.0f);
    const int grid = 16;
    std::vector<float> coarse((W / grid + 4) * (H / grid + 4));
    for (float& c : coarse) c = dist(rng);
    const int gw = W / grid + 4;
    auto evalScene = [&](float x, float y) -> float {
        float gx = (x + 16.0f) / grid;
        float gy = (y + 16.0f) / grid;
        int x0 = std::max(0, std::min(gw - 2, static_cast<int>(std::floor(gx))));
        int y0 = std::max(0, std::min(gw - 2, static_cast<int>(std::floor(gy))));
        float fx = gx - x0, fy = gy - y0;
        float p00 = coarse[y0 * gw + x0], p10 = coarse[y0 * gw + x0 + 1];
        float p01 = coarse[(y0 + 1) * gw + x0], p11 = coarse[(y0 + 1) * gw + x0 + 1];
        float v = (p00 + fx * (p10 - p00)) + fy * ((p01 + fx * (p11 - p01)) - (p00 + fx * (p10 - p00)));
        return std::max(64.0f, std::min(950.0f, v));
    };

    std::vector<uint16_t> refRaw(W * H), altRaw(W * H), altDarkRaw(W * H);
    for (int y = 0; y < H; ++y) {
        for (int x = 0; x < W; ++x) {
            float refV = evalScene(static_cast<float>(x), static_cast<float>(y));
            float altV = evalScene(static_cast<float>(x) - trueDx, static_cast<float>(y) - trueDy);
            refRaw[y * W + x] = static_cast<uint16_t>(refV);
            altRaw[y * W + x] = static_cast<uint16_t>(altV);
            // Simulate -2 EV highlight-protection frame (1/4 signal above blackLevel=64)
            float darkV = 64.0f + (altV - 64.0f) * 0.25f;
            altDarkRaw[y * W + x] = static_cast<uint16_t>(std::max(64.0f, std::min(1023.0f, darkV + 0.5f)));
        }
    }

    MotionField mfBase, mfDark;
    const AlignPlanes refPlanes = buildAlignPlanes(refRaw, W, H, CFA_RGGB, 2, 1.0f, 64.0f, 1023.0f);
    alignFrameCoarseToFine(refPlanes, altRaw, W, H, CFA_RGGB, 2, mfBase, 1.0f, 64.0f, 1023.0f);
    alignFrameCoarseToFine(refPlanes, altDarkRaw, W, H, CFA_RGGB, 2, mfDark, 4.0f, 64.0f, 1023.0f);

    auto measureErr = [&](const MotionField& mf, double& errX, double& errY) {
        double sx = 0.0, sy = 0.0;
        int cnt = 0;
        for (int ty = 1; ty < mf.tilesY - 1; ++ty) {
            for (int tx = 1; tx < mf.tilesX - 1; ++tx) {
                int idx = ty * mf.tilesX + tx;
                sx += std::fabs(mf.dx[idx] - trueDx);
                sy += std::fabs(mf.dy[idx] - trueDy);
                cnt++;
            }
        }
        errX = sx / std::max(1, cnt);
        errY = sy / std::max(1, cnt);
    };

    double baseEx = 0, baseEy = 0, darkEx = 0, darkEy = 0;
    measureErr(mfBase, baseEx, baseEy);
    measureErr(mfDark, darkEx, darkEy);
    assert(baseEx < 0.25 && baseEy < 0.25);
    assert(darkEx < 0.25 && darkEy < 0.25);
    std::printf("[PASS] testTileAlignmentAccuracyAndEvNormalized (0EV=%.3f/%.3f px, -2EV=%.3f/%.3f px)\n",
            baseEx, baseEy, darkEx, darkEy);
}

static void testGhostRejectionAndNoiseReduction() {
    const int W = 128, H = 128;
    const int N = 10;
    UltraRawMetadata meta;
    meta.width = W;
    meta.height = H;
    meta.cfaPattern = CFA_RGGB;
    meta.whiteLevel = 1023.0f;
    for (int c = 0; c < 4; ++c) {
        meta.blackLevel[c] = 64.0f;
        meta.noiseProfileS[c] = 2e-4f;
        meta.noiseProfileO[c] = 5e-5f;
    }
    meta.numThreads = 2;

    std::mt19937 rng(42);
    std::normal_distribution<float> noise(0.0f, 12.0f);

    std::vector<std::vector<uint16_t>> frames(N, std::vector<uint16_t>(W * H));
    std::vector<MotionField> mfs(N);
    for (int f = 0; f < N; ++f) {
        mfs[f].tilesX = 4;
        mfs[f].tilesY = 4;
        mfs[f].tileSizeFull = 32;
        mfs[f].dx.assign(16, 0.0f);
        mfs[f].dy.assign(16, 0.0f);
        mfs[f].confidence.assign(16, 1.0f);

        for (int y = 0; y < H; ++y) {
            for (int x = 0; x < W; ++x) {
                float base = 400.0f;
                if (f >= 1 && x >= 40 && x < 80 && y >= 40 && y < 80) {
                    base = 750.0f;
                }
                float noisy = base + (f == 0 ? 0.0f : noise(rng));
                frames[f][y * W + x] = static_cast<uint16_t>(std::max(64.0f, std::min(1023.0f, noisy)));
            }
        }
    }

    PipelineConfig cfg;
    std::vector<float> merged;
    mergeAlignedBayerFrames(frames, 0, mfs, meta, cfg, merged);

    double ghostAvg = 0.0;
    int ghostCnt = 0;
    for (int y = 44; y < 76; ++y) {
        for (int x = 44; x < 76; ++x) {
            ghostAvg += merged[y * W + x];
            ghostCnt++;
        }
    }
    ghostAvg /= ghostCnt;
    assert(std::fabs(ghostAvg - 400.0) < 15.0);

    double sumSq = 0.0;
    int bgCnt = 0;
    for (int y = 4; y < 32; ++y) {
        for (int x = 4; x < 32; ++x) {
            double d = merged[y * W + x] - 400.0;
            sumSq += d * d;
            bgCnt++;
        }
    }
    double mergedSigma = std::sqrt(sumSq / bgCnt);
    assert(mergedSigma < 5.5);
    std::printf("[PASS] testGhostRejectionAndNoiseReduction (ghostAvg=%.1f vs ref=400, bgSigma=%.2f vs 12.0)\n",
            ghostAvg, mergedSigma);
}

static void testMultiFrame2xAnisotropicSuperResMerge() {
    const int W = 128, H = 128;
    const int N = 8;
    UltraRawMetadata meta;
    meta.width = W;
    meta.height = H;
    meta.cfaPattern = CFA_RGGB;
    meta.whiteLevel = 1023.0f;
    for (int c = 0; c < 4; ++c) {
        meta.blackLevel[c] = 64.0f;
        meta.wbGains[c] = 1.0f;
        meta.noiseProfileS[c] = 2e-4f;
        meta.noiseProfileO[c] = 5e-5f;
    }
    meta.numThreads = 2;

    const float shiftsX[N] = {0.0f, 0.45f, -0.50f, 0.25f, -0.35f, 0.70f, -0.60f, 0.15f};
    const float shiftsY[N] = {0.0f, -0.35f, 0.40f, 0.60f, -0.45f, 0.20f, -0.25f, 0.50f};

    std::mt19937 rng(777);
    std::normal_distribution<float> noise(0.0f, 10.0f);

    std::vector<std::vector<uint16_t>> frames(N, std::vector<uint16_t>(W * H));
    std::vector<MotionField> mfs(N);
    std::vector<bool> accepted(N, true);

    auto evalEdgeScene = [](float x, float y) -> float {
        float t = std::max(0.0f, std::min(1.0f, (x - 63.5f)));
        (void)y;
        return 220.0f + 560.0f * t;
    };

    for (int f = 0; f < N; ++f) {
        mfs[f].tilesX = 4;
        mfs[f].tilesY = 4;
        mfs[f].tileSizeFull = 32;
        mfs[f].dx.assign(16, shiftsX[f]);
        mfs[f].dy.assign(16, shiftsY[f]);
        mfs[f].confidence.assign(16, 1.0f);

        for (int y = 0; y < H; ++y) {
            for (int x = 0; x < W; ++x) {
                float sx = static_cast<float>(x) - shiftsX[f];
                float sy = static_cast<float>(y) - shiftsY[f];
                float val = evalEdgeScene(sx, sy);
                if (f >= 1 && x >= 16 && x < 44 && y >= 16 && y < 44) {
                    val = 800.0f;
                }
                float noisy = val + (f == 0 ? 0.0f : noise(rng));
                frames[f][y * W + x] = static_cast<uint16_t>(std::max(64.0f, std::min(1023.0f, noisy)));
            }
        }
    }

    PipelineConfig cfg;
    cfg.use2xAnisotropicSr = true;
    std::vector<float> rgb;
    mergeMultiFrameSuperResRgb(frames, 0, accepted, mfs, meta, cfg, rgb);
    assert(static_cast<int>(rgb.size()) == W * H * 3);

    const float expectedLeft = (220.0f - 64.0f) / (1023.0f - 64.0f);
    const float expectedRight = (780.0f - 64.0f) / (1023.0f - 64.0f);

    double ghostAvg = 0.0;
    int ghostCnt = 0;
    for (int y = 20; y < 40; ++y) {
        for (int x = 20; x < 40; ++x) {
            ghostAvg += rgb[(y * W + x) * 3 + 1];
            ghostCnt++;
        }
    }
    ghostAvg /= ghostCnt;
    assert(std::fabs(ghostAvg - expectedLeft) < 0.03);

    float leftSide = rgb[(64 * W + 62) * 3 + 1];
    float rightSide = rgb[(64 * W + 66) * 3 + 1];
    assert(std::fabs(leftSide - expectedLeft) < 0.03f);
    assert(std::fabs(rightSide - expectedRight) < 0.03f);

    double sumSq = 0.0;
    int bgCnt = 0;
    for (int y = 76; y < 108; ++y) {
        for (int x = 76; x < 108; ++x) {
            double d = rgb[(y * W + x) * 3 + 1] - expectedRight;
            sumSq += d * d;
            bgCnt++;
        }
    }
    double mergedSigma = std::sqrt(sumSq / bgCnt);
    assert(mergedSigma < 0.005);
    std::printf("[PASS] testMultiFrame2xAnisotropicSuperResMerge (ghost=%.3f vs %.3f, edge=%.3f->%.3f, sigma=%.4f)\n",
            ghostAvg, expectedLeft, leftSide, rightSide, mergedSigma);
}

static void testDualExposureHighlightRecovery() {
    const int W = 128, H = 128;
    const int N = 8; // 5 base 0 EV + 3 highlight -2 EV (evScale = 4.0)
    UltraRawMetadata meta;
    meta.width = W;
    meta.height = H;
    meta.cfaPattern = CFA_RGGB;
    meta.whiteLevel = 1023.0f;
    for (int c = 0; c < 4; ++c) {
        meta.blackLevel[c] = 64.0f;
        meta.wbGains[c] = 1.0f;
        meta.noiseProfileS[c] = 1e-4f;
        meta.noiseProfileO[c] = 2e-5f;
    }
    meta.numThreads = 2;

    std::vector<std::vector<uint16_t>> frames(N, std::vector<uint16_t>(W * H));
    std::vector<MotionField> mfs(N);
    std::vector<bool> accepted(N, true);
    std::vector<float> evScales = {1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 4.0f, 4.0f, 4.0f};

    for (int f = 0; f < N; ++f) {
        mfs[f].tilesX = 4;
        mfs[f].tilesY = 4;
        mfs[f].tileSizeFull = 32;
        mfs[f].dx.assign(16, 0.0f);
        mfs[f].dy.assign(16, 0.0f);
        mfs[f].confidence.assign(16, 1.0f);

        for (int y = 0; y < H; ++y) {
            for (int x = 0; x < W; ++x) {
                // Dark background = 0.08 linear; Bright highlight window = 2.60 linear (clipped in 0 EV!)
                float trueLin = (x >= 44 && x < 84 && y >= 44 && y < 84) ? 2.60f : 0.08f;
                float sensedLin = trueLin / evScales[f];
                float adu = 64.0f + sensedLin * (1023.0f - 64.0f);
                frames[f][y * W + x] = static_cast<uint16_t>(std::max(64.0f, std::min(1023.0f, adu + 0.5f)));
            }
        }
    }

    PipelineConfig cfg;
    std::vector<float> rgb;
    mergeMultiFrameSuperResRgb(frames, 0, accepted, mfs, meta, cfg, rgb, &evScales);

    // Highlight center must recover > 2.20 linear (NOT clipped to 1.00!)
    double hlAvg = 0.0;
    int hlCnt = 0;
    for (int y = 52; y < 76; ++y) {
        for (int x = 52; x < 76; ++x) {
            hlAvg += rgb[(y * W + x) * 3 + 1];
            hlCnt++;
        }
    }
    hlAvg /= hlCnt;
    assert(hlAvg > 2.20 && hlAvg < 2.85);

    // Shadow background must stay right around 0.08
    double shAvg = 0.0;
    int shCnt = 0;
    for (int y = 8; y < 32; ++y) {
        for (int x = 8; x < 32; ++x) {
            shAvg += rgb[(y * W + x) * 3 + 1];
            shCnt++;
        }
    }
    shAvg /= shCnt;
    assert(std::fabs(shAvg - 0.08) < 0.015);
    std::printf("[PASS] testDualExposureHighlightRecovery (recoveredHL=%.2f vs true=2.60, shadow=%.3f vs 0.080)\n",
            hlAvg, shAvg);
}

static void testLateralChromaticAberrationCorrection() {
    const int W = 256, H = 256;
    UltraRawMetadata meta;
    meta.width = W;
    meta.height = H;
    meta.numThreads = 2;

    const float cx = 0.5f * (W - 1);
    const float cy = 0.5f * (H - 1);
    const float maxR = std::sqrt(cx * cx + cy * cy);
    const float injectShiftR = 1.0f;  // Red shifted +1.0 px radially outward at corner
    const float injectShiftB = -0.9f; // Blue shifted -0.9 px radially inward at corner

    // Neutral concentric crisp rings so radial edges exist all around the outer ring
    auto evalRings = [&](float x, float y) -> float {
        float r = std::sqrt((x - cx) * (x - cx) + (y - cy) * (y - cy));
        float wave = std::sin(r * 0.22f);
        float edge = std::max(-1.0f, std::min(1.0f, wave * 4.0f));
        return 0.45f + 0.30f * edge;
    };

    std::vector<float> rgb(static_cast<size_t>(W) * H * 3);
    for (int y = 0; y < H; ++y) {
        for (int x = 0; x < W; ++x) {
            float ux = (static_cast<float>(x) - cx) / maxR;
            float uy = (static_cast<float>(y) - cy) / maxR;
            size_t idx = (static_cast<size_t>(y) * W + x) * 3;
            // To simulate R shifted outward by +injectShiftR, R(x,y) = scene(x - shift*ux, y - shift*uy)
            rgb[idx + 0] = evalRings(static_cast<float>(x) - injectShiftR * ux, static_cast<float>(y) - injectShiftR * uy);
            rgb[idx + 1] = evalRings(static_cast<float>(x), static_cast<float>(y));
            rgb[idx + 2] = evalRings(static_cast<float>(x) - injectShiftB * ux, static_cast<float>(y) - injectShiftB * uy);
        }
    }

    auto measureOuterColorFringe = [&]() -> double {
        double sum = 0.0;
        int cnt = 0;
        for (int y = 16; y < H - 16; ++y) {
            for (int x = 16; x < W - 16; ++x) {
                float rNorm = std::sqrt((x - cx) * (x - cx) + (y - cy) * (y - cy)) / maxR;
                if (rNorm < 0.55f || rNorm > 0.90f) continue;
                size_t idx = (static_cast<size_t>(y) * W + x) * 3;
                sum += std::fabs(rgb[idx + 0] - rgb[idx + 1]) + std::fabs(rgb[idx + 2] - rgb[idx + 1]);
                cnt++;
            }
        }
        return sum / std::max(1, cnt);
    };

    double beforeFringe = measureOuterColorFringe();
    PipelineConfig cfg;
    float estR = 0.0f, estB = 0.0f;
    correctLateralChromaticAberration(rgb, W, H, meta, cfg, &estR, &estB);
    double afterFringe = measureOuterColorFringe();

    assert(std::fabs(estR - (-injectShiftR)) < 0.25f || std::fabs(estR - injectShiftR) < 0.25f);
    assert(afterFringe < beforeFringe * 0.40);
    std::printf("[PASS] testLateralChromaticAberrationCorrection (estR=%.2fpx, estB=%.2fpx, fringe %.4f -> %.4f)\n",
            estR, estB, beforeFringe, afterFringe);
}

static void testZeroHaloOvershootOnSharpEdge() {
    const int W = 96, H = 96;
    UltraRawMetadata meta;
    meta.width = W;
    meta.height = H;
    meta.numThreads = 2;

    std::vector<float> rgb(static_cast<size_t>(W) * H * 3);
    for (int y = 0; y < H; ++y) {
        for (int x = 0; x < W; ++x) {
            float v = (x < 47) ? 0.15f : (x == 47 ? 0.35f : (x == 48 ? 0.65f : 0.85f));
            size_t idx = (static_cast<size_t>(y) * W + x) * 3;
            rgb[idx + 0] = v;
            rgb[idx + 1] = v;
            rgb[idx + 2] = v;
        }
    }

    PipelineConfig cfg;
    restoreOpticalEdgeAcuity(rgb, W, H, meta, cfg);

    float minVal = 10.0f, maxVal = -10.0f;
    for (size_t i = 0; i < rgb.size(); ++i) {
        if (rgb[i] < minVal) minVal = rgb[i];
        if (rgb[i] > maxVal) maxVal = rgb[i];
    }
    assert(minVal >= 0.15f - 1e-4f);
    assert(maxVal <= 0.85f + 1e-4f);

    float leftEdge = rgb[(48 * W + 47) * 3];
    float rightEdge = rgb[(48 * W + 48) * 3];
    assert(leftEdge < 0.35f);
    assert(rightEdge > 0.65f);
    std::printf("[PASS] testZeroHaloOvershootOnSharpEdge (radial RL min=%.4f, max=%.4f, edge %.3f -> %.3f)\n",
            minVal, maxVal, leftEdge, rightEdge);
}

constexpr int DW = 64, DH = 48;

static uint32_t grey(int v) { return 0xFF000000u | v << 16 | v << 8 | v; }

static std::vector<float> half(const std::vector<uint32_t>& px) { return shrinkImage(px.data(), DW, DH, DW / 2, DH / 2, 2); }

static void denoise(std::vector<uint32_t>& px, const std::vector<float>& low, std::vector<float> clean, const DenoiseTuning& tuning, bool keepColour = false) {
    applyDenoised(px.data(), DW, DH, DW / 2, DH / 2, low, clean, tuning, keepColour, 2);
}

static double greyDeviation(const std::vector<uint32_t>& px) {
    double s = 0;
    for (const uint32_t p : px) s += std::pow(static_cast<int>(p & 0xFF) - 100, 2);
    return std::sqrt(s / px.size());
}

static void testDenoiseKeepsFlatImagesAndEdges() {
    std::vector<uint32_t> px(DW * DH, 0xFF406080u);
    const std::vector<uint32_t> before = px;
    denoise(px, half(px), half(px), kDenoiseNormal);
    assert(px == before);
    for (int i = 0; i < DW * DH; ++i) px[i] = grey(i % DW < 33 ? 60 : 180);
    denoise(px, half(px), half(px), kDenoiseNormal);
    const int step = static_cast<int>(px[20 * DW + 33] & 0xFF) - static_cast<int>(px[20 * DW + 32] & 0xFF);
    assert(step > 105);
    std::printf("[PASS] testDenoiseKeepsFlatImagesAndEdges (step %d of 120)\n", step);
}

static void testDenoiseReducesGrainWithoutErasingIt() {
    std::mt19937 rng(1);
    std::normal_distribution<double> noise(0.0, 8.0);
    std::vector<uint32_t> px(DW * DH);
    for (auto& p : px) p = grey(100 + static_cast<int>(std::lround(noise(rng))));
    const double before = greyDeviation(px);
    denoise(px, half(px), std::vector<float>(3 * DW * DH / 4, 100.0f), kDenoiseNormal);
    const double ratio = greyDeviation(px) / before;
    assert(ratio > 0.3 && ratio < 0.6);
    // dark scenes: more of the 1 px grain goes
    std::vector<uint32_t> lit(DW * DH);
    for (int i = 0; i < DW * DH; ++i) lit[i] = grey((i % DW + i / DW) % 2 == 0 ? 90 : 110);
    std::vector<uint32_t> dark = lit;
    const std::vector<float> low = half(lit);
    denoise(lit, low, low, kDenoiseNormal);
    denoise(dark, low, low, kDenoiseDark);
    assert(std::abs(static_cast<int>(lit[32 * DW + 32] & 0xFF) - 95) <= 1);
    assert(std::abs(static_cast<int>(dark[32 * DW + 32] & 0xFF) - 98) <= 1);
    std::printf("[PASS] testDenoiseReducesGrainWithoutErasingIt (ratio %.2f)\n", ratio);
}

/** Contrast left of a faint 4 px stripe pattern that the network halved. */
static int faintLineContrast(const DenoiseTuning& tuning) {
    std::vector<uint32_t> px(DW * DH), soft(DW * DH);
    for (int i = 0; i < DW * DH; ++i) {
        const bool dark = i % DW / 4 % 2 == 0;
        px[i] = grey(dark ? 110 : 140);
        soft[i] = grey(dark ? 117 : 133);
    }
    denoise(px, half(px), half(soft), tuning);
    return static_cast<int>(px[20 * DW + 30] & 0xFF) - static_cast<int>(px[20 * DW + 26] & 0xFF);
}

static void testLongerExposureKeepsFaintLetteringBetter() {
    const int longer = faintLineContrast(kDenoiseLongerExposure), normal = faintLineContrast(kDenoiseNormal);
    assert(longer > normal + 2);
    std::printf("[PASS] testLongerExposureKeepsFaintLetteringBetter (%d > %d)\n", longer, normal);
}

/** A teal band that the network tinted yellow as a whole must get its colour back; colour grain is still removed. */
static void testColourOfASurfaceDoesNotBleed() {
    std::vector<uint32_t> px(DW * DH, 0xFF105A3Au), tinted(DW * DH, 0xFF305416u); // about the same brightness
    std::vector<uint32_t> old = px;
    const std::vector<float> low = half(px);
    denoise(px, low, half(tinted), kDenoiseLongerExposure, true);
    denoise(old, low, half(tinted), kDenoiseLongerExposure, false);
    const int i = 20 * DW + 30, kept = px[i] & 0xFF, bled = old[i] & 0xFF;
    assert(std::abs(kept - 0x3A) <= 6);
    assert(bled < 0x3A - 20);
    std::mt19937 rng(1);
    std::normal_distribution<double> noise(0.0, 8.0);
    for (auto& p : px) p = 0xFF000000u | (100 + std::lround(noise(rng))) << 16 | 100 << 8 | (100 + std::lround(noise(rng)));
    for (const float v : colourBleed(half(px), std::vector<float>(3 * DW * DH / 4, 100.0f), DW / 2, DH / 2, 2)) assert(std::fabs(v) < 0.01f);
    std::printf("[PASS] testColourOfASurfaceDoesNotBleed (blue 58 -> %d, without the limit %d)\n", kept, bled);
}

/** An uneven scale keeps flat areas and the mean brightness. */
static void testUnevenShrinkKeepsBrightness() {
    const int w = 15, h = 11;
    std::vector<uint32_t> px(DW * DH);
    double mean = 0, small = 0;
    for (int i = 0; i < DW * DH; ++i) {
        px[i] = grey(i % DW * 3);
        mean += i % DW * 3.0 / (DW * DH);
    }
    const std::vector<float> low = shrinkImage(px.data(), DW, DH, w, h, 2);
    for (int i = 0; i < w * h; ++i) small += low[w * h + i] / (w * h);
    assert(std::fabs(mean - small) < 0.05);
    std::fill(px.begin(), px.end(), grey(100));
    const std::vector<float> flat = shrinkImage(px.data(), DW, DH, w, h, 2);
    std::vector<float> clean = flat;
    applyDenoised(px.data(), DW, DH, w, h, flat, clean, kDenoiseNormal, false, 2);
    for (const uint32_t p : px) assert(std::abs(static_cast<int>(p & 0xFF) - 100) <= 1);
    std::printf("[PASS] testUnevenShrinkKeepsBrightness (%.2f vs %.2f)\n", mean, small);
}

int main() {
    testReferenceSelectionPicksSharpest();
    testTileAlignmentAccuracyAndEvNormalized();
    testGhostRejectionAndNoiseReduction();
    testMultiFrame2xAnisotropicSuperResMerge();
    testDualExposureHighlightRecovery();
    testLateralChromaticAberrationCorrection();
    testZeroHaloOvershootOnSharpEdge();
    testDenoiseKeepsFlatImagesAndEdges();
    testDenoiseReducesGrainWithoutErasingIt();
    testLongerExposureKeepsFaintLetteringBetter();
    testColourOfASurfaceDoesNotBleed();
    testUnevenShrinkKeepsBrightness();
    std::printf("ALL 12 ULTRA RAW V3 MIRRORLESS NATIVE UNIT TESTS PASSED!\n");
    return 0;
}
