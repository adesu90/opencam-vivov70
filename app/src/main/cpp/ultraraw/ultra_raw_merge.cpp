#include "ultra_raw_types.h"
#include <cstdio>
#include <chrono>
#include <android/log.h>
#include "ultra_raw_vulkan.h"

#include <cmath>

namespace ultraraw {

namespace {

constexpr float PI_F = 3.14159265358979323846f;

inline int clampIdx(int v, int hi) {
    return v < 0 ? 0 : (v > hi ? hi : v);
}

inline float smoothstep(float edge0, float edge1, float x) {
    float t = (x - edge0) / std::max(1e-5f, edge1 - edge0);
    t = std::max(0.0f, std::min(1.0f, t));
    return t * t * (3.0f - 2.0f * t);
}

inline float sinc(float x) {
    if (std::fabs(x) < 1e-6f) return 1.0f;
    const float px = PI_F * x;
    return std::sin(px) / px;
}

inline float lanczos2(float x) {
    if (std::fabs(x) >= 2.0f) return 0.0f;
    return sinc(x) * sinc(x * 0.5f);
}

inline float sampleLscFast(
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

// Bilinearly interpolate tile motion vector & confidence at full-res pixel (x, y)
inline void sampleMotionBilinear(
        const MotionField& mf,
        int x,
        int y,
        float& outDx,
        float& outDy,
        float& outConf) {
    const float tileFull = static_cast<float>(std::max(1, mf.tileSizeFull));
    float tx = (static_cast<float>(x) + 0.5f) / tileFull - 0.5f;
    float ty = (static_cast<float>(y) + 0.5f) / tileFull - 0.5f;

    if (tx < 0.0f) tx = 0.0f;
    if (ty < 0.0f) ty = 0.0f;
    if (tx > static_cast<float>(mf.tilesX - 1)) tx = static_cast<float>(mf.tilesX - 1);
    if (ty > static_cast<float>(mf.tilesY - 1)) ty = static_cast<float>(mf.tilesY - 1);

    const int x0 = static_cast<int>(std::floor(tx));
    const int y0 = static_cast<int>(std::floor(ty));
    const int x1 = std::min(x0 + 1, mf.tilesX - 1);
    const int y1 = std::min(y0 + 1, mf.tilesY - 1);
    const float fx = tx - static_cast<float>(x0);
    const float fy = ty - static_cast<float>(y0);

    const int i00 = y0 * mf.tilesX + x0;
    const int i10 = y0 * mf.tilesX + x1;
    const int i01 = y1 * mf.tilesX + x0;
    const int i11 = y1 * mf.tilesX + x1;

    outDx = (mf.dx[i00] + fx * (mf.dx[i10] - mf.dx[i00]))
          + fy * ((mf.dx[i01] + fx * (mf.dx[i11] - mf.dx[i01])) - (mf.dx[i00] + fx * (mf.dx[i10] - mf.dx[i00])));
    outDy = (mf.dy[i00] + fx * (mf.dy[i10] - mf.dy[i00]))
          + fy * ((mf.dy[i01] + fx * (mf.dy[i11] - mf.dy[i01])) - (mf.dy[i00] + fx * (mf.dy[i10] - mf.dy[i00])));

    if (!mf.confidence.empty()) {
        outConf = (mf.confidence[i00] + fx * (mf.confidence[i10] - mf.confidence[i00]))
                + fy * ((mf.confidence[i01] + fx * (mf.confidence[i11] - mf.confidence[i01]))
                        - (mf.confidence[i00] + fx * (mf.confidence[i10] - mf.confidence[i00])));
    } else {
        outConf = 1.0f;
    }
}

// Compute 2x2 local structure tensor on reference green channel at (x, y) to derive
// Wronski Anisotropic EWA edge-normal (nx, ny), tangent (tx, ty), and coherency [0..1].
inline void computeLocalStructureTensor(
        const std::vector<float>& refRgb,
        int W,
        int H,
        int x,
        int y,
        float& nx,
        float& ny,
        float& coherency) {
    float jxx = 0.0f, jxy = 0.0f, jyy = 0.0f;
    for (int dy = -1; dy <= 1; ++dy) {
        const int py = clampIdx(y + dy, H - 1);
        const int pyM = clampIdx(py - 1, H - 1);
        const int pyP = clampIdx(py + 1, H - 1);
        const float* rM = refRgb.data() + static_cast<size_t>(pyM) * W * 3;
        const float* r0 = refRgb.data() + static_cast<size_t>(py) * W * 3;
        const float* rP = refRgb.data() + static_cast<size_t>(pyP) * W * 3;
        for (int dx = -1; dx <= 1; ++dx) {
            const int px = clampIdx(x + dx, W - 1);
            const int pxM = clampIdx(px - 1, W - 1);
            const int pxP = clampIdx(px + 1, W - 1);
            const float gx = 0.5f * (r0[pxP * 3 + 1] - r0[pxM * 3 + 1]);
            const float gy = 0.5f * (rP[px * 3 + 1] - rM[px * 3 + 1]);
            jxx += gx * gx;
            jxy += gx * gy;
            jyy += gy * gy;
        }
    }
    const float trace = jxx + jyy;
    const float diff = jxx - jyy;
    const float disc = std::sqrt(diff * diff + 4.0f * jxy * jxy);
    const float l1 = 0.5f * (trace + disc);
    const float l2 = 0.5f * (trace - disc);

    // Gate coherency against flat-region sensor noise so smooth sky/skin remains isotropic
    const float rawCoh = (l1 - l2) / (l1 + l2 + 1e-6f);
    const float energyGate = l1 / (l1 + 8e-4f);
    coherency = std::max(0.0f, std::min(1.0f, rawCoh * energyGate));

    if (disc > 1e-8f) {
        const float vx = l1 - jyy;
        const float vy = jxy;
        const float len = std::sqrt(vx * vx + vy * vy);
        if (len > 1e-7f) {
            nx = vx / len;
            ny = vy / len;
        } else {
            nx = 1.0f;
            ny = 0.0f;
        }
    } else {
        nx = 1.0f;
        ny = 0.0f;
    }
}

// Bilinearly sample reference linear RGB at fractional 1x coordinate (fx, fy)
inline void sampleRefRgbBilinear(
        const std::vector<float>& refRgb,
        int W,
        int H,
        float fx,
        float fy,
        float& outR,
        float& outG,
        float& outB) {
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
    const float* p00 = refRgb.data() + (static_cast<size_t>(y0) * W + x0) * 3;
    const float* p10 = refRgb.data() + (static_cast<size_t>(y0) * W + x1) * 3;
    const float* p01 = refRgb.data() + (static_cast<size_t>(y1) * W + x0) * 3;
    const float* p11 = refRgb.data() + (static_cast<size_t>(y1) * W + x1) * 3;
    const float w00 = (1.0f - u) * (1.0f - v);
    const float w10 = u * (1.0f - v);
    const float w01 = (1.0f - u) * v;
    const float w11 = u * v;
    outR = w00 * p00[0] + w10 * p10[0] + w01 * p01[0] + w11 * p11[0];
    outG = w00 * p00[1] + w10 * p10[1] + w01 * p01[1] + w11 * p11[1];
    outB = w00 * p00[2] + w10 * p10[2] + w01 * p01[2] + w11 * p11[2];
}

// 4-tap Catmull-Rom cubic interpolation (sharp, zero bilinear blur!)
inline float catmullRom(float p0, float p1, float p2, float p3, float t) {
    const float t2 = t * t;
    const float t3 = t2 * t;
    return 0.5f * ((2.0f * p1)
                 + (-p0 + p2) * t
                 + (2.0f * p0 - 5.0f * p1 + 4.0f * p2 - p3) * t2
                 + (-p0 + 3.0f * p1 - 3.0f * p2 + p3) * t3);
}

// Sharp 4x4 Catmull-Rom same-phase Bayer sampling (for backward-compatible Bayer merge tests)
inline float sampleSamePhaseBicubic(
        const uint16_t* raw,
        int width,
        int height,
        float fx,
        float fy,
        int phaseX,
        int phaseY) {
    float u = (fx - static_cast<float>(phaseX)) * 0.5f;
    float v = (fy - static_cast<float>(phaseY)) * 0.5f;
    const int maxU = (width - 1 - phaseX) / 2;
    const int maxV = (height - 1 - phaseY) / 2;
    u = std::max(0.0f, std::min(static_cast<float>(maxU), u));
    v = std::max(0.0f, std::min(static_cast<float>(maxV), v));
    const int u1 = static_cast<int>(std::floor(u));
    const int v1 = static_cast<int>(std::floor(v));
    const float fu = u - static_cast<float>(u1);
    const float fv = v - static_cast<float>(v1);

    auto get = [&](int uu, int vv) -> float {
        uu = std::max(0, std::min(maxU, uu));
        vv = std::max(0, std::min(maxV, vv));
        return static_cast<float>(raw[static_cast<size_t>(vv * 2 + phaseY) * width + (uu * 2 + phaseX)]);
    };

    float rows[4];
    float minV = 1e9f, maxVal = -1e9f;
    for (int j = -1; j <= 2; ++j) {
        float s0 = get(u1 - 1, v1 + j);
        float s1 = get(u1 + 0, v1 + j);
        float s2 = get(u1 + 1, v1 + j);
        float s3 = get(u1 + 2, v1 + j);
        if (j == 0 || j == 1) {
            minV = std::min(minV, std::min(s1, s2));
            maxVal = std::max(maxVal, std::max(s1, s2));
        }
        rows[j + 1] = catmullRom(s0, s1, s2, s3, fu);
    }
    float res = catmullRom(rows[0], rows[1], rows[2], rows[3], fv);
    return std::max(minV, std::min(maxVal, res)); // anti-ringing clamp
}

} // namespace

// Mirrorless-Grade Strip-Based 2x Anisotropic EWA Super-Resolution + Dual-Exposure Linear RAW Fusion
// + Anti-Ringing 8-Tap Lanczos Supersampling (2x -> 1x):
//
// 1. Demosaics sharpest reference frame (0 EV) as anchor + structure tensor guide.
// 2. Streams image in 64-row strips (only ~14 MB shared RAM instead of 1.2 GB full 2x canvas!):
//    - Computes local 2x2 structure tensor (edge orientation & coherency) per pixel.
//    - Accumulates all 4 sub-pixels (2x grid) in registers per 1x pixel using Wronski Anisotropic EWA
//      kernels (sigma_perp = 0.28 px across edges, sigma_par = 0.62 px along edges, isotropic in flat areas).
//    - Performs true Linear Multi-Exposure RAW Fusion simultaneously: saturated 0 EV pixels smoothly
//      fade out above highlightClipKnee while -2 EV highlight-protection frames seamlessly fill in
//      2+ extra stops of unclipped linear highlight detail!
// 3. Downsamples each completed 2x strip back to 1x (4096x3072) via separable 8-tap Lanczos2 with
//    local anti-ringing clamping -> delivers true 3-channel RGB per pixel free of Bayer demosaic blur!
static void mergeMultiFrameSuperResRgbImpl(
        bool allowGpu,
        const std::vector<std::vector<uint16_t>>& frames,
        int refIndex,
        const std::vector<bool>& frameAccepted,
        const std::vector<MotionField>& motionFields,
        const UltraRawMetadata& meta,
        const PipelineConfig& cfg,
        std::vector<float>& outRgbLinear,
        const std::vector<float>* frameEvScales,
        const std::vector<float>* frameGyroMotion,
        bool* outUsedGpu) {
    if (outUsedGpu) *outUsedGpu = false;
    const int W = meta.width;
    const int H = meta.height;
    const size_t N = static_cast<size_t>(W) * H;
    const int numThreads = clampNumThreads(meta.numThreads);

    // 1. Demosaic sharpest reference frame (0 EV) cleanly as anchor & edge-direction guide
    std::vector<float> refBayerFloat(N);
    const auto& refRaw = frames[refIndex];
    parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const size_t row = static_cast<size_t>(y) * W;
            for (int x = 0; x < W; ++x) {
                refBayerFloat[row + x] = static_cast<float>(refRaw[row + x]);
            }
        }
    });

    std::vector<float> refRgb;
    demosaicBayerToLinearRgb(refBayerFloat, meta, refRgb);
    refBayerFloat.clear();
    refBayerFloat.shrink_to_fit();

    if (frames.size() <= 1) {
        outRgbLinear = std::move(refRgb);
        return;
    }

    // Precompute normalization & WB constants
    float invRange[4];
    for (int c = 0; c < 4; ++c) {
        invRange[c] = 1.0f / std::max(1.0f, meta.whiteLevel - meta.blackLevel[c]);
    }
    const float gAvg = std::max(1e-4f, 0.5f * (meta.wbGains[1] + meta.wbGains[2]));
    const float wb[4] = {
        meta.wbGains[0] / gAvg,
        meta.wbGains[1] / gAvg,
        meta.wbGains[2] / gAvg,
        meta.wbGains[3] / gAvg
    };

    // Collect compact list of accepted alternate frames + EV scales + gyro reliability weights
    const int numFrames = static_cast<int>(frames.size());
    std::vector<GpuAltFrameDesc> altFrames;
    altFrames.reserve(numFrames);
    bool hasHighlightFrames = false;
    bool hasBrightFrames = false;
    for (int f = 0; f < numFrames; ++f) {
        if (f == refIndex || !frameAccepted[f]) continue;
        float ev = (frameEvScales && f < static_cast<int>(frameEvScales->size()))
                ? std::max(0.2f, (*frameEvScales)[f]) : 1.0f;
        float gyro = (frameGyroMotion && f < static_cast<int>(frameGyroMotion->size()))
                ? std::max(0.0f, (*frameGyroMotion)[f]) : 0.0f;
        float gw = 1.0f / (1.0f + 3.0f * gyro * gyro);
        bool isHl = (ev >= 1.35f);
        if (isHl) hasHighlightFrames = true;
        if (ev <= 0.85f) hasBrightFrames = true;
        altFrames.push_back({f, ev, gw, isHl});
    }
    const int numAlt = static_cast<int>(altFrames.size());
    if (numAlt == 0) {
        outRgbLinear = std::move(refRgb);
        return;
    }

    // Compact 2x2 Bayer phase -> CFA/RGB LUT
    int phaseToCfa[4];
    int phaseToRgb[4];
    for (int py = 0; py < 2; ++py) {
        for (int px = 0; px < 2; ++px) {
            const int p = (py << 1) | px;
            phaseToCfa[p] = cfaChannel(px, py, meta.cfaPattern);
            phaseToRgb[p] = cfaToRgbChannel(phaseToCfa[p]);
        }
    }

    // Precompute 512-entry fast exp(-q) LUT for Mahalanobis squared distance q in [0, Q_MAX]
    constexpr int EXP_LUT_SIZE = 512;
    constexpr float Q_MAX = 4.5f;
    float expLut[EXP_LUT_SIZE + 1];
    const float expLutScale = static_cast<float>(EXP_LUT_SIZE) / Q_MAX;
    for (int i = 0; i <= EXP_LUT_SIZE; ++i) {
        const float q = (static_cast<float>(i) / static_cast<float>(EXP_LUT_SIZE)) * Q_MAX;
        expLut[i] = std::exp(-q);
    }

    // Precompute exact symmetric 8-tap Lanczos2 weights for 2x -> 1x centered supersampling
    // Offsets in 1x pixel units: {-1.75, -1.25, -0.75, -0.25, +0.25, +0.75, +1.25, +1.75}
    float lanczosK[8];
    float lanczosSum = 0.0f;
    for (int t = 0; t < 8; ++t) {
        const float d = (static_cast<float>(t) - 3.5f) * 0.5f;
        lanczosK[t] = lanczos2(d);
        lanczosSum += lanczosK[t];
    }
    for (int t = 0; t < 8; ++t) {
        lanczosK[t] /= lanczosSum;
    }

    // Hybrid GPU Acceleration: run strip-based 2x Anisotropic EWA SR + Dual-Exposure Linear Fusion
    // + Anti-Ringing Lanczos2 on Vulkan 1.1 Compute (Adreno 722) in full fp32 precision.
    // Automatically falls through to CPU below if Vulkan is unavailable or encounters any error.
    const int srScale = (cfg.zoomSrScale == 4 && W >= 16 && H >= 16) ? 4
                      : ((cfg.zoomSrScale == 2 && W >= 8 && H >= 8) ? 2 : 1);
    if (allowGpu && cfg.use2xAnisotropicSr
            && srScale == 1
            && !hasBrightFrames // the GPU shader models 0EV + -EV highlight frames only; a burst
                                // with +EV shadow frames is fused on the CPU
            && tryGpuMergeMultiFrameSuperResRgb(
                    frames, refIndex, refRgb, altFrames, hasHighlightFrames,
                    motionFields, meta, cfg, invRange, wb, lanczosK, outRgbLinear)) {
        if (outUsedGpu) *outUsedGpu = true;
        return;
    }

    const float tau = std::max(1.5f, cfg.ghostRejectSigma);
    const float isoSigma = std::max(0.32f, cfg.splatSigma);
    const float sigPerpMin = std::max(0.22f, cfg.anisoSigmaPerp);
    const float sigParMax = std::max(isoSigma, cfg.anisoSigmaPar);
    const float clipKnee = cfg.highlightClipKnee;
    const float clipCeil = cfg.highlightClipCeil;
    const bool use2x = cfg.use2xAnisotropicSr;
    const bool directSrRoi = use2x && (srScale == 2 || srScale == 4);
    const int outSubScale = directSrRoi ? srScale : (use2x ? 2 : 1);

    outRgbLinear.resize(N * 3);

    // Strip-based 2x Anisotropic EWA Super-Resolution + Lanczos2 Downsample:
    // Peak scratch memory is only ~14 MB (64+4 1x rows = 136 2x rows x 2W x 3 float)!
    // In directSrRoi mode (2x or 4x), we write the super-resolved center ROI directly into outRgbLinear (0 scratch!).
    const int STRIP_H = directSrRoi ? (H / srScale) : 64;
    const int W2 = W * 2;
    std::vector<float> strip2x;
    std::vector<float> horizTmp;
    if (use2x && !directSrRoi) {
        strip2x.resize(static_cast<size_t>((STRIP_H + 4) * 2) * W2 * 3);
        horizTmp.resize(static_cast<size_t>((STRIP_H + 4) * 2) * W * 3);
    }

    float subOffX[16], subOffY[16];
    const int subCount = outSubScale * outSubScale;
    for (int sy = 0; sy < outSubScale; ++sy) {
        const float oy = (static_cast<float>(sy) + 0.5f) / static_cast<float>(outSubScale) - 0.5f;
        for (int sx = 0; sx < outSubScale; ++sx) {
            const float ox = (static_cast<float>(sx) + 0.5f) / static_cast<float>(outSubScale) - 0.5f;
            subOffX[sy * outSubScale + sx] = ox;
            subOffY[sy * outSubScale + sx] = oy;
        }
    }

    const int roiW = directSrRoi ? (W / srScale) : W;
    const int roiH = directSrRoi ? (H / srScale) : H;
    const int roiX0 = directSrRoi ? ((W - roiW) / 2) : 0;
    const int roiX1 = roiX0 + roiW;
    const int roiY0 = directSrRoi ? ((H - roiH) / 2) : 0;
    const int roiY1 = roiY0 + roiH;

    for (int stripY0 = roiY0; stripY0 < roiY1; stripY0 += STRIP_H) {
        const int stripY1 = std::min(roiY1, stripY0 + STRIP_H);
        const int haloY0 = (use2x && !directSrRoi) ? std::max(0, stripY0 - 2) : stripY0;
        const int haloY1 = (use2x && !directSrRoi) ? std::min(H, stripY1 + 2) : stripY1;
        const int haloRows2x = (haloY1 - haloY0) * 2;

        // Pass 1: Parallel Anisotropic EWA Super-Resolution (2x or 4x) + Dual-Exposure Linear Fusion
        parallelFor(haloY0, haloY1, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                const size_t row = static_cast<size_t>(y) * W;
                float* dstRows[4] = {nullptr, nullptr, nullptr, nullptr};
                if (directSrRoi) {
                    const int outYBase = (y - roiY0) * outSubScale;
                    for (int sy = 0; sy < outSubScale; ++sy) {
                        dstRows[sy] = outRgbLinear.data() + static_cast<size_t>(outYBase + sy) * W * 3;
                    }
                } else if (use2x) {
                    const int localY2 = (y - haloY0) * 2;
                    dstRows[0] = strip2x.data() + static_cast<size_t>(localY2) * W2 * 3;
                    dstRows[1] = strip2x.data() + static_cast<size_t>(localY2 + 1) * W2 * 3;
                }

                for (int x = roiX0; x < roiX1; ++x) {
                    const size_t i3 = (row + x) * 3;
                    const float refArr[3] = {refRgb[i3 + 0], refRgb[i3 + 1], refRgb[i3 + 2]};

                    // Hoist LSC + WB + noise variance ONCE per 1x pixel
                    float lscWb[4];
                    for (int c = 0; c < 4; ++c) {
                        lscWb[c] = sampleLscFast(meta, x, y, c) * wb[c];
                    }
                    const float gLscWb = 0.5f * (lscWb[1] + lscWb[2]);
                    const float rgbLscWb[3] = {lscWb[0], gLscWb, lscWb[3]};
                    const float rgbNoiseS[3] = {
                        meta.noiseProfileS[0],
                        0.5f * (meta.noiseProfileS[1] + meta.noiseProfileS[2]),
                        meta.noiseProfileS[3]
                    };
                    const float rgbNoiseO[3] = {
                        meta.noiseProfileO[0],
                        0.5f * (meta.noiseProfileO[1] + meta.noiseProfileO[2]),
                        meta.noiseProfileO[3]
                    };
                    float invTauSigma2[3];
                    for (int c = 0; c < 3; ++c) {
                        const float sigLin = std::max(0.0f, refArr[c] / std::max(0.1f, rgbLscWb[c]));
                        const float normSigma = std::sqrt(std::max(1e-7f,
                                rgbNoiseS[c] * sigLin + rgbNoiseO[c])) * rgbLscWb[c] + 0.004f;
                        const float ts = tau * normSigma;
                        invTauSigma2[c] = 1.0f / (ts * ts);
                    }

                    // Per-channel reference clipping (Single-Channel Clipping Takeover).
                    // A bright sky's blue (or a green-clipped white) can be clipped in ONE channel
                    // while other channels are still fine. If we blend the 0EV base with the -EV
                    // frame there, that channel washes toward grey/white. So detect clipping per
                    // channel and hand only the clipped channel(s) over to the short-exposure frame.
                    float refChanClipW[3] = {0.0f, 0.0f, 0.0f};
                    float refRawNormMax = 0.0f;
                    if (hasHighlightFrames) {
                        const int refP = ((y & 1) << 1) | (x & 1);
                        const int refCfa = phaseToCfa[refP];
                        refRawNormMax = (static_cast<float>(refRaw[row + x]) - meta.blackLevel[refCfa]) * invRange[refCfa];
                        // Also inspect immediate 4-neighbors so clipped R/B/G highlights trigger seamlessly
                        const int xm1 = clampIdx(x - 1, W - 1), xp1 = clampIdx(x + 1, W - 1);
                        const int ym1 = clampIdx(y - 1, H - 1), yp1 = clampIdx(y + 1, H - 1);
                        const int nCoords[4][2] = {{xm1, y}, {xp1, y}, {x, ym1}, {x, yp1}};
                        for (int k = 0; k < 4; ++k) {
                            const int nxC = nCoords[k][0], nyC = nCoords[k][1];
                            const int np = ((nyC & 1) << 1) | (nxC & 1);
                            const int nc = phaseToCfa[np];
                            float nv = (static_cast<float>(refRaw[static_cast<size_t>(nyC) * W + nxC])
                                    - meta.blackLevel[nc]) * invRange[nc];
                            if (nv > refRawNormMax) refRawNormMax = nv;
                        }
                        // Per-RGB-channel saturation from the demosaiced reference anchor. Uses a
                        // knee/ceil slightly below the global one so takeover is decisive.
                        const float chanKnee = std::min(clipKnee, 0.82f);
                        const float chanCeil = std::min(clipCeil, 0.94f);
                        for (int c = 0; c < 3; ++c) {
                            refChanClipW[c] = smoothstep(chanKnee, chanCeil, refArr[c]);
                        }
                    }
                    const bool refNearClip = hasHighlightFrames && (refRawNormMax >= clipKnee);
                    const float refAnchorSatScale = hasHighlightFrames
                            ? (1.0f - 0.94f * smoothstep(clipKnee, clipCeil, refRawNormMax))
                            : 1.0f;

                    // Compute Anisotropic EWA structure tensor ONCE per 1x pixel
                    float nx = 1.0f, ny = 0.0f, coh = 0.0f;
                    if (use2x) {
                        computeLocalStructureTensor(refRgb, W, H, x, y, nx, ny, coh);
                    }
                    const float tx = -ny;
                    const float ty = nx;
                    const float sigPerp = isoSigma + coh * (sigPerpMin - isoSigma);
                    const float sigPar = isoSigma + coh * (sigParMax - isoSigma);
                    const float inv2SigPerp2 = 0.5f / (sigPerp * sigPerp);
                    const float inv2SigPar2 = 0.5f / (sigPar * sigPar);

                    // Initialize sub-pixels (1, 4, or 16) from reference anchor
                    float sR[16], wR[16], sG[16], wG[16], sB[16], wB[16];
                    const int refCfa = phaseToCfa[((y & 1) << 1) | (x & 1)];
                    const int refMeasRgb = cfaToRgbChannel(refCfa);

                    for (int k = 0; k < subCount; ++k) {
                        float ar = refArr[0], ag = refArr[1], ab = refArr[2];
                        if (use2x) {
                            sampleRefRgbBilinear(refRgb, W, H,
                                    static_cast<float>(x) + subOffX[k],
                                    static_cast<float>(y) + subOffY[k],
                                    ar, ag, ab);
                        }
                        const float bR = ((refMeasRgb == 0) ? 1.25f : 0.30f) * refAnchorSatScale;
                        const float bG = ((refMeasRgb == 1) ? 1.25f : 0.30f) * refAnchorSatScale;
                        const float bB = ((refMeasRgb == 2) ? 1.25f : 0.30f) * refAnchorSatScale;
                        sR[k] = ar * bR; wR[k] = bR;
                        sG[k] = ag * bG; wG[k] = bG;
                        sB[k] = ab * bB; wB[k] = bB;
                    }

                    // Splat reference frame's own raw 3x3 neighborhood into 2x sub-pixels so reference
                    // measured Bayer samples reinforce sub-pixel phase accuracy!
                    if (use2x && !refNearClip) {
                        const int yM = std::max(0, y - 1), yP = std::min(H - 1, y + 1);
                        const int xM = std::max(0, x - 1), xP = std::min(W - 1, x + 1);
                        for (int ay = yM; ay <= yP; ++ay) {
                            const size_t aRow = static_cast<size_t>(ay) * W;
                            const int pyShift = (ay & 1) << 1;
                            for (int ax = xM; ax <= xP; ++ax) {
                                const int p = pyShift | (ax & 1);
                                const int cfaCh = phaseToCfa[p];
                                const int rgbCh = phaseToRgb[p];
                                float v = (static_cast<float>(refRaw[aRow + ax]) - meta.blackLevel[cfaCh]) * invRange[cfaCh];
                                if (v < 0.0f) v = 0.0f;
                                const float normVal = v * lscWb[cfaCh];
                                const float diff = normVal - refArr[rgbCh];
                                const float r2 = (diff * diff) * invTauSigma2[rgbCh];
                                const float sampleGate = 1.0f / (1.0f + r2 * r2);

                                const float baseOx = static_cast<float>(ax - x);
                                const float baseOy = static_cast<float>(ay - y);
                                for (int k = 0; k < subCount; ++k) {
                                    const float ox = baseOx - subOffX[k];
                                    const float oy = baseOy - subOffY[k];
                                    const float dPerp = ox * nx + oy * ny;
                                    const float dPar = ox * tx + oy * ty;
                                    const float q = dPerp * dPerp * inv2SigPerp2 + dPar * dPar * inv2SigPar2;
                                    if (q >= Q_MAX) continue;
                                    const float w = expLut[static_cast<int>(q * expLutScale)] * sampleGate;
                                    if (rgbCh == 0) { sR[k] += w * normVal; wR[k] += w; }
                                    else if (rgbCh == 1) { sG[k] += w * normVal; wG[k] += w; }
                                    else { sB[k] += w * normVal; wB[k] += w; }
                                }
                            }
                        }
                    }

                    // Accumulate all accepted alternate frames (both 0 EV base frames & -2 EV highlight frames)
                    for (int ai = 0; ai < numAlt; ++ai) {
                        const GpuAltFrameDesc& af = altFrames[ai];
                        const int f = af.index;

                        // Skip -2 EV highlight frames in deep shadows (zero shadow noise injection!)
                        const float refLum = 0.2126f * refArr[0] + 0.7152f * refArr[1] + 0.0722f * refArr[2];
                        if (af.isHighlight && !refNearClip && refLum < 0.22f) {
                            continue;
                        }
                        // +EV bright shadow frames clip in highlights and white regions; the -EV
                        // frames own those. Only use the bright frames where shadows/midtones live.
                        // They are +1 EV, so anything above ~0.5 reference luminance is already
                        // near the bright frame's own clipping point (green clips first -> magenta),
                        // so exclude earlier than before.
                        const bool isBright = af.evScale <= 0.85f;
                        if (isBright && (refNearClip || refLum > 0.50f)) {
                            continue;
                        }

                        float dx = 0.0f, dy = 0.0f, tileConf = 1.0f;
                        sampleMotionBilinear(motionFields[f], x, y, dx, dy, tileConf);
                        if (tileConf < 0.08f) continue;

                        const float sx = static_cast<float>(x) + dx;
                        const float sy = static_cast<float>(y) + dy;
                        if (sx < 1.0f || sy < 1.0f || sx >= static_cast<float>(W - 2) || sy >= static_cast<float>(H - 2)) {
                            continue;
                        }

                        const int cx = static_cast<int>(sx + 0.5f);
                        const int cy = static_cast<int>(sy + 0.5f);
                        const uint16_t* altPtr = frames[f].data();
                        const float frameBaseW = tileConf * af.gyroWeight;

                        // Highlight-frame exposure validity weight: smooth ramp in upper midtones -> strong in highlights
                        float hlFrameWeight = 1.0f;
                        if (af.isHighlight) {
                            const float midRamp = 0.45f * smoothstep(0.22f, 0.72f, refLum);
                            const float clipRamp = 2.60f * smoothstep(clipKnee - 0.06f, clipCeil, refRawNormMax);
                            hlFrameWeight = midRamp + clipRamp;
                            if (hlFrameWeight < 0.02f) continue;
                        }

                        // +EV bright frames dominate in shadows/midtones and fade out as the
                        // reference brightens (they're for cleaner shadow data, not highlights).
                        float brightWeight = 1.0f;
                        if (isBright) {
                            brightWeight = 0.45f + 0.55f * (1.0f - smoothstep(0.10f, 0.50f, refLum));
                        }

                        // Inspect 3x3 Bayer neighborhood around (sx, sy) ONCE for all 4 sub-pixels!
                        for (int oyIdx = -1; oyIdx <= 1; ++oyIdx) {
                            const int ay = cy + oyIdx;
                            const float baseOy = static_cast<float>(ay) - sy;
                            if (baseOy * baseOy > 2.25f) continue;
                            const size_t aRow = static_cast<size_t>(ay) * W;
                            const int pyShift = (ay & 1) << 1;

                            for (int oxIdx = -1; oxIdx <= 1; ++oxIdx) {
                                const int ax = cx + oxIdx;
                                const float baseOx = static_cast<float>(ax) - sx;
                                if (baseOx * baseOx + baseOy * baseOy > 2.6f) continue;

                                const int p = pyShift | (ax & 1);
                                const int cfaCh = phaseToCfa[p];
                                const int rgbCh = phaseToRgb[p];

                                float v = (static_cast<float>(altPtr[aRow + ax]) - meta.blackLevel[cfaCh]) * invRange[cfaCh];
                                if (v < 0.0f) v = 0.0f;

                                // Base/bright frames fade out smoothly when clipped if -EV recovery
                                // frames exist. Bright (+EV) frames clip sooner (green first -> magenta),
                                // so use a lower knee for them to avoid injecting a purple cast.
                                float sampleSatW = 1.0f;
                                const float satKnee = isBright ? 0.70f : clipKnee;
                                if (!af.isHighlight && hasHighlightFrames && v > satKnee) {
                                    sampleSatW = 1.0f - 0.96f * smoothstep(satKnee, clipCeil, v);
                                    if (sampleSatW < 0.03f) continue;
                                }

                                const float normVal = v * lscWb[cfaCh] * af.evScale;
                                const float refVal = refArr[rgbCh];

                                // Strict noise-model outlier & ghost rejection (highlight-aware!)
                                float robustW;
                                if (af.isHighlight && refNearClip) {
                                    // Reference is clipped: unclipped -2 EV is expected to be >= refVal!
                                    // Reject only if a dark moving object occluded the bright highlight.
                                    if (normVal < refVal * 0.65f) {
                                        const float d = (refVal * 0.65f) - normVal;
                                        const float r2 = (d * d) * (invTauSigma2[rgbCh] / af.evScale);
                                        robustW = frameBaseW * hlFrameWeight / (1.0f + r2 * r2);
                                    } else {
                                        robustW = frameBaseW * hlFrameWeight;
                                    }
                                } else {
                                    const float diff = normVal - refVal;
                                    const float invSig = af.isHighlight
                                            ? (invTauSigma2[rgbCh] / af.evScale)
                                            : invTauSigma2[rgbCh];
                                    const float r2 = (diff * diff) * invSig;
                                    float w = (frameBaseW * sampleSatW * hlFrameWeight * brightWeight) / (1.0f + r2 * r2);
                                    // Single-Channel Clipping Takeover: for a clipped channel, hand it
                                    // over entirely to the short-exposure frame (keeps sky blue/colour
                                    // instead of blending the base's clipped channel toward grey).
                                    if (hasHighlightFrames && refChanClipW[rgbCh] > 0.0f) {
                                        if (af.isHighlight) {
                                            w *= refChanClipW[rgbCh]; // boost the -EV short frame
                                        } else {
                                            w *= (1.0f - refChanClipW[rgbCh]); // drop the clipped base
                                        }
                                    }
                                    robustW = w;
                                }
                                if (robustW < 0.01f) continue;

                                if (use2x) {
                                    for (int k = 0; k < subCount; ++k) {
                                        const float ox = baseOx - subOffX[k];
                                        const float oy = baseOy - subOffY[k];
                                        const float dPerp = ox * nx + oy * ny;
                                        const float dPar = ox * tx + oy * ty;
                                        const float q = dPerp * dPerp * inv2SigPerp2 + dPar * dPar * inv2SigPar2;
                                        if (q >= Q_MAX) continue;
                                        const float w = expLut[static_cast<int>(q * expLutScale)] * robustW;
                                        if (w < 0.004f) continue;
                                        if (rgbCh == 0) { sR[k] += w * normVal; wR[k] += w; }
                                        else if (rgbCh == 1) { sG[k] += w * normVal; wG[k] += w; }
                                        else { sB[k] += w * normVal; wB[k] += w; }
                                    }
                                } else {
                                    const float q = (baseOx * baseOx + baseOy * baseOy) * inv2SigPerp2;
                                    if (q >= Q_MAX) continue;
                                    const float w = expLut[static_cast<int>(q * expLutScale)] * robustW;
                                    if (rgbCh == 0) { sR[0] += w * normVal; wR[0] += w; }
                                    else if (rgbCh == 1) { sG[0] += w * normVal; wG[0] += w; }
                                    else { sB[0] += w * normVal; wB[0] += w; }
                                }
                            }
                        }
                    }

                    if (use2x) {
                        const int hxBase = (x - roiX0) * outSubScale;
                        for (int sy = 0; sy < outSubScale; ++sy) {
                            float* dstRow = dstRows[sy];
                            for (int sx = 0; sx < outSubScale; ++sx) {
                                const int k = sy * outSubScale + sx;
                                const int hx = hxBase + sx;
                                dstRow[hx * 3 + 0] = sR[k] / std::max(1e-5f, wR[k]);
                                dstRow[hx * 3 + 1] = sG[k] / std::max(1e-5f, wG[k]);
                                dstRow[hx * 3 + 2] = sB[k] / std::max(1e-5f, wB[k]);
                            }
                        }
                    } else {
                        outRgbLinear[i3 + 0] = sR[0] / std::max(1e-5f, wR[0]);
                        outRgbLinear[i3 + 1] = sG[0] / std::max(1e-5f, wG[0]);
                        outRgbLinear[i3 + 2] = sB[0] / std::max(1e-5f, wB[0]);
                    }
                }
            }
        });

        if (!use2x || directSrRoi) {
            continue;
        }

        // Pass 2A: Separable Horizontal 8-Tap Anti-Ringing Lanczos2 (2W -> W) on all halo rows of this strip
        parallelFor(0, haloRows2x, numThreads, [&](int hyBegin, int hyEnd) {
            for (int hy = hyBegin; hy < hyEnd; ++hy) {
                const float* srcRow = strip2x.data() + static_cast<size_t>(hy) * W2 * 3;
                float* dstRow = horizTmp.data() + static_cast<size_t>(hy) * W * 3;
                for (int x = 0; x < W; ++x) {
                    const int baseHx = x * 2;
                    float sumR = 0.0f, sumG = 0.0f, sumB = 0.0f;
                    // Local central 2-tap bounds for anti-ringing guard
                    const float* c0 = srcRow + static_cast<size_t>(baseHx) * 3;
                    const float* c1 = srcRow + static_cast<size_t>(baseHx + 1) * 3;
                    const float minR = std::min(c0[0], c1[0]), maxR = std::max(c0[0], c1[0]);
                    const float minG = std::min(c0[1], c1[1]), maxG = std::max(c0[1], c1[1]);
                    const float minB = std::min(c0[2], c1[2]), maxB = std::max(c0[2], c1[2]);

                    for (int t = 0; t < 8; ++t) {
                        const int hx = clampIdx(baseHx - 3 + t, W2 - 1);
                        const float k = lanczosK[t];
                        const float* sp = srcRow + static_cast<size_t>(hx) * 3;
                        sumR += k * sp[0];
                        sumG += k * sp[1];
                        sumB += k * sp[2];
                    }
                    // Allow tiny natural sharpening overshoot while preventing hard Lanczos ringing
                    const float padR = 0.08f * (maxR - minR) + 1e-4f;
                    const float padG = 0.08f * (maxG - minG) + 1e-4f;
                    const float padB = 0.08f * (maxB - minB) + 1e-4f;
                    dstRow[x * 3 + 0] = std::max(0.0f, std::max(minR - padR, std::min(maxR + padR, sumR)));
                    dstRow[x * 3 + 1] = std::max(0.0f, std::max(minG - padG, std::min(maxG + padG, sumG)));
                    dstRow[x * 3 + 2] = std::max(0.0f, std::max(minB - padB, std::min(maxB + padB, sumB)));
                }
            }
        });

        // Pass 2B: Separable Vertical 8-Tap Anti-Ringing Lanczos2 (2H -> H) directly into outRgbLinear
        parallelFor(stripY0, stripY1, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                const int baseHy = (y - haloY0) * 2;
                float* outRow = outRgbLinear.data() + static_cast<size_t>(y) * W * 3;
                const float* rows[8];
                for (int t = 0; t < 8; ++t) {
                    const int hy = clampIdx(baseHy - 3 + t, haloRows2x - 1);
                    rows[t] = horizTmp.data() + static_cast<size_t>(hy) * W * 3;
                }
                const float* cRow0 = rows[3];
                const float* cRow1 = rows[4];

                for (int x = 0; x < W; ++x) {
                    const size_t x3 = static_cast<size_t>(x) * 3;
                    float sumR = 0.0f, sumG = 0.0f, sumB = 0.0f;
                    for (int t = 0; t < 8; ++t) {
                        const float k = lanczosK[t];
                        const float* sp = rows[t] + x3;
                        sumR += k * sp[0];
                        sumG += k * sp[1];
                        sumB += k * sp[2];
                    }
                    const float minR = std::min(cRow0[x3 + 0], cRow1[x3 + 0]);
                    const float maxR = std::max(cRow0[x3 + 0], cRow1[x3 + 0]);
                    const float minG = std::min(cRow0[x3 + 1], cRow1[x3 + 1]);
                    const float maxG = std::max(cRow0[x3 + 1], cRow1[x3 + 1]);
                    const float minB = std::min(cRow0[x3 + 2], cRow1[x3 + 2]);
                    const float maxB = std::max(cRow0[x3 + 2], cRow1[x3 + 2]);
                    const float padR = 0.08f * (maxR - minR) + 1e-4f;
                    const float padG = 0.08f * (maxG - minG) + 1e-4f;
                    const float padB = 0.08f * (maxB - minB) + 1e-4f;

                    outRow[x3 + 0] = std::max(0.0f, std::max(minR - padR, std::min(maxR + padR, sumR)));
                    outRow[x3 + 1] = std::max(0.0f, std::max(minG - padG, std::min(maxG + padG, sumG)));
                    outRow[x3 + 2] = std::max(0.0f, std::max(minB - padB, std::min(maxB + padB, sumB)));
                }
            }
        });
    }
}

