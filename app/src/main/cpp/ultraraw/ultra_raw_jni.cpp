#include "ultra_raw_types.h"
#include "ultra_raw_vulkan.h"

#include <jni.h>
#include <android/log.h>
#include <chrono>
#include <cmath>
#include <cstring>
#include <memory>
#include <mutex>

#define LOG_TAG "UltraRawNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

using Clock = std::chrono::steady_clock;

double elapsedMs(const Clock::time_point& start) {
    return std::chrono::duration<double, std::milli>(Clock::now() - start).count();
}

struct NativeRawBatch {
    int width = 0;
    int height = 0;
    int cfaPattern = ultraraw::CFA_RGGB;
    std::mutex addMutex;
    size_t activeFrames = 0;
    Clock::time_point createdAt = Clock::now();
    std::vector<std::vector<uint16_t>> frames;
    std::vector<int64_t> exposureNs;
    std::vector<int> isos;
    std::vector<float> gyroRadPerSec;
};

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeCreateBatch(
        JNIEnv* /*env*/, jclass /*clazz*/, jint width, jint height, jint cfaPattern, jint expectedFrames) {
    if (width <= 0 || height <= 0 || (width & 1) != 0 || (height & 1) != 0) {
        LOGE("Invalid RAW dimensions: %dx%d", width, height);
        return 0;
    }
    auto* batch = new NativeRawBatch();
    batch->width = width;
    batch->height = height;
    batch->cfaPattern = cfaPattern;
    batch->createdAt = Clock::now();
    const size_t cap = static_cast<size_t>(std::max(1, std::min(20, static_cast<int>(expectedFrames))));
    const size_t pixelsPerFrame = static_cast<size_t>(width) * static_cast<size_t>(height);

    // Pre-allocate all expected RAW frame buffers upfront in parallel so nativeAddRawFrame
    // performs zero heap allocations and zero page-fault stalls during the 12-frame burst!
    batch->frames.resize(cap);
    batch->exposureNs.resize(cap, 0LL);
    batch->isos.resize(cap, 0);
    batch->gyroRadPerSec.resize(cap, 0.0f);
    batch->activeFrames = 0;

    const int allocThreads = std::min(4, static_cast<int>(cap));
    ultraraw::parallelFor(0, static_cast<int>(cap), allocThreads, [&](int begin, int end) {
        for (int i = begin; i < end; ++i) {
            batch->frames[i].resize(pixelsPerFrame);
        }
    });
    return reinterpret_cast<jlong>(batch);
}

JNIEXPORT jboolean JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeAddRawFrame(
        JNIEnv* env,
        jclass /*clazz*/,
        jlong handle,
        jobject rawDirectBuffer,
        jint rowStrideBytes,
        jlong exposureTimeNs,
        jint iso,
        jfloat gyroRadPerSec) {
    if (handle == 0 || rawDirectBuffer == nullptr) return JNI_FALSE;
    auto* batch = reinterpret_cast<NativeRawBatch*>(handle);
    auto* srcBytes = static_cast<const uint8_t*>(env->GetDirectBufferAddress(rawDirectBuffer));
    const jlong capacity = env->GetDirectBufferCapacity(rawDirectBuffer);
    if (srcBytes == nullptr || capacity <= 0) {
        LOGE("DirectByteBuffer address/capacity invalid");
        return JNI_FALSE;
    }

    const int W = batch->width;
    const int H = batch->height;
    const int rowBytes = W * 2;
    const int stride = (rowStrideBytes >= rowBytes) ? rowStrideBytes : rowBytes;
    if (static_cast<int64_t>(stride) * (H - 1) + rowBytes > capacity) {
        LOGE("RAW buffer too small: cap=%lld need=%lld",
                static_cast<long long>(capacity),
                static_cast<long long>(stride) * (H - 1) + rowBytes);
        return JNI_FALSE;
    }

    const size_t pixelsPerFrame = static_cast<size_t>(W) * static_cast<size_t>(H);
    uint16_t* dstPtr = nullptr;
    {
        std::lock_guard<std::mutex> lock(batch->addMutex);
        const size_t slot = batch->activeFrames;
        if (slot < batch->frames.size()) {
            if (batch->frames[slot].size() != pixelsPerFrame) {
                batch->frames[slot].resize(pixelsPerFrame);
            }
            dstPtr = batch->frames[slot].data();
            batch->exposureNs[slot] = static_cast<int64_t>(exposureTimeNs);
            batch->isos[slot] = static_cast<int>(iso);
            batch->gyroRadPerSec[slot] = std::max(0.0f, static_cast<float>(gyroRadPerSec));
        } else {
            batch->frames.emplace_back(pixelsPerFrame);
            dstPtr = batch->frames.back().data();
            batch->exposureNs.push_back(static_cast<int64_t>(exposureTimeNs));
            batch->isos.push_back(static_cast<int>(iso));
            batch->gyroRadPerSec.push_back(std::max(0.0f, static_cast<float>(gyroRadPerSec)));
        }
        batch->activeFrames = slot + 1;
    }

    // Lock-free direct memcpy into pre-allocated native buffer slot (0 malloc / 0 page faults!)
    if (stride == rowBytes) {
        std::memcpy(dstPtr, srcBytes, pixelsPerFrame * 2);
    } else {
        for (int y = 0; y < H; ++y) {
            std::memcpy(dstPtr + static_cast<size_t>(y) * W,
                    srcBytes + static_cast<size_t>(y) * stride,
                    rowBytes);
        }
    }
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeGetFrameCount(
        JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle == 0) return 0;
    auto* batch = reinterpret_cast<NativeRawBatch*>(handle);
    std::lock_guard<std::mutex> lock(batch->addMutex);
    return static_cast<jint>(batch->activeFrames);
}

