#ifndef ULTRA_RAW_TYPES_H
#define ULTRA_RAW_TYPES_H

#include <cstdint>
#include <vector>
#include <atomic>
#include <string>
#include <algorithm>
#include <thread>
#include <functional>

namespace ultraraw {

// Matches CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT
constexpr int CFA_RGGB = 0;
constexpr int CFA_GRBG = 1;
constexpr int CFA_GBRG = 2;
constexpr int CFA_BGGR = 3;

// Built-in Linear-RAW Color Science / Film Simulation Profiles
constexpr int COLOR_PROFILE_SONY_STANDARD  = 0;
constexpr int COLOR_PROFILE_CLASSIC_CHROME = 1;
constexpr int COLOR_PROFILE_RICH_WARM      = 2;
constexpr int COLOR_PROFILE_MONOCHROME     = 3;
constexpr int COLOR_PROFILE_A6000_VIVID    = 4;
constexpr int COLOR_PROFILE_ZEISS          = 5;
// Bright, colourful "smartphone HDR" look calibrated to iPhone 16 reference photos
constexpr int COLOR_PROFILE_IPHONE         = 6;
constexpr int COLOR_PROFILE_VIVID          = 7;

struct UltraRawMetadata {
    int width = 0;
    int height = 0;
    int cfaPattern = CFA_RGGB;
    float blackLevel[4] = {64.0f, 64.0f, 64.0f, 64.0f}; // R, Gr, Gb, B
    float whiteLevel = 1023.0f;
    float wbGains[4] = {1.0f, 1.0f, 1.0f, 1.0f};        // R, Gr, Gb, B (normalized to G=1)
    float sensorToSrgb[9] = {                           // 3x3 row-major linear camera RGB -> linear sRGB
        1.0f, 0.0f, 0.0f,
        0.0f, 1.0f, 0.0f,
        0.0f, 0.0f, 1.0f
    };
    // Noise model per CFA channel: variance = S * max(x - black, 0) + O (in normalized [0, 1] units)
    float noiseProfileS[4] = {1e-4f, 1e-4f, 1e-4f, 1e-4f};
    float noiseProfileO[4] = {1e-6f, 1e-6f, 1e-6f, 1e-6f};
    // Optional lens shading map (4 channels per grid cell: R, G_even, G_odd, B)
    int lscWidth = 0;
    int lscHeight = 0;
    std::vector<float> lscMap;
    int iso = 100;
    int64_t exposureTimeNs = 10000000LL;
    float postRawSensitivityBoost = 1.0f; // Camera2 CONTROL_POST_RAW_SENSITIVITY_BOOST / 100.0f
    int numThreads = 6; // 4-6 threads on Snapdragon 7 Gen 4
};

struct MotionField {
    int tilesX = 0;
    int tilesY = 0;
    int tileSizeFull = 32; // tile size in full-resolution Bayer pixels
    std::vector<float> dx; // sub-pixel shift in full-res Bayer pixels (alt(x+dx, y+dy) ~= ref(x, y))
    std::vector<float> dy; // sub-pixel shift in full-res Bayer pixels
    std::vector<float> confidence; // [0..1] per-tile alignment reliability (0 = occluded/misaligned)
    bool valid = true;
};

struct StageTimingsMs {
    double refSelectMs = 0.0;
    double alignMs = 0.0;
    double mergeMs = 0.0;
    double caMs = 0.0;
    double edgeRestoreMs = 0.0;
    double toneMapMs = 0.0;
    double totalMs = 0.0;
    int refFrameIndex = 0;
    int mergedFrames = 0;
    int highlightFrames = 0;
    int rejectedBlurryFrames = 0;
    float caShiftPxR = 0.0f;
    float caShiftPxB = 0.0f;
    bool srUsedGpu = false;
    bool rlUsedGpu = false;
    bool toneUsedGpu = false;
};

struct PipelineConfig {
    // Reject alternate base frames whose sharpness < minSharpnessRatio * bestFrameSharpness
    float minSharpnessRatio = 0.80f;
    // Gyro angular velocity (rad/s) threshold for down-weighting / rejecting handheld shake frames
    float gyroRejectRadPerSec = 0.55f;
    // Strict robustness / ghost & misalignment rejection threshold on noise sigma
    float ghostRejectSigma = 2.4f;
    // Wronski Anisotropic EWA Super-Resolution kernel parameters (in 1x Bayer pixel units)
    bool use2xAnisotropicSr = true;
    float splatSigma = 0.38f;         // tighter isotropic kernel radius for crisp 100% zoom detail
    float anisoSigmaPerp = 0.24f;     // razor-tight radius perpendicular to crisp edges
    float anisoSigmaPar = 0.56f;      // smooth radius parallel to edges (eliminates jaggies)
    // Dual-exposure linear RAW fusion (highlight protection knee for 0 EV vs -2 EV frames)
    float highlightClipKnee = 0.80f;
    float highlightClipCeil = 0.96f;
    // Auto-estimated sub-pixel radial Lateral Chromatic Aberration correction (max px at corner)
    float caCorrectionMaxPx = 1.6f;
    // Spatially-varying radial Damped Richardson-Lucy optical deconvolution (center -> corner)
    int rlIterations = 7;
    float rlSigmaCenter = 0.86f;
    float rlSigmaCorner = 1.32f;
    float rlDampStrength = 0.68f;
    // Natural Mirrorless (Sony A6000) tone curve: clean optical detail without HDR clarity crunch
    float dehazeStrength = 0.12f;
    float fineTextureStrength = 0.15f;
    float localContrastStrength = 0.06f;
    float globalDepthStrength = 0.03f;
    float colorDepthStrength = 0.18f;
    // Silky highlight shoulder + grounded daylight middle gray + true optical shadow depth
    float highlightCompression = 0.68f;
    float exposureBoost = 0.96f;
    float targetMidtoneLinear = 0.125f;
    float shadowRecoveryStrength = 0.12f;
    // Natural HDR (multi-exposure +EV shadow frames): brighter midtone anchor, relaxed
    // highlight-headroom gain cap and no midday pull-down. Off for normal Ultra Detail.
    bool naturalHdr = false;
    // Extra halo-free regional shadow lift (EV) on top of the profile's own tone; 0 = off.
    // Used by the rear iPhone look, which is Sony Standard colour + slightly brighter dark areas.
    float extraShadowEv = 0.0f;
    // Global exposure offset (EV) on top of the auto exposure, highlight-capped. Vivid only.
    float extraExposureEv = 0.0f;
    // Burst taken with the longer dark-scene exposure: digital gain makes up for what is still missing.
    bool darkScene = false;
    bool balanceMixedLight = false; // rear Vivid only
    float daylight = 0.0f;          // see daylightStrength(); rear Vivid with automatic exposure only
    float doorway = 0.0f;           // see doorwayStrength(); daylight is at least this
    float headroom = 1.0f; // how far above 1 the merged frames stay unclipped: exposure of the normal over the shortest frame
    bool grainProofAlign = false;   // dim scenes: see robustMotion()
    // Filmic highlight shoulder white point (linear scene radiance mapped to near-white).
    // Larger = longer shoulder so bright HDR skies keep gradation instead of flattening.
    float highlightWhitePoint = 3.8f;
    // Active color science / film simulation profile (COLOR_PROFILE_*)
    int colorProfile = COLOR_PROFILE_SONY_STANDARD;
    // Zoom-Aware EWA Super-Resolution ROI scale:
    //   1 = normal full-frame 1x (2x SR -> Lanczos2 downsample on Vulkan GPU)
    //   2 = center 1/2 ROI directly at 2x EWA SR -> W x H (for 2x, 10x)
    //   4 = center 1/4 ROI directly at 4x EWA SR -> W x H (for 20x, 50x: 4x more real sub-pixels!)
    int zoomSrScale = 1;
};

// Returns CFA channel index: 0=R, 1=Gr, 2=Gb, 3=B for Bayer pixel (x, y)
inline int cfaChannel(int x, int y, int cfaPattern) {
    const int p = ((y & 1) << 1) | (x & 1); // 0:(0,0) 1:(1,0) 2:(0,1) 3:(1,1)
    switch (cfaPattern) {
        case CFA_RGGB: {
            static constexpr int lut[4] = {0, 1, 2, 3};
            return lut[p];
        }
        case CFA_GRBG: {
            static constexpr int lut[4] = {1, 0, 3, 2};
            return lut[p];
        }
        case CFA_GBRG: {
            static constexpr int lut[4] = {2, 3, 0, 1};
            return lut[p];
        }
        case CFA_BGGR: {
            static constexpr int lut[4] = {3, 2, 1, 0};
            return lut[p];
        }
        default: {
            static constexpr int lut[4] = {0, 1, 2, 3};
            return lut[p];
        }
    }
}

// Map CFA channel (0=R, 1=Gr, 2=Gb, 3=B) to RGB plane index (0=R, 1=G, 2=B)
inline int cfaToRgbChannel(int cfaCh) {
    return (cfaCh == 0) ? 0 : ((cfaCh == 3) ? 2 : 1);
}

inline int clampNumThreads(int requested) {
    int hw = static_cast<int>(std::thread::hardware_concurrency());
    if (hw <= 0) hw = 4;
    // All cores: a photo has to be saved within seconds, and parallelFor() hands the slow cores less work
    int target = requested > 0 ? requested : hw;
    return std::max(1, std::min(8, target));
}

// Lightweight parallel-for over [begin, end) using at most numThreads worker threads
inline void parallelFor(int begin, int end, int numThreads, const std::function<void(int, int)>& fn) {
    const int count = end - begin;
    if (count <= 0) return;
    const int threads = std::max(1, std::min(numThreads, count));
    if (threads == 1) {
        fn(begin, end);
        return;
    }
    // Many small pieces, taken as each core gets free: the slow cores would hold up equal shares.
    const int piece = std::max(1, count / (threads * 6));
    std::atomic<int> next{begin};
    const auto work = [&]() {
        for (int b = next.fetch_add(piece); b < end; b = next.fetch_add(piece)) fn(b, std::min(end, b + piece));
    };
    std::vector<std::thread> workers;
    workers.reserve(threads - 1);
    for (int t = 1; t < threads; ++t) workers.emplace_back(work);
    work();
    for (auto& w : workers) w.join();
}

// Core pipeline stage declarations
int selectSharpestReferenceFrame(
        const std::vector<std::vector<uint16_t>>& frames,
        int width,
        int height,
        int cfaPattern,
        int numThreads,
        std::vector<double>* outScores = nullptr,
        const std::vector<float>* frameEvScales = nullptr,
        const std::vector<float>* frameGyroMotion = nullptr,
        int zoomSrScale = 1);

// One frame prepared for alignment: green at full size and its 1/2, 1/4 and 1/8 pyramid.
struct AlignPlanes {
    std::vector<float> full;
    std::vector<int16_t> half, quarter, eighth;
};
AlignPlanes buildAlignPlanes(const std::vector<uint16_t>& raw, int width, int height, int cfaPattern, int numThreads,
        float evScale, float blackLevelG, float whiteLevel);

void alignFrameCoarseToFine(
        const AlignPlanes& ref,
        const std::vector<uint16_t>& altRaw,
        int width,
        int height,
        int cfaPattern,
        int numThreads,
        MotionField& outField,
        float altEvScale = 1.0f,
        float blackLevelG = 64.0f,
        float whiteLevel = 1023.0f,
        bool grainProof = false);

// High-precision Hamilton-Adams + iterative residual color-difference demosaicing on normalized Bayer
// Dark scenes are merged with the black level lowered by kDarkPedestalAdu, so noise below black is
// averaged instead of clipped (clipping lifts R/B through white balance and turns shadows purple).
// This takes the pedestal out again and makes the noise around black colourless.
constexpr float kDarkPedestalAdu = 20.0f;
void removeDarkPedestal(std::vector<float>& rgbLinear, const UltraRawMetadata& meta);

// Dim scenes lit by a warm lamp next to a cool screen: moves the white balance of the merged sensor RGB half way
// to the lamp and takes out stray light under the shadows. Returns the strength used (0 = image untouched).
float balanceMixedLight(std::vector<float>& rgbLinear, const UltraRawMetadata& meta);

void demosaicBayerToLinearRgb(
        const std::vector<float>& mergedBayer,
        const UltraRawMetadata& meta,
        std::vector<float>& outRgbLinear);

// Strip-based 2x Anisotropic EWA Super-Resolution + Dual-Exposure Linear RAW Fusion -> Lanczos Supersampling
void mergeMultiFrameSuperResRgb(
        const std::vector<std::vector<uint16_t>>& frames,
        int refIndex,
        const std::vector<bool>& frameAccepted,
        const std::vector<MotionField>& motionFields,
        const UltraRawMetadata& meta,
        const PipelineConfig& cfg,
        std::vector<float>& outRgbLinear,
        const std::vector<float>* frameEvScales = nullptr,
        const std::vector<float>* frameGyroMotion = nullptr,
        bool* outUsedGpu = nullptr);

// Backward-compatible Bayer-domain robust merge (kept for unit testing & verification)
void mergeAlignedBayerFrames(
        const std::vector<std::vector<uint16_t>>& frames,
        int refIndex,
        const std::vector<MotionField>& motionFields,
        const UltraRawMetadata& meta,
        const PipelineConfig& cfg,
        std::vector<float>& outMergedBayer);

// Auto-estimated sub-pixel radial Lateral Chromatic Aberration correction (aligns R & B to G)
void correctLateralChromaticAberration(
        std::vector<float>& rgbLinear,
        int width,
        int height,
        const UltraRawMetadata& meta,
        const PipelineConfig& cfg,
        float* outCornerShiftR = nullptr,
        float* outCornerShiftB = nullptr);

// Spatially-varying radial Damped Richardson-Lucy deconvolution (center -> corner) with 0% halo clamp
void restoreOpticalEdgeAcuity(
        std::vector<float>& rgbLinear,
        int width,
        int height,
        const UltraRawMetadata& meta,
        const PipelineConfig& cfg,
        bool* outUsedGpu = nullptr);

// DNG CCM + optical micro-dehaze + 3-scale 3D pop + shadow chroma clean + AgX/filmic mirrorless color
// Debug-only stage capture (enabled from Java when files/debug_rear exists): the image right after the
// sensor CCM (plain exposure-normalised sRGB, no tone curve) and right before the colour profile.
extern bool g_debugCapture;
extern std::vector<uint32_t> g_dbgCcm;
extern std::vector<uint32_t> g_dbgPreColor;
extern std::string g_debugDir; // where the pre-tone linear dump (rear_lin_half.f32) is written

void applyColorScienceAndToneMap(
        const std::vector<float>& rgbLinear,
        const UltraRawMetadata& meta,
        const PipelineConfig& cfg,
        std::vector<uint32_t>& outArgb8888,
        bool* outUsedGpu = nullptr);

// Export 12-frame merged, super-resolved, CA/RL-corrected linear RGB as a 16-bit Linear DNG (DNG 1.4)
bool writeLinearDng16(
        const char* outputPath,
        const std::vector<float>& rgbLinear,
        const UltraRawMetadata& meta,
        int orientationDegrees,
        const char* make,
        const char* model,
        const char* dateTimeOriginal,
        float focalLengthMm,
        float fNumber);

} // namespace ultraraw

#endif // ULTRA_RAW_TYPES_H