// Backward-compatible Bayer merge using sharp 4x4 Catmull-Rom same-phase resampling (for unit tests)
void mergeAlignedBayerFrames(
        const std::vector<std::vector<uint16_t>>& frames,
        int refIndex,
        const std::vector<MotionField>& motionFields,
        const UltraRawMetadata& meta,
        const PipelineConfig& cfg,
        std::vector<float>& outMergedBayer) {
    const int W = meta.width;
    const int H = meta.height;
    const size_t N = static_cast<size_t>(W) * H;
    outMergedBayer.resize(N);

    const auto& refRaw = frames[refIndex];
    if (frames.size() <= 1) {
        for (size_t i = 0; i < N; ++i) {
            outMergedBayer[i] = static_cast<float>(refRaw[i]);
        }
        return;
    }

    const int numThreads = clampNumThreads(meta.numThreads);
    const float tau = std::max(1.5f, cfg.ghostRejectSigma);

    float channelRange[4];
    for (int c = 0; c < 4; ++c) {
        channelRange[c] = std::max(1.0f, meta.whiteLevel - meta.blackLevel[c]);
    }

    parallelFor(0, H, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const int phaseY = y & 1;
            const size_t row = static_cast<size_t>(y) * W;
            for (int x = 0; x < W; ++x) {
                const int phaseX = x & 1;
                const int ch = cfaChannel(x, y, meta.cfaPattern);
                const float refVal = static_cast<float>(refRaw[row + x]);

                const float normSig = std::max(0.0f, (refVal - meta.blackLevel[ch]) / channelRange[ch]);
                const float normVar = meta.noiseProfileS[ch] * normSig + meta.noiseProfileO[ch];
                const float sigmaAdu = std::max(3.0f, std::sqrt(std::max(1e-8f, normVar)) * channelRange[ch]);
                const float invTauSigma = 1.0f / (tau * sigmaAdu);

                float weightedSum = refVal;
                float weightTotal = 1.0f;

                for (size_t f = 0; f < frames.size(); ++f) {
                    if (static_cast<int>(f) == refIndex) continue;

                    float dx = 0.0f, dy = 0.0f, tileConf = 1.0f;
                    sampleMotionBilinear(motionFields[f], x, y, dx, dy, tileConf);
                    if (tileConf < 0.08f) continue;

                    const float altVal = sampleSamePhaseBicubic(
                            frames[f].data(), W, H,
                            static_cast<float>(x) + dx,
                            static_cast<float>(y) + dy,
                            phaseX, phaseY);

                    const float diff = std::fabs(altVal - refVal);
                    const float r = diff * invTauSigma;
                    const float r2 = r * r;
                    const float w = tileConf / (1.0f + r2 * r2);

                    weightedSum += w * altVal;
                    weightTotal += w;
                }
                outMergedBayer[row + x] = weightedSum / weightTotal;
            }
        }
    });
}