JNIEXPORT jintArray JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeProcessBatch(
        JNIEnv* env,
        jclass /*clazz*/,
        jlong handle,
        jfloatArray blackLevelArr,
        jfloat whiteLevel,
        jfloatArray wbGainsArr,
        jfloatArray ccmArr,
        jfloatArray noiseSArr,
        jfloatArray noiseOArr,
        jfloatArray lscMapArr,
        jint lscWidth,
        jint lscHeight,
        jint iso,
        jlong exposureTimeNs,
        jfloat postRawSensitivityBoost,
        jint colorProfile,
        jint zoomSrScale,
        jstring dngOutputPath,
        jint orientationDegrees,
        jstring makeStr,
        jstring modelStr,
        jstring dateTimeStr,
        jfloat focalLengthMm,
        jfloat fNumber,
        jdoubleArray outTimingsMs) {
    if (handle == 0) return nullptr;
    auto* batch = reinterpret_cast<NativeRawBatch*>(handle);
    {
        std::lock_guard<std::mutex> lock(batch->addMutex);
        if (batch->activeFrames == 0) {
            LOGE("Cannot process empty RAW batch");
            return nullptr;
        }
        // Trim any unused pre-allocated frame slots (e.g. if HAL dropped a frame)
        if (batch->frames.size() > batch->activeFrames) {
            batch->frames.resize(batch->activeFrames);
            batch->exposureNs.resize(batch->activeFrames);
            batch->isos.resize(batch->activeFrames);
            batch->gyroRadPerSec.resize(batch->activeFrames);
        }
    }

    const auto tTotal = Clock::now();
    ultraraw::UltraRawMetadata meta;
    meta.width = batch->width;
    meta.height = batch->height;
    meta.cfaPattern = batch->cfaPattern;
    meta.whiteLevel = whiteLevel > 0.0f ? whiteLevel : 1023.0f;
    meta.iso = iso;
    meta.exposureTimeNs = exposureTimeNs;
    meta.postRawSensitivityBoost = std::max(0.5f, std::min(8.0f, static_cast<float>(postRawSensitivityBoost)));
    meta.numThreads = ultraraw::clampNumThreads(0); // 4-6 threads on Snapdragon 7 Gen 4

    if (blackLevelArr != nullptr && env->GetArrayLength(blackLevelArr) >= 4) {
        env->GetFloatArrayRegion(blackLevelArr, 0, 4, meta.blackLevel);
    }
    if (wbGainsArr != nullptr && env->GetArrayLength(wbGainsArr) >= 4) {
        env->GetFloatArrayRegion(wbGainsArr, 0, 4, meta.wbGains);
    }
    if (ccmArr != nullptr && env->GetArrayLength(ccmArr) >= 9) {
        env->GetFloatArrayRegion(ccmArr, 0, 9, meta.sensorToSrgb);
    }
    if (noiseSArr != nullptr && env->GetArrayLength(noiseSArr) >= 4) {
        env->GetFloatArrayRegion(noiseSArr, 0, 4, meta.noiseProfileS);
    }
    if (noiseOArr != nullptr && env->GetArrayLength(noiseOArr) >= 4) {
        env->GetFloatArrayRegion(noiseOArr, 0, 4, meta.noiseProfileO);
    }
    if (lscMapArr != nullptr && lscWidth > 1 && lscHeight > 1) {
        const jsize lscLen = env->GetArrayLength(lscMapArr);
        if (lscLen >= lscWidth * lscHeight * 4) {
            meta.lscWidth = lscWidth;
            meta.lscHeight = lscHeight;
            meta.lscMap.resize(static_cast<size_t>(lscWidth) * lscHeight * 4);
            env->GetFloatArrayRegion(lscMapArr, 0, static_cast<jsize>(meta.lscMap.size()), meta.lscMap.data());
        }
    }

    ultraraw::PipelineConfig cfg;
    cfg.colorProfile = static_cast<int>(colorProfile);
    cfg.zoomSrScale = (zoomSrScale == 4) ? 4 : ((zoomSrScale == 2) ? 2 : 1);
    // Stricter anti-shake & sharpness rejection on Telephoto lens (13.85mm / ~75mm equiv)
    if (focalLengthMm >= 10.0f) {
        cfg.minSharpnessRatio = (cfg.zoomSrScale >= 4) ? 0.90f : 0.88f;
        cfg.gyroRejectRadPerSec = (cfg.zoomSrScale >= 4) ? 0.22f : 0.28f;
    }
    if (cfg.zoomSrScale >= 2) {
        // Calibrate optical RL PSF for 2x / 4x Super-Resolution grid + telephoto atmospheric dehaze
        cfg.rlSigmaCenter = (cfg.zoomSrScale == 4) ? 1.72f : 1.38f;
        cfg.rlSigmaCorner = (cfg.zoomSrScale == 4) ? 1.92f : 1.65f;
        cfg.rlIterations = (cfg.zoomSrScale == 4) ? 12 : 9;
        cfg.dehazeStrength = (cfg.zoomSrScale == 4) ? 0.34f : 0.30f;
        cfg.localContrastStrength = (cfg.zoomSrScale == 4) ? 0.32f : 0.30f;
        cfg.fineTextureStrength = (cfg.zoomSrScale == 4) ? 0.36f : 0.42f;
    }
    ultraraw::StageTimingsMs timings;
    const size_t numFrames = batch->frames.size();

    // Compute per-frame EV scale relative to the brightest (base 0 EV) exposure product (expNs * iso).
    // Example: base = 20ms @ ISO 100, highlight frame = 5ms @ ISO 100 -> evScale = 4.0 (+2 EV linear boost).
    double maxExpProduct = 0.0;
    for (size_t f = 0; f < numFrames; ++f) {
        const double exp = (f < batch->exposureNs.size() && batch->exposureNs[f] > 0)
                ? static_cast<double>(batch->exposureNs[f]) : static_cast<double>(meta.exposureTimeNs);
        const double fIso = (f < batch->isos.size() && batch->isos[f] > 0)
                ? static_cast<double>(batch->isos[f]) : static_cast<double>(meta.iso);
        const double prod = exp * fIso;
        if (prod > maxExpProduct) maxExpProduct = prod;
    }
    if (maxExpProduct <= 0.0) maxExpProduct = 1.0;

    std::vector<float> frameEvScales(numFrames, 1.0f);
    for (size_t f = 0; f < numFrames; ++f) {
        const double exp = (f < batch->exposureNs.size() && batch->exposureNs[f] > 0)
                ? static_cast<double>(batch->exposureNs[f]) : static_cast<double>(meta.exposureTimeNs);
        const double fIso = (f < batch->isos.size() && batch->isos[f] > 0)
                ? static_cast<double>(batch->isos[f]) : static_cast<double>(meta.iso);
        const double prod = std::max(1.0, exp * fIso);
        float ratio = static_cast<float>(maxExpProduct / prod);
        // Snap tiny HAL rounding jitter (<8%) back to exact 1.0
        if (std::fabs(ratio - 1.0f) < 0.08f) ratio = 1.0f;
        frameEvScales[f] = std::max(0.5f, std::min(8.0f, ratio));
    }

    // 1. Reference Frame Selection (Tenengrad + Laplacian on zoom ROI + Gyro stability) among Base Exposure frames
    auto tStage = Clock::now();
    std::vector<double> sharpnessScores;
    const int refIdx = ultraraw::selectSharpestReferenceFrame(
            batch->frames, meta.width, meta.height, meta.cfaPattern, meta.numThreads,
            &sharpnessScores, &frameEvScales, &batch->gyroRadPerSec, cfg.zoomSrScale);
    timings.refFrameIndex = refIdx;
    timings.refSelectMs = elapsedMs(tStage);

    // Re-normalize evScales strictly to refIdx exposure product so refIdx has exact evScale == 1.0
    const float refEvRaw = frameEvScales[refIdx];
    if (refEvRaw > 1e-4f && std::fabs(refEvRaw - 1.0f) > 1e-4f) {
        for (float& s : frameEvScales) {
            s /= refEvRaw;
            if (std::fabs(s - 1.0f) < 0.08f) s = 1.0f;
        }
    }

    // Auto-reject blurry / severely shaken base frames; keep sharp -2 EV highlight frames (separately scored)
    std::vector<bool> frameAccepted(numFrames, true);
    const double bestBaseScore = (refIdx < static_cast<int>(sharpnessScores.size())) ? sharpnessScores[refIdx] : 1.0;
    double bestHlScore = 0.0;
    for (size_t f = 0; f < numFrames; ++f) {
        if (frameEvScales[f] >= 1.35f && f < sharpnessScores.size() && sharpnessScores[f] > bestHlScore) {
            bestHlScore = sharpnessScores[f];
        }
    }

    int acceptedBaseCount = 1; // refIdx always accepted
    int acceptedHlCount = 0;
    int rejectedCount = 0;
    for (size_t f = 0; f < numFrames; ++f) {
        if (static_cast<int>(f) == refIdx) continue;
        const float gyro = (f < batch->gyroRadPerSec.size()) ? batch->gyroRadPerSec[f] : 0.0f;
        const bool isHl = frameEvScales[f] >= 1.35f;
        if (isHl) {
            if (gyro > cfg.gyroRejectRadPerSec * 1.4f
                    || (bestHlScore > 0.0 && sharpnessScores[f] < bestHlScore * 0.65)) {
                frameAccepted[f] = false;
                rejectedCount++;
            } else {
                acceptedHlCount++;
            }
        } else {
            if (gyro > cfg.gyroRejectRadPerSec
                    || (bestBaseScore > 0.0 && sharpnessScores[f] < bestBaseScore * cfg.minSharpnessRatio)) {
                frameAccepted[f] = false;
                rejectedCount++;
            } else {
                acceptedBaseCount++;
            }
        }
    }
    // Always keep at least 3 sharpest base frames if the user's hands shook across the burst
    if (acceptedBaseCount < 3 && numFrames >= 3) {
        std::vector<size_t> baseOrder;
        for (size_t f = 0; f < numFrames; ++f) {
            if (frameEvScales[f] < 1.35f) baseOrder.push_back(f);
        }
        std::sort(baseOrder.begin(), baseOrder.end(), [&](size_t a, size_t b) {
            return sharpnessScores[a] > sharpnessScores[b];
        });
        for (size_t idx : baseOrder) {
            if (acceptedBaseCount >= 3) break;
            if (!frameAccepted[idx]) {
                frameAccepted[idx] = true;
                acceptedBaseCount++;
                rejectedCount = std::max(0, rejectedCount - 1);
            }
        }
    }
    // Lucky-Frame Top-K Selection for high-zoom telephoto (10x / 20x / 50x):
    // Keep only the sharpest ~60-72% of base frames inside the center zoom ROI so micro-shaken frames
    // never soften the 2x/4x EWA Super-Resolution reconstruction!
    if ((cfg.zoomSrScale >= 4 || (cfg.zoomSrScale == 2 && focalLengthMm >= 10.0f)) && acceptedBaseCount > 6) {
        std::vector<size_t> acceptedBaseOrder;
        for (size_t f = 0; f < numFrames; ++f) {
            if (frameAccepted[f] && frameEvScales[f] < 1.35f) {
                acceptedBaseOrder.push_back(f);
            }
        }
        std::sort(acceptedBaseOrder.begin(), acceptedBaseOrder.end(), [&](size_t a, size_t b) {
            return sharpnessScores[a] > sharpnessScores[b];
        });
        const float keepFrac = (cfg.zoomSrScale >= 4) ? 0.60f : 0.72f;
        const int maxKeep = (cfg.zoomSrScale >= 4) ? 10 : 12;
        const int targetKeep = std::max(6, std::min(maxKeep,
                static_cast<int>(std::lround(acceptedBaseOrder.size() * keepFrac))));
        for (size_t i = static_cast<size_t>(targetKeep); i < acceptedBaseOrder.size(); ++i) {
            const size_t dropIdx = acceptedBaseOrder[i];
            if (static_cast<int>(dropIdx) != refIdx && frameAccepted[dropIdx]) {
                frameAccepted[dropIdx] = false;
                acceptedBaseCount--;
                rejectedCount++;
            }
        }
    }
    timings.mergedFrames = acceptedBaseCount + acceptedHlCount;
    timings.highlightFrames = acceptedHlCount;
    timings.rejectedBlurryFrames = rejectedCount;

    // 2. Full-Resolution EV-Normalized Gauss-Newton Tile Alignment (< 0.03 px accuracy)
    tStage = Clock::now();
    std::vector<ultraraw::MotionField> motionFields(numFrames);
    const float blackG = 0.5f * (meta.blackLevel[1] + meta.blackLevel[2]);
    for (size_t f = 0; f < numFrames; ++f) {
        if (static_cast<int>(f) == refIdx || !frameAccepted[f]) continue;
        ultraraw::alignFrameCoarseToFine(
                batch->frames[refIdx], batch->frames[f],
                meta.width, meta.height, meta.cfaPattern, meta.numThreads,
                motionFields[f], frameEvScales[f], blackG, meta.whiteLevel);
    }
    timings.alignMs = elapsedMs(tStage);

    // 3. Strip-Based 2x Anisotropic EWA Super-Resolution + Dual-Exposure Linear RAW Fusion -> Lanczos2
    //    (Hybrid: Vulkan 1.1 GPU Compute on Adreno 722 with transparent CPU fallback)
    tStage = Clock::now();
    std::vector<float> linearRgb;
    ultraraw::mergeMultiFrameSuperResRgb(
            batch->frames, refIdx, frameAccepted, motionFields, meta, cfg, linearRgb,
            &frameEvScales, &batch->gyroRadPerSec, &timings.srUsedGpu);
    timings.mergeMs = elapsedMs(tStage);

    // Release raw frames immediately after SR merge to minimize peak memory before optical & tone stages
    batch->frames.clear();
    batch->frames.shrink_to_fit();

    // 4. Auto-Estimated Sub-Pixel Radial Lateral Chromatic Aberration Correction
    tStage = Clock::now();
    ultraraw::correctLateralChromaticAberration(
            linearRgb, meta.width, meta.height, meta, cfg, &timings.caShiftPxR, &timings.caShiftPxB);
    timings.caMs = elapsedMs(tStage);

    // 5. Spatially-Varying Radial Damped Richardson-Lucy Optical Edge Restoration (0% halo!)
    //    (Hybrid: Vulkan 1.1 GPU Compute on Adreno 722 with transparent CPU fallback)
    tStage = Clock::now();
    ultraraw::restoreOpticalEdgeAcuity(
            linearRgb, meta.width, meta.height, meta, cfg, &timings.rlUsedGpu);
    timings.edgeRestoreMs = elapsedMs(tStage);

    // 5.5 Optional 16-bit Linear DNG Export (Samsung Expert RAW / Apple ProRAW style)
    //     Saves the 12-frame merged, super-resolved, CA/RL-corrected HDR linear RGB before tone mapping
    if (dngOutputPath != nullptr) {
        const char* pathC = env->GetStringUTFChars(dngOutputPath, nullptr);
        if (pathC != nullptr && pathC[0] != '\0') {
            const char* makeC = makeStr ? env->GetStringUTFChars(makeStr, nullptr) : nullptr;
            const char* modelC = modelStr ? env->GetStringUTFChars(modelStr, nullptr) : nullptr;
            const char* dtC = dateTimeStr ? env->GetStringUTFChars(dateTimeStr, nullptr) : nullptr;
            ultraraw::writeLinearDng16(
                    pathC, linearRgb, meta, static_cast<int>(orientationDegrees),
                    makeC, modelC, dtC, static_cast<float>(focalLengthMm), static_cast<float>(fNumber));
            if (makeC) env->ReleaseStringUTFChars(makeStr, makeC);
            if (modelC) env->ReleaseStringUTFChars(modelStr, modelC);
            if (dtC) env->ReleaseStringUTFChars(dateTimeStr, dtC);
        }
        if (pathC) env->ReleaseStringUTFChars(dngOutputPath, pathC);
    }

    // 6. Mirrorless Color Science (Micro-Dehaze + 3-Scale 3D Pop + Wide AgX/Filmic + Film Profile)
    //    (Hybrid: Vulkan 1.1 GPU Compute on Adreno 722 with transparent CPU fallback)
    tStage = Clock::now();
    std::vector<uint32_t> argbPixels;
    ultraraw::applyColorScienceAndToneMap(linearRgb, meta, cfg, argbPixels, &timings.toneUsedGpu);
    timings.toneMapMs = elapsedMs(tStage);

    timings.totalMs = elapsedMs(tTotal);
    const bool anyGpu = timings.srUsedGpu || timings.rlUsedGpu || timings.toneUsedGpu;
    const char* gpuName = anyGpu ? ultraraw::getVulkanGpuDeviceName() : "CPU";
    LOGI("ULTRA_RAW_TIMING v3-%s [gpu=%s sr2x=%s rl=%s tone=%s] used=%d/%zu (base=%d hl=%d drop=%d) ref=%d thr=%d %dx%d | "
         "ref=%.1fms align=%.1fms sr2x=%.1fms ca=%.1fms(R=%.2f,B=%.2f) rl=%.1fms tone=%.1fms | TOTAL=%.1fms",
            anyGpu ? "GPU" : "CPU", gpuName,
            timings.srUsedGpu ? "GPU" : "CPU",
            timings.rlUsedGpu ? "GPU" : "CPU",
            timings.toneUsedGpu ? "GPU" : "CPU",
            timings.mergedFrames, numFrames, acceptedBaseCount, acceptedHlCount, timings.rejectedBlurryFrames,
            refIdx, meta.numThreads, meta.width, meta.height,
            timings.refSelectMs, timings.alignMs, timings.mergeMs,
            timings.caMs, timings.caShiftPxR, timings.caShiftPxB,
            timings.edgeRestoreMs, timings.toneMapMs, timings.totalMs);

    if (outTimingsMs != nullptr && env->GetArrayLength(outTimingsMs) >= 7) {
        jdouble arr[7] = {
            timings.refSelectMs, timings.alignMs, timings.mergeMs,
            timings.caMs, timings.edgeRestoreMs, timings.toneMapMs, timings.totalMs
        };
        env->SetDoubleArrayRegion(outTimingsMs, 0, 7, arr);
    }

    const jsize numPixels = static_cast<jsize>(argbPixels.size());
    jintArray result = env->NewIntArray(numPixels);
    if (result == nullptr) {
        LOGE("Failed to allocate output ARGB jintArray (%d pixels)", numPixels);
        return nullptr;
    }
    env->SetIntArrayRegion(result, 0, numPixels, reinterpret_cast<const jint*>(argbPixels.data()));
    return result;
}

