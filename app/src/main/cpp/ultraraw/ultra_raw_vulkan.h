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

} // namespace ultraraw

#endif // ULTRA_RAW_VULKAN_H