static void dbgWriteHalf(const std::vector<float>& rgb, int W, int H, const std::string& path) {
    const int hw = W / 2, hh = H / 2;
    std::vector<float> half(static_cast<size_t>(hw) * hh * 3);
    for (int y = 0; y < hh; ++y)
        for (int x = 0; x < hw; ++x)
            for (int c = 0; c < 3; ++c) {
                const size_t a = (static_cast<size_t>(2 * y) * W + 2 * x) * 3 + c;
                const size_t b = a + static_cast<size_t>(W) * 3;
                half[(static_cast<size_t>(y) * hw + x) * 3 + c] = 0.25f * (rgb[a] + rgb[a + 3] + rgb[b] + rgb[b + 3]);
            }
    if (FILE* f = std::fopen(path.c_str(), "wb")) {
        const int32_t hdr[2] = {hw, hh};
        std::fwrite(hdr, sizeof(hdr), 1, f);
        std::fwrite(half.data(), sizeof(float), half.size(), f);
        std::fclose(f);
    }
}

void mergeMultiFrameSuperResRgb(
        const std::vector<std::vector<uint16_t>>& frames,
        int refIndex,
        const std::vector<bool>& frameAccepted,
        const std::vector<MotionField>& motionFields,
        const UltraRawMetadata& meta,
        const PipelineConfig& cfg,
        std::vector<float>& outRgbLinear,
        const std::vector<float>* frameEvScales,
        const std::vector<float>* frameGyroMotion,
        bool* outUsedGpu) {
    bool usedGpu = false;
    const auto t0 = std::chrono::steady_clock::now();
    mergeMultiFrameSuperResRgbImpl(true, frames, refIndex, frameAccepted, motionFields, meta, cfg,
            outRgbLinear, frameEvScales, frameGyroMotion, &usedGpu);
    if (outUsedGpu) *outUsedGpu = usedGpu;
    __android_log_print(ANDROID_LOG_INFO, "UltraRawNative", "MERGE_ONLY %s %.1fms", usedGpu ? "GPU" : "CPU",
            std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count());
    // Rear dumps: the merged sensor RGB, before the colour matrix clips it
    if (g_debugCapture && !g_debugDir.empty())
        dbgWriteHalf(outRgbLinear, meta.width, meta.height, g_debugDir + "/rear_merge_half.f32");
    // Debug A/B (files/debug_merge_ab + rear dumps): also fuse the same burst on the CPU, write both
    bool abFlag = false;
    if (usedGpu && g_debugCapture && !g_debugDir.empty()) {
        if (FILE* ff = std::fopen((g_debugDir + "/debug_merge_ab").c_str(), "rb")) { abFlag = true; std::fclose(ff); }
    }
    if (abFlag) {
        std::vector<float> cpuOut;
        mergeMultiFrameSuperResRgbImpl(false, frames, refIndex, frameAccepted, motionFields, meta, cfg,
                cpuOut, frameEvScales, frameGyroMotion, nullptr);
        if (cpuOut.size() == outRgbLinear.size()) {
            dbgWriteHalf(outRgbLinear, meta.width, meta.height, g_debugDir + "/rear_merge_gpu_half.f32");
            dbgWriteHalf(cpuOut, meta.width, meta.height, g_debugDir + "/rear_merge_cpu_half.f32");
        }
    }
}

} // namespace ultraraw