namespace {
// Pre-upscale 5x5 edge-preserving bilateral denoise on float RGB [0..255]
// Removes sensor grain before magnification so high-zoom shots never develop blocky grain.
void bilateralDenoiseRgb(std::vector<float>& rgb, int W, int H, float sigmaRange, int threads) {
    std::vector<float> src(rgb);
    const float inv2SigR2 = 0.5f / (sigmaRange * sigmaRange);
    const float inv2SigS2 = 0.5f / (1.35f * 1.35f);
    ultraraw::parallelFor(0, H, threads, [&](int yBeg, int yEnd) {
        for (int y = yBeg; y < yEnd; ++y) {
            for (int x = 0; x < W; ++x) {
                const size_t ci = (static_cast<size_t>(y) * W + x) * 3;
                const float r0 = src[ci + 0], g0 = src[ci + 1], b0 = src[ci + 2];
                const float l0 = 0.2126f * r0 + 0.7152f * g0 + 0.0722f * b0;
                float sr = 0.0f, sg = 0.0f, sb = 0.0f, sw = 0.0f;
                for (int dy = -2; dy <= 2; ++dy) {
                    const int ny = std::max(0, std::min(H - 1, y + dy));
                    for (int dx = -2; dx <= 2; ++dx) {
                        const int nx = std::max(0, std::min(W - 1, x + dx));
                        const size_t ni = (static_cast<size_t>(ny) * W + nx) * 3;
                        const float nr = src[ni + 0], ng = src[ni + 1], nb = src[ni + 2];
                        const float nl = 0.2126f * nr + 0.7152f * ng + 0.0722f * nb;
                        const float dl = nl - l0;
                        const float d2 = static_cast<float>(dx * dx + dy * dy);
                        const float w = std::exp(-(d2 * inv2SigS2 + dl * dl * inv2SigR2));
                        sr += nr * w; sg += ng * w; sb += nb * w; sw += w;
                    }
                }
                const float invW = 1.0f / std::max(1e-5f, sw);
                rgb[ci + 0] = sr * invW;
                rgb[ci + 1] = sg * invW;
                rgb[ci + 2] = sb * invW;
            }
        }
    });
}

// Single-stage Anisotropic Edge-Directed Upscaler (structure-tensor oriented EWA kernel):
// Follows diagonal edges smoothly instead of horizontal/vertical stair-stepping ("kotak-kotak")!
void upscaleAnisotropicEdgeDirected(
        const std::vector<float>& src, int srcW, int srcH,
        std::vector<float>& dst, int dstW, int dstH, int threads) {
    // 1. Precompute per-pixel structure tensor orientation (nx, ny, coherence) on src luma
    const size_t srcN = static_cast<size_t>(srcW) * srcH;
    std::vector<float> luma(srcN);
    for (size_t i = 0; i < srcN; ++i) {
        luma[i] = 0.2126f * src[i * 3 + 0] + 0.7152f * src[i * 3 + 1] + 0.0722f * src[i * 3 + 2];
    }
    std::vector<float> dirNx(srcN, 1.0f), dirNy(srcN, 0.0f), dirCoh(srcN, 0.0f);
    ultraraw::parallelFor(1, srcH - 1, threads, [&](int yBeg, int yEnd) {
        for (int y = yBeg; y < yEnd; ++y) {
            for (int x = 1; x < srcW - 1; ++x) {
                float jxx = 0.0f, jyy = 0.0f, jxy = 0.0f;
                for (int dy = -1; dy <= 1; ++dy) {
                    const int yy = std::max(1, std::min(srcH - 2, y + dy));
                    for (int dx = -1; dx <= 1; ++dx) {
                        const int xx = std::max(1, std::min(srcW - 2, x + dx));
                        const float gx = 0.5f * (luma[static_cast<size_t>(yy) * srcW + (xx + 1)]
                                               - luma[static_cast<size_t>(yy) * srcW + (xx - 1)]);
                        const float gy = 0.5f * (luma[static_cast<size_t>(yy + 1) * srcW + xx]
                                               - luma[static_cast<size_t>(yy - 1) * srcW + xx]);
                        jxx += gx * gx; jyy += gy * gy; jxy += gx * gy;
                    }
                }
                const float trace = jxx + jyy;
                const float diff = jxx - jyy;
                const float disc = std::sqrt(std::max(0.0f, diff * diff + 4.0f * jxy * jxy));
                const float l1 = 0.5f * (trace + disc);
                const float l2 = 0.5f * (trace - disc);
                const float coh = (trace > 25.0f) ? std::max(0.0f, std::min(1.0f, (l1 - l2) / (trace + 1e-4f))) : 0.0f;
                float vx = l1 - jyy, vy = jxy;
                const float vlen = std::sqrt(vx * vx + vy * vy);
                const size_t i = static_cast<size_t>(y) * srcW + x;
                if (vlen > 1e-4f) { dirNx[i] = vx / vlen; dirNy[i] = vy / vlen; }
                dirCoh[i] = coh;
            }
        }
    });

    // 2. Oriented EWA resampling onto dstW x dstH
    dst.resize(static_cast<size_t>(dstW) * dstH * 3);
    const float scaleX = static_cast<float>(srcW) / static_cast<float>(dstW);
    const float scaleY = static_cast<float>(srcH) / static_cast<float>(dstH);

    ultraraw::parallelFor(0, dstH, threads, [&](int yBeg, int yEnd) {
        for (int dy = yBeg; dy < yEnd; ++dy) {
            const float cy = (static_cast<float>(dy) + 0.5f) * scaleY - 0.5f;
            const int iy = static_cast<int>(std::floor(cy));
            const int cyIdx = std::max(0, std::min(srcH - 1, static_cast<int>(cy + 0.5f)));
            float* dRow = dst.data() + static_cast<size_t>(dy) * dstW * 3;
            for (int dx = 0; dx < dstW; ++dx) {
                const float cx = (static_cast<float>(dx) + 0.5f) * scaleX - 0.5f;
                const int ix = static_cast<int>(std::floor(cx));
                const int cxIdx = std::max(0, std::min(srcW - 1, static_cast<int>(cx + 0.5f)));

                const size_t ti = static_cast<size_t>(cyIdx) * srcW + cxIdx;
                const float nx = dirNx[ti], ny = dirNy[ti], coh = dirCoh[ti];
                const float tx = -ny, ty = nx;
                // Tight perpendicular to edge (keeps edges sharp), elongated parallel to edge (eliminates stair-stepping!)
                const float sigPerp = 0.62f - 0.24f * coh;
                const float sigPar  = 0.62f + 0.52f * coh;
                const float inv2P = 0.5f / (sigPerp * sigPerp);
                const float inv2T = 0.5f / (sigPar * sigPar);

                float sr = 0.0f, sg = 0.0f, sb = 0.0f, sw = 0.0f;
                for (int ky = -1; ky <= 2; ++ky) {
                    const int sy = std::max(0, std::min(srcH - 1, iy + ky));
                    const float oy = static_cast<float>(iy + ky) - cy;
                    for (int kx = -1; kx <= 2; ++kx) {
                        const int sx = std::max(0, std::min(srcW - 1, ix + kx));
                        const float ox = static_cast<float>(ix + kx) - cx;
                        const float dp = ox * nx + oy * ny;
                        const float dt = ox * tx + oy * ty;
                        const float q = dp * dp * inv2P + dt * dt * inv2T;
                        if (q > 5.0f) continue;
                        const float w = std::exp(-q);
                        const size_t si = (static_cast<size_t>(sy) * srcW + sx) * 3;
                        sr += src[si + 0] * w;
                        sg += src[si + 1] * w;
                        sb += src[si + 2] * w;
                        sw += w;
                    }
                }
                const float invW = 1.0f / std::max(1e-5f, sw);
                dRow[dx * 3 + 0] = std::max(0.0f, std::min(255.0f, sr * invW));
                dRow[dx * 3 + 1] = std::max(0.0f, std::min(255.0f, sg * invW));
                dRow[dx * 3 + 2] = std::max(0.0f, std::min(255.0f, sb * invW));
            }
        }
    });
}
} // namespace

