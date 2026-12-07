#ifndef ULTRA_RAW_VULKAN_H
#define ULTRA_RAW_VULKAN_H

#include "ultra_raw_types.h"
#include <cstdint>
#include <vector>

namespace ultraraw {

struct GpuAltFrameDesc {
    int index = 0;
    float evScale = 1.0f;
    float gyroWeight = 1.0f;
    bool isHighlight = false;
};

// Returns active Vulkan GPU device name (e.g. "Adreno (TM) 722") or "CPU" if unavailable.
const char* getVulkanGpuDeviceName();

// GPU-accelerated strip-based 2x Anisotropic EWA Super-Resolution + Dual-Exposure Linear Fusion
// + Anti-Ringing 8-Tap Lanczos2 (2x -> 1x).
// Returns true on success (outRgbLinear filled); returns false on any Vulkan unavailability/error
// so the caller transparently falls back to CPU with zero wasted work.
bool tryGpuMergeMultiFrameSuperResRgb(
        const std::vector<std::vector<uint16_t>>& frames,
        int refIndex,
        const std::vector<float>& refRgb,
        const std::vector<GpuAltFrameDesc>& altFrames,
        bool hasHighlightFrames,
        const std::vector<MotionField>& motionFields,
        const UltraRawMetadata& meta,
        const PipelineConfig& cfg,
        const float invRange[4],
        const float wb[4],
        const float lanczosK[8],
        std::vector<float>& outRgbLinear);

// GPU-accelerated 6-iteration Spatially-Varying Radial Damped Richardson-Lucy optical deconvolution
// (5x5 center PSF -> 7x7 corner PSF) + strict local 3x3 [min, max] 0% halo overshoot clamp.
// Reads origY (W*H) and writes per-pixel luminance multiplier outScaleY (W*H).
// Returns true on success; returns false on any Vulkan unavailability/error for instant CPU fallback.
bool tryGpuRestoreOpticalEdgeAcuity(
        const std::vector<float>& origY,
        int width,
        int height,
        const UltraRawMetadata& meta,
        const PipelineConfig& cfg,
        std::vector<float>& outScaleY);

// GPU-accelerated 1/2-res 7x7 High-ISO Joint-Bilateral Luma+Chroma Denoise (Adreno 722 Vulkan 1.1):
// Single dispatch over half-res buffer (~15ms GPU vs ~1-2s CPU on high-ISO night photos).
bool tryGpuShadowCoarseDenoise(
        const std::vector<float>& Lh,
        const std::vector<float>& Crh,
        const std::vector<float>& Cbh,
        int wh,
        int hh,
        float inv2SigL2,
        float inv2SigC2,
        std::vector<float>& Lh2,
        std::vector<float>& Crh2,
        std::vector<float>& Cbh2);

// GPU-accelerated strip-based Shadow-Only 5x5 Bilateral Luma Denoise (Adreno 722 Vulkan 1.1):
// Strictly cleans dark pixels (lum < 0.26) in-place before shadow lift (~25ms vs ~600ms CPU).
bool tryGpuShadowLumaDenoise(
        std::vector<float>& srgbLin,
        std::vector<float>& logLuma,
        int width,
        int height,
        float sigmaLog,
        float maxBlend);

// GPU-accelerated strip-based Stage-6 Color Science & Tone Mapping (Adreno 722 Vulkan 1.1):
// Runs 3-scale 3D pop, shadow/night chroma denoise, filmic S-curve, all 5 film profiles,
// AgX highlight roll-off, and sRGB ARGB8888 packing in parallel compute workgroups.
bool tryGpuApplyToneMapAndColorScience(
        const std::vector<float>& srgbLin,
        const std::vector<float>& logLuma,
        const std::vector<float>& fineBlur,
        const std::vector<float>& l2, int w2, int h2,
        const std::vector<float>& l3, int w3, int h3,
        const std::vector<float>& l4, int w4, int h4,
        const std::vector<float>& l5, int w5, int h5,
        const std::vector<float>& chromaCr,
        const std::vector<float>& chromaCb,
        int width,
        int height,
        int colorProfile,
        bool useNightChroma,
        float ft,
        float lc,
        float gd,
        float cd,
        float comp,
        float highlightWhitePoint,
        float effectiveShadowLiftEv,
        float chromaCeiling,
        float chromaMaxBlend,
        const std::vector<float>& regionLumHalf,
        int wReg,
        int hReg,
        float extraShadowEv,
        std::vector<uint32_t>& outArgb8888);

} // namespace ultraraw

#endif // ULTRA_RAW_VULKAN_H