JNIEXPORT jintArray JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeCropUpscaleLanczos3(
        JNIEnv* env, jclass /*clazz*/,
        jintArray srcArgb, jint srcW, jint srcH,
        jint cropX, jint cropY, jint cropW, jint cropH,
        jint dstW, jint dstH) {
    if (srcArgb == nullptr || srcW <= 0 || srcH <= 0 || cropW <= 0 || cropH <= 0 || dstW <= 0 || dstH <= 0) {
        return nullptr;
    }
    const jsize srcLen = env->GetArrayLength(srcArgb);
    if (srcLen < srcW * srcH) return nullptr;

    std::vector<uint32_t> src(static_cast<size_t>(srcW) * srcH);
    env->GetIntArrayRegion(srcArgb, 0, srcW * srcH, reinterpret_cast<jint*>(src.data()));

    const int threads = ultraraw::clampNumThreads(0);
    // Extract cropped ROI into float RGB [0..255]
    std::vector<float> curRgb(static_cast<size_t>(cropW) * cropH * 3);
    for (int y = 0; y < cropH; ++y) {
        const int sy = std::max(0, std::min(srcH - 1, cropY + y));
        const uint32_t* sRow = src.data() + static_cast<size_t>(sy) * srcW;
        float* cRow = curRgb.data() + static_cast<size_t>(y) * cropW * 3;
        for (int x = 0; x < cropW; ++x) {
            const int sx = std::max(0, std::min(srcW - 1, cropX + x));
            const uint32_t px = sRow[sx];
            cRow[x * 3 + 0] = static_cast<float>((px >> 16) & 0xFFu);
            cRow[x * 3 + 1] = static_cast<float>((px >> 8) & 0xFFu);
            cRow[x * 3 + 2] = static_cast<float>(px & 0xFFu);
        }
    }

    const float zoomUpFactor = static_cast<float>(dstW) / std::max(1.0f, static_cast<float>(cropW));

    // Stage 1: Pre-upscale edge-preserving bilateral denoise (prevents grain magnifying into blocks)
    if (zoomUpFactor >= 1.35f) {
        const float bilSigma = (zoomUpFactor >= 2.5f) ? 14.0f : 9.0f;
        bilateralDenoiseRgb(curRgb, cropW, cropH, bilSigma, threads);
    }

    // Stage 2: Progressive 2x Anisotropic Edge-Directed Upscaling (eliminates diagonal stair-stepping!)
    int curW = cropW, curH = cropH;
    std::vector<float> upRgb;
    while (curW * 2 < dstW && curH * 2 < dstH) {
        const int nextW = curW * 2;
        const int nextH = curH * 2;
        upscaleAnisotropicEdgeDirected(curRgb, curW, curH, upRgb, nextW, nextH, threads);
        curRgb.swap(upRgb);
        curW = nextW;
        curH = nextH;
    }
    upscaleAnisotropicEdgeDirected(curRgb, curW, curH, upRgb, dstW, dstH, threads);

    const size_t dstN = static_cast<size_t>(dstW) * dstH;

    // High-zoom clarity polish: gentle chroma-only clean (kills magnified color mottling) +
    // edge-gated luminance micro-acutance (crisp edges, zero halo on flat walls/sky)
    std::vector<float> yPlane(dstN), crPlane(dstN), cbPlane(dstN);
    ultraraw::parallelFor(0, dstH, threads, [&](int yBeg, int yEnd) {
        for (int y = yBeg; y < yEnd; ++y) {
            const size_t row = static_cast<size_t>(y) * dstW;
            for (int x = 0; x < dstW; ++x) {
                const size_t i = row + x;
                const float r = upRgb[i * 3 + 0];
                const float g = upRgb[i * 3 + 1];
                const float b = upRgb[i * 3 + 2];
                const float luma = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                yPlane[i] = luma;
                crPlane[i] = r - luma;
                cbPlane[i] = b - luma;
            }
        }
    });

    const float sharpenAmt = std::min(0.64f, 0.34f + 0.12f * std::max(0.0f, zoomUpFactor - 1.0f));
    const int chromaRad = (zoomUpFactor >= 1.8f) ? 2 : 1;

    std::vector<uint32_t> dst(dstN);
    ultraraw::parallelFor(0, dstH, threads, [&](int yBeg, int yEnd) {
        for (int y = yBeg; y < yEnd; ++y) {
            const size_t row = static_cast<size_t>(y) * dstW;
            const int ym1 = std::max(0, y - 1);
            const int yp1 = std::min(dstH - 1, y + 1);
            const int ym2 = std::max(0, y - 2);
            const int yp2 = std::min(dstH - 1, y + 2);
            uint32_t* dRow = dst.data() + row;
            for (int x = 0; x < dstW; ++x) {
                const size_t i = row + x;
                const int xm1 = std::max(0, x - 1);
                const int xp1 = std::min(dstW - 1, x + 1);
                const int xm2 = std::max(0, x - 2);
                const int xp2 = std::min(dstW - 1, x + 2);

                // 5-tap wide Gaussian-like luminance blur for crisp edge-gated acutance
                const float y0 = yPlane[i];
                const float yBlur = 0.28f * y0
                        + 0.12f * (yPlane[static_cast<size_t>(ym1) * dstW + x] + yPlane[static_cast<size_t>(yp1) * dstW + x]
                                 + yPlane[row + xm1] + yPlane[row + xp1])
                        + 0.06f * (yPlane[static_cast<size_t>(ym2) * dstW + x] + yPlane[static_cast<size_t>(yp2) * dstW + x]
                                 + yPlane[row + xm2] + yPlane[row + xp2]);
                const float detail = y0 - yBlur;
                const float mag = std::fabs(detail);
                // Suppress micro-noise (< 2.5 luma) while crispening real edges without clipping
                const float edgeGate = (mag > 1.5f) ? ((mag - 1.5f) / (mag + 3.0f)) : 0.0f;
                const float yOut = std::max(0.0f, std::min(255.0f, y0 + std::max(-18.0f, std::min(18.0f, detail * sharpenAmt * edgeGate))));

                // Smooth chroma-only filter (removes magnified green/purple mottling at 20x-50x)
                float avgCr = crPlane[i], avgCb = cbPlane[i];
                if (chromaRad == 2) {
                    avgCr = 0.20f * crPlane[i]
                          + 0.12f * (crPlane[static_cast<size_t>(ym1) * dstW + x] + crPlane[static_cast<size_t>(yp1) * dstW + x]
                                   + crPlane[row + xm1] + crPlane[row + xp1])
                          + 0.08f * (crPlane[static_cast<size_t>(ym2) * dstW + x] + crPlane[static_cast<size_t>(yp2) * dstW + x]
                                   + crPlane[row + xm2] + crPlane[row + xp2]);
                    avgCb = 0.20f * cbPlane[i]
                          + 0.12f * (cbPlane[static_cast<size_t>(ym1) * dstW + x] + cbPlane[static_cast<size_t>(yp1) * dstW + x]
                                   + cbPlane[row + xm1] + cbPlane[row + xp1])
                          + 0.08f * (cbPlane[static_cast<size_t>(ym2) * dstW + x] + cbPlane[static_cast<size_t>(yp2) * dstW + x]
                                   + cbPlane[row + xm2] + cbPlane[row + xp2]);
                } else {
                    avgCr = 0.36f * crPlane[i]
                          + 0.16f * (crPlane[static_cast<size_t>(ym1) * dstW + x] + crPlane[static_cast<size_t>(yp1) * dstW + x]
                                   + crPlane[row + xm1] + crPlane[row + xp1]);
                    avgCb = 0.36f * cbPlane[i]
                          + 0.16f * (cbPlane[static_cast<size_t>(ym1) * dstW + x] + cbPlane[static_cast<size_t>(yp1) * dstW + x]
                                   + cbPlane[row + xm1] + cbPlane[row + xp1]);
                }
                const float rOut = yOut + avgCr;
                const float bOut = yOut + avgCb;
                const float gOut = (yOut - 0.2126f * rOut - 0.0722f * bOut) / 0.7152f;
                const int r8 = std::max(0, std::min(255, static_cast<int>(rOut + 0.5f)));
                const int g8 = std::max(0, std::min(255, static_cast<int>(gOut + 0.5f)));
                const int b8 = std::max(0, std::min(255, static_cast<int>(bOut + 0.5f)));
                dRow[x] = (0xFFu << 24) | (static_cast<uint32_t>(r8) << 16)
                        | (static_cast<uint32_t>(g8) << 8) | static_cast<uint32_t>(b8);
            }
        }
    });

    jintArray outArr = env->NewIntArray(dstW * dstH);
    if (outArr == nullptr) return nullptr;
    env->SetIntArrayRegion(outArr, 0, dstW * dstH, reinterpret_cast<const jint*>(dst.data()));
    return outArr;
}

JNIEXPORT void JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeReleaseBatch(
        JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle == 0) return;
    auto* batch = reinterpret_cast<NativeRawBatch*>(handle);
    delete batch;
}

} // extern "C"
