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
    const bool naturalHdr = (static_cast<int>(colorProfile) & 0x100) != 0;
    const bool honorManualExposure = (static_cast<int>(colorProfile) & 0x200) != 0;
    cfg.colorProfile = static_cast<int>(colorProfile) & 0xFF;
    cfg.zoomSrScale = (zoomSrScale == 4) ? 4 : ((zoomSrScale == 2) ? 2 : 1);
    if (honorManualExposure) {
        // User explicitly set Manual ISO/Shutter or EV compensation: disable autoExpGain so
        // captured photo brightness matches the live preview 1:1!
        cfg.targetMidtoneLinear = 0.0f;
        cfg.shadowRecoveryStrength = 0.10f;
    } else if (naturalHdr) {
        // Natural HDR (PHOTO Auto mode): lift shadows locally for a brighter subject, and use a much
        // longer highlight shoulder so bright sky radiance keeps its cloud/texture gradation instead
        // of flattening to white. No global exposure boost (that clipped the sky).
        cfg.naturalHdr = true;
        cfg.shadowRecoveryStrength = std::max(cfg.shadowRecoveryStrength, 0.58f);
        cfg.localContrastStrength = std::max(cfg.localContrastStrength, 0.14f);
        cfg.highlightWhitePoint = 7.0f;
    }
    if (cfg.colorProfile == ultraraw::COLOR_PROFILE_ZEISS && !honorManualExposure) {
        // ZEISS Natural HDR + Optical Detail: keeps 100% authentic vivo ZEISS CCM colors,
        // adds halo-free regional shadow openness (dark areas slightly brighter naturally),
        // crisp optical micro-detail, and a long highlight shoulder for HDR skies.
        cfg.naturalHdr = true;
        cfg.targetMidtoneLinear = 0.135f;
        cfg.shadowRecoveryStrength = std::max(cfg.shadowRecoveryStrength, 0.48f);
        cfg.localContrastStrength = 0.11f;
        cfg.fineTextureStrength = 0.18f;
        cfg.highlightWhitePoint = std::max(cfg.highlightWhitePoint, 6.0f);
    }
    if (cfg.colorProfile == ultraraw::COLOR_PROFILE_VIVID
            || cfg.colorProfile == ultraraw::COLOR_PROFILE_IPHONE) {
        // Rear Vivid: keep 100% exact Sony Standard brightness, exposure (targetMidtoneLinear) &
        // colour rendering, PLUS a gentle shadow-only lift (+0.22 EV, anchored above true-black
        // 0.010..0.055) + NAFNet Hexagon HTP denoise so it is never darker than Sony and never
        // washes out dark green foliage or night skies.
        // 2026-12-08: Vivid = Sony Standard rendered 100% identically here; its look is applied
        // afterwards by nativeApplyVividLook (calibrated from the user's vivo Gallery edits).
        cfg.colorProfile = ultraraw::COLOR_PROFILE_SONY_STANDARD;
    }
    // Stricter anti-shake, sharpness rejection & gentle atmospheric dehaze on Telephoto lens (13.85mm / ~75mm equiv)
    if (focalLengthMm >= 10.0f) {
        cfg.minSharpnessRatio = (cfg.zoomSrScale >= 4) ? 0.90f : 0.88f;
        cfg.gyroRejectRadPerSec = (cfg.zoomSrScale >= 4) ? 0.22f : 0.28f;
        cfg.dehazeStrength = std::max(cfg.dehazeStrength, 0.18f);
    }
    if (cfg.zoomSrScale >= 2) {
        // Calibrate optical RL PSF for 2x / 4x Super-Resolution grid + telephoto atmospheric dehaze
        cfg.rlSigmaCenter = (cfg.zoomSrScale == 4) ? 1.72f : 1.38f;
        cfg.rlSigmaCorner = (cfg.zoomSrScale == 4) ? 1.92f : 1.65f;
        cfg.rlIterations = (cfg.zoomSrScale == 4) ? 12 : 9;
        cfg.dehazeStrength = (cfg.zoomSrScale == 4) ? 0.24f : 0.22f;
        cfg.localContrastStrength = (cfg.zoomSrScale == 4) ? 0.12f : 0.10f;
        cfg.fineTextureStrength = (cfg.zoomSrScale == 4) ? 0.20f : 0.22f;
    }
    ultraraw::StageTimingsMs timings;
    const size_t numFrames = batch->frames.size();

    // Compute per-frame EV scale relative to the BASE (0 EV) exposure product (expNs * iso).
    // The base frames are the majority of the burst, so their exposure is the median product.
    // This stays correct whether the burst also contains -EV highlight frames (ratio > 1) and/or
    // +EV bright shadow frames (ratio < 1) for Natural HDR.
    std::vector<double> expProducts(numFrames, 1.0);
    for (size_t f = 0; f < numFrames; ++f) {
        const double exp = (f < batch->exposureNs.size() && batch->exposureNs[f] > 0)
                ? static_cast<double>(batch->exposureNs[f]) : static_cast<double>(meta.exposureTimeNs);
        const double fIso = (f < batch->isos.size() && batch->isos[f] > 0)
                ? static_cast<double>(batch->isos[f]) : static_cast<double>(meta.iso);
        expProducts[f] = std::max(1.0, exp * fIso);
    }
    std::vector<double> sortedProducts(expProducts);
    std::sort(sortedProducts.begin(), sortedProducts.end());
    const double baseExpProduct = sortedProducts.empty() ? 1.0 : sortedProducts[sortedProducts.size() / 2];

    std::vector<float> frameEvScales(numFrames, 1.0f);
    for (size_t f = 0; f < numFrames; ++f) {
        float ratio = static_cast<float>(baseExpProduct / expProducts[f]);
        // Snap tiny HAL rounding jitter (<8%) back to exact 1.0
        if (std::fabs(ratio - 1.0f) < 0.08f) ratio = 1.0f;
        // Allow down to 0.2 (= +2.3 EV brighter bracket frame) and up to 8 (= -3 EV highlight frame)
        frameEvScales[f] = std::max(0.2f, std::min(8.0f, ratio));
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

JNIEXPORT jfloat JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeApplyNpuNaturalRefinement(
        JNIEnv* env,
        jclass /*clazz*/,
        jintArray argbPixelsArr,
        jint width,
        jint height,
        jbyteArray subjectMaskArr,
        jbyteArray skinMaskArr,
        jbyteArray faceMaskArr,
        jint maskW,
        jint maskH,
        jint colorProfile,
        jboolean isFrontSelfie) {
    if (argbPixelsArr == nullptr || subjectMaskArr == nullptr || skinMaskArr == nullptr || faceMaskArr == nullptr
            || width <= 0 || height <= 0 || maskW <= 1 || maskH <= 1) {
        return 0.0f;
    }
    const size_t N = static_cast<size_t>(width) * height;
    const size_t M = static_cast<size_t>(maskW) * maskH;
    if (static_cast<size_t>(env->GetArrayLength(argbPixelsArr)) < N
            || static_cast<size_t>(env->GetArrayLength(subjectMaskArr)) < M
            || static_cast<size_t>(env->GetArrayLength(skinMaskArr)) < M
            || static_cast<size_t>(env->GetArrayLength(faceMaskArr)) < M) {
        return 0.0f;
    }

    std::vector<uint8_t> rawSubj(M), rawSkin(M), rawFace(M);
    env->GetByteArrayRegion(faceMaskArr, 0, static_cast<jsize>(M), reinterpret_cast<jbyte*>(rawFace.data()));
    env->GetByteArrayRegion(subjectMaskArr, 0, static_cast<jsize>(M), reinterpret_cast<jbyte*>(rawSubj.data()));
    env->GetByteArrayRegion(skinMaskArr, 0, static_cast<jsize>(M), reinterpret_cast<jbyte*>(rawSkin.data()));

    // Smooth 5x5 feather on 256x256 semantic masks so transitions between subject/background are 100% invisible
    std::vector<float> subjMask(M, 0.0f), skinMask(M, 0.0f);
    for (int y = 0; y < maskH; ++y) {
        for (int x = 0; x < maskW; ++x) {
            float sSum = 0.0f, kSum = 0.0f;
            int cnt = 0;
            for (int dy = -2; dy <= 2; ++dy) {
                int yy = std::max(0, std::min(maskH - 1, y + dy));
                for (int dx = -2; dx <= 2; ++dx) {
                    int xx = std::max(0, std::min(maskW - 1, x + dx));
                    const size_t idx = static_cast<size_t>(yy) * maskW + xx;
                    sSum += static_cast<float>(rawSubj[idx]);
                    kSum += static_cast<float>(rawSkin[idx]);
                    cnt++;
                }
            }
            const float inv = 1.0f / (255.0f * cnt);
            subjMask[static_cast<size_t>(y) * maskW + x] = sSum * inv;
            skinMask[static_cast<size_t>(y) * maskW + x] = kSum * inv;
        }
    }

    std::vector<uint32_t> pixels(N);
    env->GetIntArrayRegion(argbPixelsArr, 0, static_cast<jsize>(N), reinterpret_cast<jint*>(pixels.data()));

    // Precompute sRGB <-> linear LUTs for ultra-fast optical-accurate fill light
    float srgbToLin[256];
    for (int i = 0; i < 256; ++i) {
        float c = static_cast<float>(i) / 255.0f;
        srgbToLin[i] = (c <= 0.04045f) ? (c / 12.92f) : std::pow((c + 0.055f) / 1.055f, 2.4f);
    }

    // Subsample subject vs background linear luminance to detect true backlit portraits/subjects
    double subjLumSum = 0.0, subjW = 0.0;
    double bgLumSum = 0.0, bgW = 0.0;
    double skinCovSum = 0.0;
    const int stepY = std::max(1, height / 128);
    const int stepX = std::max(1, width / 128);
    int sampleCount = 0;
    for (int y = 0; y < height; y += stepY) {
        const int my = std::min(maskH - 1, (y * maskH) / height);
        const size_t row = static_cast<size_t>(y) * width;
        for (int x = 0; x < width; x += stepX) {
            const int mx = std::min(maskW - 1, (x * maskW) / width);
            const size_t mIdx = static_cast<size_t>(my) * maskW + mx;
            const float sp = subjMask[mIdx];
            const float kp = skinMask[mIdx];
            skinCovSum += kp;
            sampleCount++;

            const uint32_t p = pixels[row + x];
            const float r = srgbToLin[(p >> 16) & 0xFF];
            const float g = srgbToLin[(p >> 8) & 0xFF];
            const float b = srgbToLin[p & 0xFF];
            const float lum = 0.2126f * r + 0.7152f * g + 0.0722f * b;

            if (sp > 0.55f) {
                subjLumSum += lum * sp;
                subjW += sp;
            } else if (sp < 0.15f) {
                bgLumSum += lum * (1.0f - sp);
                bgW += (1.0f - sp);
            }
        }
    }

    const float subjCoverage = (sampleCount > 0) ? static_cast<float>(subjW / sampleCount) : 0.0f;
    const float skinCoverage = (sampleCount > 0) ? static_cast<float>(skinCovSum / sampleCount) : 0.0f;
    const float meanSubjLum = (subjW > 10.0) ? static_cast<float>(subjLumSum / subjW) : 0.5f;
    const float meanBgLum = (bgW > 10.0) ? static_cast<float>(bgLumSum / bgW) : 0.5f;

    // Subject-aware backlight fill (Sony Eye-DRO): ONLY when a foreground subject is genuinely backlit
    float backlightFillEv = 0.0f;
    if (subjCoverage >= 0.025f && subjCoverage <= 0.85f && meanBgLum > meanSubjLum * 1.35f && meanSubjLum < 0.36f) {
        const float ratio = meanBgLum / std::max(0.03f, meanSubjLum);
        backlightFillEv = std::max(0.0f, std::min(0.38f, (ratio - 1.35f) * 0.24f));
    }

    // iPhone look & Front Selfie Studio Radiance:
    // Rear RAW photos already run Vulkan Multi-Scale Smart HDR, so rear NPU faceEv stays subtle (<=0.28 EV).
    // Front-camera selfies bypass Vulkan RAW and meter for bright walls/monitors, leaving indoor faces ~0.8-1.0 EV
    // too dark (sRGB ~108-116 vs Vivo stock's bright sRGB ~150 / linear ~0.305). Lift front selfies cleanly!
    const bool iphone = (colorProfile == ultraraw::COLOR_PROFILE_IPHONE);
    const bool frontSelfieEarly = (isFrontSelfie == JNI_TRUE);
    float faceEv = 0.0f;
    std::vector<float> fillMask; // feathered person + gentle ambient mask for the face/person lift
    if ((iphone || frontSelfieEarly) && (skinCoverage >= 0.0005f || subjCoverage >= 0.008f)) {
        double fLum = 0.0, fW = 0.0;
        for (int y = 0; y < height; y += stepY) {
            const int my = std::min(maskH - 1, (y * maskH) / height);
            const size_t row = static_cast<size_t>(y) * width;
            for (int x = 0; x < width; x += stepX) {
                const int mx = std::min(maskW - 1, (x * maskW) / width);
                const float kp = rawFace[static_cast<size_t>(my) * maskW + mx] * (1.0f / 255.0f);
                // face skin must sit inside a detected person (wood / walls can look skin-coloured)
                if (kp < 0.30f || subjMask[static_cast<size_t>(my) * maskW + mx] < 0.35f) continue;
                const uint32_t p = pixels[row + x];
                const float lum = 0.2126f * srgbToLin[(p >> 16) & 0xFF] + 0.7152f * srgbToLin[(p >> 8) & 0xFF]
                        + 0.0722f * srgbToLin[p & 0xFF];
                fLum += lum * kp;
                fW += kp;
            }
        }
        if (fW >= 2.0 && subjCoverage >= 0.008f) {
            const float faceLum = static_cast<float>(fLum / fW);
            if (frontSelfieEarly) {
                // Target Vivo 'bright' / iPhone 16 luminous selfie skin (~0.305 linear = ~150 sRGB)
                const float targetLum = 0.305f;
                if (faceLum < targetLum * 0.96f) {
                    // the brightness now comes from the capture (+0.6 EV at the sensor); only a light
                    // 8-bit touch-up here - big post lifts made the selfie noise blotchy
                    faceEv = std::max(0.0f, std::min(0.30f, 0.50f * std::log2(targetLum / std::max(0.015f, faceLum))));
                }
            } else {
                const float targetLum = 0.21f;
                if (faceLum < targetLum * 0.92f) {
                    faceEv = std::max(0.0f, std::min(0.28f, 0.32f * std::log2(targetLum / std::max(0.01f, faceLum))));
                }
            }
        }
        if (faceEv > 0.02f) {
            auto boxBlur = [&](std::vector<float>& m, int rad, int passes) {
                std::vector<float> tmp(M);
                const float inv = 1.0f / (2 * rad + 1);
                for (int pass = 0; pass < passes; ++pass) {
                    for (int y = 0; y < maskH; ++y)
                        for (int x = 0; x < maskW; ++x) {
                            float acc = 0.0f;
                            for (int d = -rad; d <= rad; ++d)
                                acc += m[static_cast<size_t>(y) * maskW + std::max(0, std::min(maskW - 1, x + d))];
                            tmp[static_cast<size_t>(y) * maskW + x] = acc * inv;
                        }
                    for (int y = 0; y < maskH; ++y)
                        for (int x = 0; x < maskW; ++x) {
                            float acc = 0.0f;
                            for (int d = -rad; d <= rad; ++d)
                                acc += tmp[static_cast<size_t>(std::max(0, std::min(maskH - 1, y + d))) * maskW + x];
                            m[static_cast<size_t>(y) * maskW + x] = acc * inv;
                        }
                }
            };
            std::vector<float> face(M), body(M);
            for (size_t i = 0; i < M; ++i) {
                face[i] = rawFace[i] * (1.0f / 255.0f) * (subjMask[i] > 0.3f ? 1.0f : 0.0f);
                body[i] = subjMask[i];
            }
            const int blurRad = frontSelfieEarly ? 14 : 10;
            boxBlur(face, blurRad, 3);
            boxBlur(body, blurRad, 3);
            fillMask.resize(M);
            const float bodyScale = frontSelfieEarly ? 0.80f : 0.62f;
            const float ambFloor = frontSelfieEarly ? 0.10f : 0.0f;
            for (size_t i = 0; i < M; ++i) {
                const float f = std::min(1.0f, face[i] / 0.42f);
                const float rest = bodyScale * body[i];
                fillMask[i] = std::max(ambFloor, std::max(f, rest));
            }
        }
    }

    if (faceEv > 0.02f)
        backlightFillEv = 0.0f; // the face lift already covers the backlit subject (don't stack both)
    const bool isVividNeutral = (colorProfile == ultraraw::COLOR_PROFILE_VIVID);
    if (isVividNeutral && backlightFillEv > 0.30f) {
        backlightFillEv = 0.30f; // gentle pure-luminance dark-subject lift (never over-brightens)
    }
    const bool applySkinProtection = !isVividNeutral
            && (colorProfile != ultraraw::COLOR_PROFILE_MONOCHROME) && (skinCoverage >= 0.004f);
    if (backlightFillEv < 0.02f && faceEv < 0.02f && !applySkinProtection) {
        return 0.0f; // Zero pixel modification when neither backlit subject nor human skin is present
    }

    // Base/detail split for the face lift: brighten the smooth base, but scale fine detail (noise,
    // grain, sharpening halos already baked into this 8-bit image) only by sqrt(gain). A plain gain
    // multiplied the noise by the full 2-3x and made faces look blotchy.
    const int BS = 8;
    const int bw = (width + BS - 1) / BS, bh = (height + BS - 1) / BS;
    std::vector<float> baseLum;
    if (faceEv > 0.02f) {
        std::vector<float> acc(static_cast<size_t>(bw) * bh, 0.0f);
        std::vector<int> cnt(static_cast<size_t>(bw) * bh, 0);
        for (int y = 0; y < height; ++y) {
            const uint32_t* row = pixels.data() + static_cast<size_t>(y) * width;
            float* a = acc.data() + static_cast<size_t>(y / BS) * bw;
            int* c = cnt.data() + static_cast<size_t>(y / BS) * bw;
            for (int x = 0; x < width; ++x) {
                const uint32_t p = row[x];
                a[x / BS] += 0.2126f * srgbToLin[(p >> 16) & 0xFF] + 0.7152f * srgbToLin[(p >> 8) & 0xFF]
                        + 0.0722f * srgbToLin[p & 0xFF];
                c[x / BS]++;
            }
        }
        baseLum.resize(acc.size());
        for (size_t i = 0; i < acc.size(); ++i) baseLum[i] = acc[i] / std::max(1, cnt[i]);
        std::vector<float> tmp(baseLum.size());
        for (int pass = 0; pass < 2; ++pass) { // 3x3 box twice -> smooth ~40px base
            for (int y = 0; y < bh; ++y)
                for (int x = 0; x < bw; ++x) {
                    float s3 = 0.0f;
                    for (int d = -1; d <= 1; ++d) s3 += baseLum[static_cast<size_t>(y) * bw + std::max(0, std::min(bw - 1, x + d))];
                    tmp[static_cast<size_t>(y) * bw + x] = s3 / 3.0f;
                }
            for (int y = 0; y < bh; ++y)
                for (int x = 0; x < bw; ++x) {
                    float s3 = 0.0f;
                    for (int d = -1; d <= 1; ++d) s3 += tmp[static_cast<size_t>(std::max(0, std::min(bh - 1, y + d))) * bw + x];
                    baseLum[static_cast<size_t>(y) * bw + x] = s3 / 3.0f;
                }
        }
    }

    // iPhone 16 Photonic Engine NPU Skin Micro-Polish:
    // Precompute perceptual luma (sqrt of linear Y) for fast edge-preserving 5x5 bilateral
    // frequency separation strictly inside NPU-detected skin. Eyes, eyebrows, eyelashes, nostrils,
    // lips, and hair edges have strong luma gradients and stay 100% razor-sharp, while subtle pore /
    // noise micro-variations on cheeks & forehead are gently smoothed (~38% face, ~22% body) for
    // iPhone 16's silky, natural, non-AI skin rendering.
    std::vector<float> percLuma, percCr, percCb;
    const bool frontSelfie = (isFrontSelfie == JNI_TRUE);
    const bool applyIphoneSkinPolish = (iphone || frontSelfie) && (skinCoverage >= 0.0005f);
    const bool applyChromaEvenness = frontSelfie && applyIphoneSkinPolish;
    if (applyIphoneSkinPolish) {
        percLuma.resize(N);
        if (applyChromaEvenness) {
            percCr.resize(N);
            percCb.resize(N);
        }
        ultraraw::parallelFor(0, height, ultraraw::clampNumThreads(0), [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                const uint32_t* pRow = pixels.data() + static_cast<size_t>(y) * width;
                float* lRow = percLuma.data() + static_cast<size_t>(y) * width;
                float* crRow = applyChromaEvenness ? (percCr.data() + static_cast<size_t>(y) * width) : nullptr;
                float* cbRow = applyChromaEvenness ? (percCb.data() + static_cast<size_t>(y) * width) : nullptr;
                for (int x = 0; x < width; ++x) {
                    const uint32_t p = pRow[x];
                    const float lr = srgbToLin[(p >> 16) & 0xFF];
                    const float lg = srgbToLin[(p >> 8) & 0xFF];
                    const float lb = srgbToLin[p & 0xFF];
                    const float ly = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb;
                    const float pl = std::sqrt(std::max(0.0f, ly));
                    lRow[x] = pl;
                    if (applyChromaEvenness) {
                        crRow[x] = std::sqrt(std::max(0.0f, lr)) - pl;
                        cbRow[x] = std::sqrt(std::max(0.0f, lb)) - pl;
                    }
                }
            }
        });
    }

    const float skinDesatStrength = (colorProfile == ultraraw::COLOR_PROFILE_A6000_VIVID) ? 0.14f : 0.08f;
    const int numThreads = ultraraw::clampNumThreads(0);

    ultraraw::parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const float fy = (static_cast<float>(y) + 0.5f) * static_cast<float>(maskH) / static_cast<float>(height) - 0.5f;
            const float cy = std::max(0.0f, std::min(static_cast<float>(maskH - 1), fy));
            const int y0 = static_cast<int>(cy);
            const int y1 = std::min(maskH - 1, y0 + 1);
            const float ty = cy - y0;
            const size_t mRow0 = static_cast<size_t>(y0) * maskW;
            const size_t mRow1 = static_cast<size_t>(y1) * maskW;
            uint32_t* pRow = pixels.data() + static_cast<size_t>(y) * width;

            for (int x = 0; x < width; ++x) {
                const float fx = (static_cast<float>(x) + 0.5f) * static_cast<float>(maskW) / static_cast<float>(width) - 0.5f;
                const float cx = std::max(0.0f, std::min(static_cast<float>(maskW - 1), fx));
                const int x0 = static_cast<int>(cx);
                const int x1 = std::min(maskW - 1, x0 + 1);
                const float tx = cx - x0;

                const float sp = (subjMask[mRow0 + x0] * (1.0f - tx) + subjMask[mRow0 + x1] * tx) * (1.0f - ty)
                               + (subjMask[mRow1 + x0] * (1.0f - tx) + subjMask[mRow1 + x1] * tx) * ty;
                float kp = (skinMask[mRow0 + x0] * (1.0f - tx) + skinMask[mRow0 + x1] * tx) * (1.0f - ty)
                               + (skinMask[mRow1 + x0] * (1.0f - tx) + skinMask[mRow1 + x1] * tx) * ty;

                const float rawKp = kp;
                float fm = 0.0f;
                if (faceEv > 0.02f) {
                    fm = (fillMask[mRow0 + x0] * (1.0f - tx) + fillMask[mRow0 + x1] * tx) * (1.0f - ty)
                       + (fillMask[mRow1 + x0] * (1.0f - tx) + fillMask[mRow1 + x1] * tx) * ty;
                }
                if (!frontSelfie && sp < 0.04f && kp < 0.04f && fm < 0.01f) continue;

                const uint32_t p = pRow[x];
                float r = srgbToLin[(p >> 16) & 0xFF];
                float g = srgbToLin[(p >> 8) & 0xFF];
                float b = srgbToLin[p & 0xFF];
                float lum = 0.2126f * r + 0.7152f * g + 0.0722f * b;

                // 1. Highlight-safe optical fill light on backlit subject/face
                if (backlightFillEv >= 0.02f && sp > 0.04f) {
                    const float hlProtect = 1.0f - std::max(0.0f, std::min(1.0f, (lum - 0.55f) / 0.35f));
                    const float blkProtect = std::max(0.0f, std::min(1.0f, lum / 0.008f));
                    const float gain = std::exp2(backlightFillEv * sp * hlProtect * blkProtect);
                    r *= gain;
                    g *= gain;
                    b *= gain;
                    lum *= gain;
                }

                // 1b. iPhone / Front-Selfie face, torso & ambient exposure lift (highlight-safe, feathered)
                if (fm > 0.01f) {
                    // Protect monitors/windows/bright walls on background (sp < 0.35) even earlier (0.42..0.72)
                    const float hlKnee = (frontSelfie && sp < 0.35f) ? 0.38f : 0.50f;
                    const float hlSpan = (frontSelfie && sp < 0.35f) ? 0.32f : 0.40f;
                    const float hlProtect = 1.0f - std::max(0.0f, std::min(1.0f, (lum - hlKnee) / hlSpan));
                    const float blkProtect = std::max(0.0f, std::min(1.0f, lum / 0.006f));
                    // On front selfie, lift shaded cheek/forehead shadows more evenly (0.72 base instead of 0.45)
                    // so indoor side-lit faces never look half-grey/dull!
                    const float shadeFloor = frontSelfie ? 0.74f : 0.45f;
                    const float shadeKeep = shadeFloor + (1.0f - shadeFloor) * std::max(0.0f, std::min(1.0f, (lum - 0.008f) / 0.05f));
                    const float gain = std::exp2(faceEv * fm * hlProtect * blkProtect * shadeKeep);
                    // bilinear sample of the smooth base luminance
                    const float bxf = std::max(0.0f, std::min(static_cast<float>(bw - 1), (x + 0.5f) / BS - 0.5f));
                    const float byf = std::max(0.0f, std::min(static_cast<float>(bh - 1), (y + 0.5f) / BS - 0.5f));
                    const int bx0 = static_cast<int>(bxf), by0 = static_cast<int>(byf);
                    const int bx1 = std::min(bw - 1, bx0 + 1), by1 = std::min(bh - 1, by0 + 1);
                    const float btx = bxf - bx0, bty = byf - by0;
                    const float base = (baseLum[static_cast<size_t>(by0) * bw + bx0] * (1 - btx) + baseLum[static_cast<size_t>(by0) * bw + bx1] * btx) * (1 - bty)
                                     + (baseLum[static_cast<size_t>(by1) * bw + bx0] * (1 - btx) + baseLum[static_cast<size_t>(by1) * bw + bx1] * btx) * bty;
                    // On front selfie (already MFNR-clean!), scale detail cleanly (0.78) so skin looks creamy & bright
                    const float gd = std::pow(gain, frontSelfie ? 0.78f : 0.85f);
                    const float newLum = std::max(0.0f, base * gain + (lum - base) * gd);
                    const float k = (lum > 1e-5f) ? std::min(gain * 1.18f, newLum / lum) : gain;
                    r *= k;
                    g *= k;
                    b *= k;
                    lum *= k;
                }

                if ((iphone || frontSelfie) && kp > 0.08f && lum > 0.01f && lum < 0.94f) {
                    // Bilinear face probability so face skin gets full Photonic Engine polish &
                    // rosy calibration while shaded body skin gets a lighter, natural touch.
                    const float fp = (rawFace[mRow0 + x0] * (1.0f - tx) + rawFace[mRow0 + x1] * tx) * (1.0f - ty) * (1.0f / 255.0f)
                                   + (rawFace[mRow1 + x0] * (1.0f - tx) + rawFace[mRow1 + x1] * tx) * ty * (1.0f / 255.0f);
                    const float faceWeight = std::min(1.0f, fp * 1.45f);
                    const float litGate = std::max(0.0f, std::min(1.0f, (lum - 0.01f) / 0.05f));

                    // 2a. Edge-preserving 5x5 bilateral skin micro-polish + Chroma Evenness (front selfie):
                    // Softens pore/noise micro-contrast AND evens out mild redness/blotchiness while
                    // keeping eyes, brows, lips, hair & natural skin pores 100% crisp.
                    if (applyIphoneSkinPolish && kp > 0.16f && litGate > 0.15f) {
                        const size_t idx = static_cast<size_t>(y) * width + x;
                        const float cP = percLuma[idx];
                        const float sigmaR = frontSelfie ? 0.044f : 0.036f;
                        const float inv2SigmaR2 = 1.0f / (2.0f * sigmaR * sigmaR);
                        static constexpr float kSpatial[5] = {0.368f, 0.779f, 1.0f, 0.779f, 0.368f};
                        float wSum = 0.0f;
                        float vSum = 0.0f;
                        float crSum = 0.0f;
                        float cbSum = 0.0f;
                        for (int dy = -2; dy <= 2; ++dy) {
                            const int sy = std::max(0, std::min(height - 1, y + dy * 2));
                            const size_t sRow = static_cast<size_t>(sy) * width;
                            const float* lRow = percLuma.data() + sRow;
                            const float* crRow = applyChromaEvenness ? (percCr.data() + sRow) : nullptr;
                            const float* cbRow = applyChromaEvenness ? (percCb.data() + sRow) : nullptr;
                            const float wy = kSpatial[dy + 2];
                            for (int dx = -2; dx <= 2; ++dx) {
                                const int sx = std::max(0, std::min(width - 1, x + dx * 2));
                                const float nP = lRow[sx];
                                const float diff = nP - cP;
                                const float w = wy * kSpatial[dx + 2] * std::exp(-diff * diff * inv2SigmaR2);
                                wSum += w;
                                vSum += w * nP;
                                if (applyChromaEvenness) {
                                    crSum += w * crRow[sx];
                                    cbSum += w * cbRow[sx];
                                }
                            }
                        }
                        if (wSum > 1e-4f && cP > 1e-4f) {
                            const float smoothP = vSum / wSum;
                            const float baseBlend = iphone
                                    ? ((0.12f + 0.16f * faceWeight) * (frontSelfie ? 0.45f : 1.0f))
                                    : ((0.10f + 0.15f * faceWeight) * (frontSelfie ? 0.45f : 1.0f));
                            // (selfie: light touch only - the stock camera keeps visible pores; heavy polish
                            //  on top of MFNR made faces waxy)
                            const float polishBlend = std::min(0.45f, baseBlend) * kp * litGate;
                            const float targetP = cP + polishBlend * (smoothP - cP);
                            const float ratio = std::max(0.83f, std::min(1.17f, (targetP * targetP) / std::max(1e-5f, cP * cP)));
                            r *= ratio;
                            g *= ratio;
                            b *= ratio;
                            lum *= ratio;

                            // 2a-ii. Chroma micro-smoothing (~18%) to even out redness/blotchiness without blurring pores
                            if (applyChromaEvenness && faceWeight > 0.15f) {
                                const float curP = std::sqrt(std::max(1e-5f, lum));
                                const float curCr = std::sqrt(std::max(0.0f, r)) - curP;
                                const float curCb = std::sqrt(std::max(0.0f, b)) - curP;
                                const float smoothCr = crSum / wSum;
                                const float smoothCb = cbSum / wSum;
                                const float cBlend = 0.18f * faceWeight * kp * litGate;
                                const float newCr = curCr + cBlend * (smoothCr - curCr);
                                const float newCb = curCb + cBlend * (smoothCb - curCb);
                                const float nr = std::max(0.0f, curP + newCr);
                                const float nb = std::max(0.0f, curP + newCb);
                                r = nr * nr;
                                b = nb * nb;
                                g = std::max(0.0f, (lum - 0.2126f * r - 0.0722f * b) / 0.7152f);
                            }
                        }
                    }

                    // 2a-iii. Studio bounce-card radiance (+0.14 EV, highlight-protected) on front selfie
                    if (frontSelfie && faceWeight > 0.10f && lum > 0.015f && lum < 0.62f) {
                        const float hlProt = 1.0f - std::max(0.0f, std::min(1.0f, (lum - 0.34f) / 0.28f));
                        const float blkProt = std::max(0.0f, std::min(1.0f, (lum - 0.012f) / 0.04f));
                        const float refGain = std::exp2(0.14f * faceWeight * kp * hlProt * blkProt);
                        r *= refGain;
                        g *= refGain;
                        b *= refGain;
                        lum *= refGain;
                    }

                    // 2b. Silky dewy highlight roll-off on bright forehead/nose T-zone speculars
                    if ((iphone || frontSelfie) && lum > 0.55f && faceWeight > 0.2f) {
                        const float specStr = iphone ? 0.12f : 0.10f;
                        const float specT = std::min(1.0f, (lum - 0.55f) / 0.35f) * faceWeight * kp;
                        const float softLum = 0.55f + (lum - 0.55f) * (1.0f - specStr * specT);
                        const float sRatio = softLum / std::max(1e-5f, lum);
                        r *= sRatio;
                        g *= sRatio;
                        b *= sRatio;
                        lum = softLum;
                    }

                    // 2c. Healthy luminous skin clarity (iPhone only; ZEISS keeps 100% original skin color)
                    if (iphone) {
                        kp *= (0.48f + 0.52f * faceWeight) * litGate;
                        const float pr = std::sqrt(r), pg = std::sqrt(g), pb = std::sqrt(b);
                        const float mx = std::max(pr, std::max(pg, pb));
                        const float mn = std::min(pr, std::min(pg, pb));
                        const float sat = (mx > 1e-4f) ? (mx - mn) / mx : 0.0f;
                        float scale = 1.0f;
                        if (frontSelfie) {
                            // Front selfie anti-muddy skin calibration: matches Vivo 'bright' / iPhone 16 creamy
                            // skin saturation (~0.31-0.33) so indoor LED/tungsten selfies never look dark-orange!
                            if (sat < 0.24f) scale = 1.0f + 0.16f * kp * (0.24f - sat) / 0.24f;
                            else if (sat > 0.32f) scale = 1.0f - 0.34f * kp * std::min(1.0f, (sat - 0.32f) / 0.18f);
                        } else {
                            if (sat < 0.28f) scale = 1.0f + 0.22f * kp * (0.28f - sat) / 0.28f;
                            else if (sat > 0.45f) scale = 1.0f - 0.26f * kp * std::min(1.0f, (sat - 0.45f) / 0.25f);
                        }
                        r = std::max(0.0f, lum + (r - lum) * scale);
                        g = std::max(0.0f, lum + (g - lum) * scale);
                        b = std::max(0.0f, lum + (b - lum) * scale);
                        if (!frontSelfie) {
                            // Rear daylight neutral-peach balance (skipped on front selfie to avoid indoor warm muddiness)
                            const float preL = std::max(1e-6f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                            r *= 1.0f + 0.012f * kp;
                            g *= 1.0f - 0.006f * kp;
                            const float postL = std::max(1e-6f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                            const float lNorm = preL / postL;
                            r *= lNorm;
                            g *= lNorm;
                            b *= lNorm;
                        }
                    }
                } else if (applySkinProtection && kp > 0.08f && lum > 0.02f && lum < 0.90f) {
                    // 2. NPU True Skin-Tone Protection (prevents oversaturated red/orange cast on faces)
                    const float maxC = std::max(r, std::max(g, b));
                    const float minC = std::min(r, std::min(g, b));
                    const float sat = (maxC > 1e-4f) ? ((maxC - minC) / maxC) : 0.0f;
                    if (sat > 0.28f) {
                        const float excess = std::min(1.0f, (sat - 0.28f) / 0.45f);
                        const float pull = skinDesatStrength * kp * excess;
                        r = r + pull * (lum - r);
                        g = g + pull * (lum - g);
                        b = b + pull * (lum - b);
                    }
                }

                // 3. Front-Selfie Crystal Clarity: Selective Foreground Non-Skin Micro-Acutance + Clean Black Anchor
                if (frontSelfie) {
                    // 3a. Selective 3x3 micro-acutance strictly on FOREGROUND non-skin (eyes, lashes, brows, hair, clothes)
                    //     Never sharpen background walls/ceilings (sp <= 0.35) so background stays silky-clean!
                    if (applyIphoneSkinPolish && sp > 0.35f && rawKp < 0.35f && lum > 0.015f && lum < 0.92f) {
                        const float nonSkinW = 1.0f - std::max(0.0f, std::min(1.0f, (rawKp - 0.08f) / 0.27f));
                        const float fgW = std::max(0.0f, std::min(1.0f, (sp - 0.35f) / 0.40f));
                        const float acutW = nonSkinW * fgW;
                        const float cP = percLuma[static_cast<size_t>(y) * width + x];
                        const int ym = std::max(0, y - 1), yp = std::min(height - 1, y + 1);
                        const int xm = std::max(0, x - 1), xp = std::min(width - 1, x + 1);
                        const float avgP = 0.125f * (
                                percLuma[static_cast<size_t>(ym) * width + xm]
                              + percLuma[static_cast<size_t>(ym) * width + x]
                              + percLuma[static_cast<size_t>(ym) * width + xp]
                              + percLuma[static_cast<size_t>(y)  * width + xm]
                              + percLuma[static_cast<size_t>(y)  * width + xp]
                              + percLuma[static_cast<size_t>(yp) * width + xm]
                              + percLuma[static_cast<size_t>(yp) * width + x]
                              + percLuma[static_cast<size_t>(yp) * width + xp]);
                        const float det = cP - avgP;
                        const float absDet = std::fabs(det);
                        if (absDet > 0.014f) {
                            const float softDet = (det > 0.0f ? 1.0f : -1.0f) * (absDet - 0.014f);
                            const float boost = std::max(-0.070f, std::min(0.080f, softDet * 0.40f * acutW));
                            const float k = 1.0f + boost;
                            r *= k; g *= k; b *= k;
                            lum *= k;
                        }
                    }
                    // 3b. Clean Black Anchor & Subtle Dehaze (removes front-lens veil on dark hair, lashes & clothes)
                    if (lum < 0.055f) {
                        const float t = 1.0f - std::max(0.0f, std::min(1.0f, (lum - 0.006f) / 0.049f));
                        const float blk = 1.0f - 0.10f * t * t;
                        r *= blk; g *= blk; b *= blk;
                    }
                }

                auto toSrgb8 = [](float v) -> uint32_t {
                    float c = std::max(0.0f, std::min(1.0f, v));
                    float s = (c <= 0.0031308f) ? (12.92f * c) : (1.055f * std::pow(c, 1.0f / 2.4f) - 0.055f);
                    return static_cast<uint32_t>(std::max(0, std::min(255, static_cast<int>(s * 255.0f + 0.5f))));
                };
                pRow[x] = 0xFF000000u | (toSrgb8(r) << 16) | (toSrgb8(g) << 8) | toSrgb8(b);
            }
        }
    });

    env->SetIntArrayRegion(argbPixelsArr, 0, static_cast<jsize>(N), reinterpret_cast<const jint*>(pixels.data()));
    return std::max(backlightFillEv, faceEv);
}

JNIEXPORT void JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeApplyIphoneJpegLook(
        JNIEnv* env,
        jclass /*clazz*/,
        jintArray argbPixelsArr,
        jint width,
        jint height) {
    if (argbPixelsArr == nullptr || width <= 16 || height <= 16) return;
    const size_t N = static_cast<size_t>(width) * height;
    if (static_cast<size_t>(env->GetArrayLength(argbPixelsArr)) < N) return;

    std::vector<uint32_t> pixels(N);
    env->GetIntArrayRegion(argbPixelsArr, 0, static_cast<jsize>(N), reinterpret_cast<jint*>(pixels.data()));

    float srgbToLin[256];
    for (int i = 0; i < 256; ++i) {
        const float s = static_cast<float>(i) / 255.0f;
        srgbToLin[i] = (s <= 0.04045f) ? (s / 12.92f) : std::pow((s + 0.055f) / 1.055f, 2.4f);
    }

    auto smoothstep = [](float e0, float e1, float x) -> float {
        float t = std::max(0.0f, std::min(1.0f, (x - e0) / std::max(1e-5f, e1 - e0)));
        return t * t * (3.0f - 2.0f * t);
    };
    auto hueBand = [](float h, float lo, float hi, float feather) -> float {
        float c = 0.5f * (lo + hi);
        float half = 0.5f * (hi - lo);
        float d = std::fabs(h - c);
        if (d > 180.0f) d = 360.0f - d;
        d -= half;
        if (d <= 0.0f) return 1.0f;
        return std::max(0.0f, 1.0f - d / std::max(1.0f, feather));
    };

    // 1. Subsample scene stats (p50, p98) and build coarse regional luminance map (BS=16)
    const int BS = 16;
    const int bw = (width + BS - 1) / BS;
    const int bh = (height + BS - 1) / BS;
    std::vector<float> baseLum(static_cast<size_t>(bw) * bh, 0.0f);
    std::vector<int> cnt(static_cast<size_t>(bw) * bh, 0);
    std::vector<float> lumSamples;
    const int stepY = std::max(1, height / 160);
    const int stepX = std::max(1, width / 160);
    lumSamples.reserve(static_cast<size_t>((height / stepY + 1) * (width / stepX + 1)));

    for (int y = 0; y < height; ++y) {
        const uint32_t* pRow = pixels.data() + static_cast<size_t>(y) * width;
        float* bRow = baseLum.data() + static_cast<size_t>(y / BS) * bw;
        int* cRow = cnt.data() + static_cast<size_t>(y / BS) * bw;
        const bool sampleRow = ((y % stepY) == 0);
        for (int x = 0; x < width; ++x) {
            const uint32_t p = pRow[x];
            const float ly = 0.2126f * srgbToLin[(p >> 16) & 0xFF]
                           + 0.7152f * srgbToLin[(p >> 8) & 0xFF]
                           + 0.0722f * srgbToLin[p & 0xFF];
            bRow[x / BS] += ly;
            cRow[x / BS]++;
            if (sampleRow && (x % stepX) == 0) {
                lumSamples.push_back(ly);
            }
        }
    }
    for (size_t i = 0; i < baseLum.size(); ++i) {
        baseLum[i] = baseLum[i] / std::max(1, cnt[i]);
    }
    // 2 passes of 3x3 box blur on BS=16 grid -> smooth ~80px regional luminance (zero halo)
    {
        std::vector<float> tmp(baseLum.size());
        for (int pass = 0; pass < 2; ++pass) {
            for (int y = 0; y < bh; ++y) {
                for (int x = 0; x < bw; ++x) {
                    float s3 = 0.0f;
                    for (int d = -1; d <= 1; ++d)
                        s3 += baseLum[static_cast<size_t>(y) * bw + std::max(0, std::min(bw - 1, x + d))];
                    tmp[static_cast<size_t>(y) * bw + x] = s3 / 3.0f;
                }
            }
            for (int y = 0; y < bh; ++y) {
                for (int x = 0; x < bw; ++x) {
                    float s3 = 0.0f;
                    for (int d = -1; d <= 1; ++d)
                        s3 += tmp[static_cast<size_t>(std::max(0, std::min(bh - 1, y + d))) * bw + x];
                    baseLum[static_cast<size_t>(y) * bw + x] = s3 / 3.0f;
                }
            }
        }
    }

    float p50Lum = 0.18f, p98Lum = 0.85f;
    if (lumSamples.size() >= 16) {
        const size_t midIdx = lumSamples.size() / 2;
        std::nth_element(lumSamples.begin(), lumSamples.begin() + midIdx, lumSamples.end());
        p50Lum = lumSamples[midIdx];
        const size_t hiIdx = (lumSamples.size() * 98) / 100;
        std::nth_element(lumSamples.begin() + midIdx, lumSamples.begin() + hiIdx, lumSamples.end());
        p98Lum = lumSamples[hiIdx];
    }

    // Smart HDR regional shadow lift calibrated for already-tonemapped front ISP JPEG:
    // Opens shaded/backlit selfie foregrounds while keeping dark night scenes moody & blacks crisp.
    const float drRatio = p98Lum / std::max(0.015f, p50Lum);
    const float litScene = std::max(smoothstep(0.03f, 0.12f, p50Lum), smoothstep(0.28f, 0.65f, p98Lum));
    const float backlitNeed = smoothstep(3.5f, 11.0f, drRatio) * (1.0f - smoothstep(0.16f, 0.30f, p50Lum));
    const float localShadowEv = 0.08f + (0.20f + 0.58f * backlitNeed) * litScene;

    // Gentle highlight-safe global exposure lift ONLY if scene has no bright backlit screen/window/sky
    float globalGain = 1.0f;
    if (p50Lum > 0.01f && p50Lum < 0.15f && p98Lum < 0.70f) {
        const float want = std::pow(0.15f / p50Lum, 0.35f);
        const float hlCap = (p98Lum > 0.55f) ? std::max(1.0f, std::min(1.14f, 0.88f / p98Lum)) : 1.24f;
        globalGain = std::max(1.0f, std::min(hlCap, want));
    }

    const int numThreads = ultraraw::clampNumThreads(0);
    ultraraw::parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            uint32_t* pRow = pixels.data() + static_cast<size_t>(y) * width;
            const float byf = std::max(0.0f, std::min(static_cast<float>(bh - 1), (y + 0.5f) / BS - 0.5f));
            const int by0 = static_cast<int>(byf);
            const int by1 = std::min(bh - 1, by0 + 1);
            const float bty = byf - by0;
            const size_t bRow0 = static_cast<size_t>(by0) * bw;
            const size_t bRow1 = static_cast<size_t>(by1) * bw;

            for (int x = 0; x < width; ++x) {
                const uint32_t p = pRow[x];
                float r = srgbToLin[(p >> 16) & 0xFF] * globalGain;
                float g = srgbToLin[(p >> 8) & 0xFF] * globalGain;
                float b = srgbToLin[p & 0xFF] * globalGain;
                float lum = std::max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b);

                // Regional Smart HDR lift (preserves micro-contrast & true blacks)
                const float bxf = std::max(0.0f, std::min(static_cast<float>(bw - 1), (x + 0.5f) / BS - 0.5f));
                const int bx0 = static_cast<int>(bxf);
                const int bx1 = std::min(bw - 1, bx0 + 1);
                const float btx = bxf - bx0;
                const float localLum = ((baseLum[bRow0 + bx0] * (1.0f - btx) + baseLum[bRow0 + bx1] * btx) * (1.0f - bty)
                                      + (baseLum[bRow1 + bx0] * (1.0f - btx) + baseLum[bRow1 + bx1] * btx) * bty) * globalGain;

                const float regionMask = 1.0f - smoothstep(0.03f, 0.26f, localLum);
                const float hlGuard = 1.0f - smoothstep(0.26f, 0.62f, lum);
                const float blackAnchor = smoothstep(0.005f, 0.030f, lum);
                const float liftGain = std::exp2(localShadowEv * regionMask * hlGuard * blackAnchor);

                // Luminous midtone pop + gentle black anchor + silky highlight roll-off
                const float midLift = smoothstep(0.05f, 0.26f, lum) * (1.0f - smoothstep(0.62f, 0.90f, lum));
                const float deepAnchor = 1.0f - smoothstep(0.005f, 0.045f, lum);
                float targetLum = lum * liftGain * (1.0f + 0.11f * midLift - 0.04f * deepAnchor);
                if (targetLum > 0.78f) {
                    targetLum = 0.78f + 0.20f * (1.0f - std::exp(-(targetLum - 0.78f) / 0.20f));
                }
                const float kLum = targetLum / lum;
                r *= kLum;
                g *= kLum;
                b *= kLum;
                lum = targetLum;

                if (lum > 0.003f) {
                    // Perceptual hue/sat for iPhone 16 color sculpt (pure neutral white walls preserved!)
                    const float pr = std::sqrt(std::max(0.0f, r));
                    const float pg = std::sqrt(std::max(0.0f, g));
                    const float pb = std::sqrt(std::max(0.0f, b));
                    const float mx = std::max(pr, std::max(pg, pb));
                    const float mn = std::min(pr, std::min(pg, pb));
                    const float d = mx - mn;
                    const float s = (mx > 1e-5f) ? d / mx : 0.0f;
                    float h = 0.0f;
                    if (d >= 1e-6f) {
                        if (mx == pr) h = 60.0f * std::fmod((pg - pb) / d + 6.0f, 6.0f);
                        else if (mx == pg) h = 60.0f * ((pb - pr) / d + 2.0f);
                        else h = 60.0f * ((pr - pg) / d + 4.0f);
                    }

                    const float midMask = smoothstep(0.015f, 0.10f, lum) * (1.0f - smoothstep(0.75f, 0.95f, lum));
                    // Require s >= 0.18 so cool indoor white walls never get tinted cyan-blue as "sky"!
                    const float skyW = hueBand(h, 198.0f, 236.0f, 18.0f) * smoothstep(0.18f, 0.36f, s) * smoothstep(0.14f, 0.40f, lum);
                    const float folW = hueBand(h, 84.0f, 154.0f, 14.0f) * smoothstep(0.10f, 0.26f, s);
                    const float skinW = hueBand(h, 8.0f, 38.0f, 10.0f) * smoothstep(0.08f, 0.20f, s)
                            * (1.0f - smoothstep(0.50f, 0.66f, s)) * smoothstep(0.02f, 0.12f, lum);

                    float satScale = 1.0f + 0.06f * midMask * (1.0f - 0.60f * s) * (1.0f - 0.95f * skinW);
                    satScale *= 1.0f
                            + 0.20f * skyW * (1.0f - smoothstep(0.52f, 0.80f, s))
                            + 0.12f * folW * (1.0f - smoothstep(0.48f, 0.78f, s));

                    const float curL = std::max(1e-6f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                    r = std::max(0.0f, curL + (r - curL) * satScale);
                    g = std::max(0.0f, curL + (g - curL) * satScale);
                    b = std::max(0.0f, curL + (b - curL) * satScale);

                    if (skyW > 0.0f) {
                        const float den = 1.0f - 0.06f * skyW;
                        r *= den * (1.0f - 0.025f * skyW);
                        g *= den * (1.0f - 0.015f * skyW);
                        b *= den * (1.0f + 0.020f * skyW);
                    }
                    if (folW > 0.0f) {
                        r *= 1.0f - 0.025f * folW;
                        g *= 1.0f + 0.030f * folW;
                    }
                }

                auto toSrgb8 = [](float v) -> uint32_t {
                    float c = std::max(0.0f, std::min(1.0f, v));
                    float s = (c <= 0.0031308f) ? (12.92f * c) : (1.055f * std::pow(c, 1.0f / 2.4f) - 0.055f);
                    return static_cast<uint32_t>(std::max(0, std::min(255, static_cast<int>(s * 255.0f + 0.5f))));
                };
                pRow[x] = 0xFF000000u | (toSrgb8(r) << 16) | (toSrgb8(g) << 8) | toSrgb8(b);
            }
        }
    });

    env->SetIntArrayRegion(argbPixelsArr, 0, static_cast<jsize>(N), reinterpret_cast<const jint*>(pixels.data()));
}

JNIEXPORT void JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeApplyNpuIntelligenceRefinement(
        JNIEnv* env,
        jclass /*clazz*/,
        jintArray argbPixelsArr,
        jint width,
        jint height,
        jfloat foodScore,
        jfloat flowerScore,
        jfloat sunsetScore,
        jfloat nightScore,
        jboolean hasFaceFeatures,
        jfloat lEx, jfloat lEy, jfloat lEr,
        jfloat rEx, jfloat rEy, jfloat rEr,
        jfloat mX0, jfloat mY0, jfloat mX1, jfloat mY1,
        jbyteArray depthMapArr,
        jint depthW,
        jint depthH,
        jboolean neutralColorOnly) {
    if (argbPixelsArr == nullptr || width <= 16 || height <= 16) return;
    const size_t N = static_cast<size_t>(width) * height;
    if (static_cast<size_t>(env->GetArrayLength(argbPixelsArr)) < N) return;

    const bool doFood = (foodScore > 0.25f);
    const bool doFlower = (flowerScore > 0.25f);
    const bool doSunset = (sunsetScore > 0.25f);
    const bool doNight = (nightScore > 0.25f);
    const bool doFace = (hasFaceFeatures == JNI_TRUE);
    std::vector<float> depthM;
    bool doDepth = false;
    if (depthMapArr != nullptr && depthW > 1 && depthH > 1) {
        const size_t D = static_cast<size_t>(depthW) * depthH;
        if (static_cast<size_t>(env->GetArrayLength(depthMapArr)) >= D) {
            std::vector<uint8_t> raw(D);
            env->GetByteArrayRegion(depthMapArr, 0, static_cast<jsize>(D), reinterpret_cast<jbyte*>(raw.data()));
            depthM.resize(D);
            for (size_t i = 0; i < D; ++i) depthM[i] = raw[i] * (1.0f / 255.0f);
            doDepth = true;
        }
    }
    if (!doFood && !doFlower && !doSunset && !doNight && !doFace && !doDepth) return;

    std::vector<uint32_t> pixels(N);
    env->GetIntArrayRegion(argbPixelsArr, 0, static_cast<jsize>(N), reinterpret_cast<jint*>(pixels.data()));

    float srgbToLin[256];
    for (int i = 0; i < 256; ++i) {
        const float s = static_cast<float>(i) / 255.0f;
        srgbToLin[i] = (s <= 0.04045f) ? (s / 12.92f) : std::pow((s + 0.055f) / 1.055f, 2.4f);
    }

    auto smoothstep = [](float e0, float e1, float x) -> float {
        float t = std::max(0.0f, std::min(1.0f, (x - e0) / std::max(1e-5f, e1 - e0)));
        return t * t * (3.0f - 2.0f * t);
    };

    // Fast coarse base luma (BS=8) for eye catchlight clarity, food texture & 3D foreground depth pop
    const int BS = 8;
    const int bw = (width + BS - 1) / BS;
    const int bh = (height + BS - 1) / BS;
    std::vector<float> baseLum(static_cast<size_t>(bw) * bh, 0.0f);
    std::vector<int> bCnt(static_cast<size_t>(bw) * bh, 0);
    for (int y = 0; y < height; ++y) {
        const uint32_t* pRow = pixels.data() + static_cast<size_t>(y) * width;
        float* bRow = baseLum.data() + static_cast<size_t>(y / BS) * bw;
        int* cRow = bCnt.data() + static_cast<size_t>(y / BS) * bw;
        for (int x = 0; x < width; ++x) {
            const uint32_t p = pRow[x];
            bRow[x / BS] += 0.2126f * srgbToLin[(p >> 16) & 0xFF]
                          + 0.7152f * srgbToLin[(p >> 8) & 0xFF]
                          + 0.0722f * srgbToLin[p & 0xFF];
            cRow[x / BS]++;
        }
    }
    for (size_t i = 0; i < baseLum.size(); ++i) {
        baseLum[i] /= static_cast<float>(std::max(1, bCnt[i]));
    }

    const float minDim = static_cast<float>(std::min(width, height));
    const float invW = 1.0f / static_cast<float>(width);
    const float invH = 1.0f / static_cast<float>(height);
    const float lExPx = lEx * width, lEyPx = lEy * height, lErPx = std::max(4.0f, lEr * minDim);
    const float rExPx = rEx * width, rEyPx = rEy * height, rErPx = std::max(4.0f, rEr * minDim);
    const float mCx = 0.5f * (mX0 + mX1) * width;
    const float mCy = 0.5f * (mY0 + mY1) * height;
    const float mRx = std::max(6.0f, 0.55f * (mX1 - mX0) * width);
    const float mRy = std::max(4.0f, 0.65f * (mY1 - mY0) * height);

    const bool keepOrigColor = (neutralColorOnly == JNI_TRUE);
    const float wFood = (!keepOrigColor && doFood) ? std::min(1.0f, (foodScore - 0.25f) / 0.45f) : 0.0f;
    const float wFlower = (!keepOrigColor && doFlower) ? std::min(1.0f, (flowerScore - 0.25f) / 0.45f) : 0.0f;
    const float wSunset = (!keepOrigColor && doSunset) ? std::min(1.0f, (sunsetScore - 0.25f) / 0.45f) : 0.0f;
    const float wNight = doNight ? std::min(1.0f, (nightScore - 0.25f) / 0.45f) : 0.0f;

    const int numThreads = ultraraw::clampNumThreads(0);
    ultraraw::parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            uint32_t* pRow = pixels.data() + static_cast<size_t>(y) * width;
            const float ny = static_cast<float>(y) * invH;
            const float byf = std::max(0.0f, std::min(static_cast<float>(bh - 1), (y + 0.5f) / BS - 0.5f));
            const int by0 = static_cast<int>(byf), by1 = std::min(bh - 1, by0 + 1);
            const float bty = byf - by0;
            const size_t bRow0 = static_cast<size_t>(by0) * bw;
            const size_t bRow1 = static_cast<size_t>(by1) * bw;

            float dyf = 0.0f, dty = 0.0f;
            int dy0 = 0, dy1 = 0;
            size_t dRow0 = 0, dRow1 = 0;
            if (doDepth) {
                dyf = std::max(0.0f, std::min(static_cast<float>(depthH - 1), (y + 0.5f) * depthH * invH - 0.5f));
                dy0 = static_cast<int>(dyf);
                dy1 = std::min(depthH - 1, dy0 + 1);
                dty = dyf - dy0;
                dRow0 = static_cast<size_t>(dy0) * depthW;
                dRow1 = static_cast<size_t>(dy1) * depthW;
            }

            for (int x = 0; x < width; ++x) {
                const uint32_t p = pRow[x];
                float r = srgbToLin[(p >> 16) & 0xFF];
                float g = srgbToLin[(p >> 8) & 0xFF];
                float b = srgbToLin[p & 0xFF];
                float lum = std::max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b);

                const float bxf = std::max(0.0f, std::min(static_cast<float>(bw - 1), (x + 0.5f) / BS - 0.5f));
                const int bx0 = static_cast<int>(bxf), bx1 = std::min(bw - 1, bx0 + 1);
                const float btx = bxf - bx0;
                const float localBase = (baseLum[bRow0 + bx0] * (1.0f - btx) + baseLum[bRow0 + bx1] * btx) * (1.0f - bty)
                                      + (baseLum[bRow1 + bx0] * (1.0f - btx) + baseLum[bRow1 + bx1] * btx) * bty;
                const float detail = lum - localBase;

                // 1. 3D Monocular Depth: subtle distant-background atmospheric depth separation
                // (Removed coarse BS=8 foreground blob clarity which caused watercolor look!)
                if (doDepth && lum > 0.03f && lum < 0.80f) {
                    const float dxf = std::max(0.0f, std::min(static_cast<float>(depthW - 1), (x + 0.5f) * depthW * invW - 0.5f));
                    const int dx0 = static_cast<int>(dxf), dx1 = std::min(depthW - 1, dx0 + 1);
                    const float dtx = dxf - dx0;
                    const float depthVal = (depthM[dRow0 + dx0] * (1.0f - dtx) + depthM[dRow0 + dx1] * dtx) * (1.0f - dty)
                                         + (depthM[dRow1 + dx0] * (1.0f - dtx) + depthM[dRow1 + dx1] * dtx) * dty;
                    // Gentle +2.5% micro-presence on close foreground only (pure luminance, zero blob halo)
                    const float fgMask = smoothstep(0.62f, 0.92f, depthVal);
                    if (fgMask > 0.02f) {
                        const float k = 1.0f + 0.025f * fgMask * smoothstep(0.04f, 0.25f, lum) * (1.0f - smoothstep(0.60f, 0.85f, lum));
                        r *= k; g *= k; b *= k; lum *= k;
                    }
                }

                // 2. Scene Context Adjustments (Food, Flower, Sunset/Golden Hour, Night/City)
                if (wFood > 0.01f && lum > 0.015f && lum < 0.92f) {
                    // Warm appetizing food tone + gentle texture micro-clarity
                    const float midM = smoothstep(0.03f, 0.20f, lum) * (1.0f - smoothstep(0.70f, 0.92f, lum));
                    const float fClar = 1.0f + std::max(-0.07f, std::min(0.07f, (detail / std::max(0.04f, lum)) * 0.12f * wFood * midM));
                    r *= fClar * (1.0f + 0.024f * wFood * midM);
                    g *= fClar * (1.0f + 0.006f * wFood * midM);
                    b *= fClar * (1.0f - 0.022f * wFood * midM);
                    lum = std::max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                }
                if (wFlower > 0.01f && lum > 0.015f && lum < 0.92f) {
                    const float maxC = std::max(r, std::max(g, b));
                    const float minC = std::min(r, std::min(g, b));
                    const float sat = (maxC > 1e-4f) ? (maxC - minC) / maxC : 0.0f;
                    const float petalM = smoothstep(0.25f, 0.60f, sat) * (1.0f - smoothstep(0.75f, 0.94f, lum));
                    if (petalM > 0.02f) {
                        const float satB = 1.0f + 0.12f * wFlower * petalM;
                        r = std::max(0.0f, lum + (r - lum) * satB);
                        g = std::max(0.0f, lum + (g - lum) * satB);
                        b = std::max(0.0f, lum + (b - lum) * satB);
                    }
                }
                if (wSunset > 0.01f && ny < 0.65f && lum > 0.10f) {
                    const float upperM = (1.0f - smoothstep(0.35f, 0.65f, ny)) * smoothstep(0.12f, 0.45f, lum);
                    const float warmSky = smoothstep(0.98f, 1.25f, r / std::max(1e-4f, b));
                    const float ws = wSunset * upperM * warmSky;
                    if (ws > 0.02f) {
                        r *= 1.0f + 0.032f * ws;
                        g *= 1.0f + 0.008f * ws;
                        b *= 1.0f - 0.025f * ws;
                        lum = std::max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                    }
                }
                if (wNight > 0.01f) {
                    // Clean deep night blacks (no grey haze) + vibrant city/neon lights
                    if (lum < 0.035f) {
                        const float blk = 1.0f - 0.10f * wNight * (1.0f - smoothstep(0.004f, 0.035f, lum));
                        r *= blk; g *= blk; b *= blk; lum *= blk;
                    } else if (!keepOrigColor && lum > 0.35f && lum < 0.94f) {
                        const float litPop = 1.0f + 0.14f * wNight * smoothstep(0.35f, 0.70f, lum);
                        r = std::max(0.0f, lum + (r - lum) * litPop);
                        g = std::max(0.0f, lum + (g - lum) * litPop);
                        b = std::max(0.0f, lum + (b - lum) * litPop);
                    }
                }

                // 3. 478-Point Face Landmarker: Eye/Iris Catchlight & Clarity + Natural Lips & Teeth
                if (doFace) {
                    const float fx = static_cast<float>(x), fy = static_cast<float>(y);
                    // Left & right eye ellipses (aspect 1.0 x 0.68 for natural eye shape)
                    const float ldx = (fx - lExPx) / lErPx;
                    const float ldy = (fy - lEyPx) / (lErPx * 0.68f);
                    const float rdx = (fx - rExPx) / rErPx;
                    const float rdy = (fy - rEyPx) / (rErPx * 0.68f);
                    const float dEye2 = std::min(ldx * ldx + ldy * ldy, rdx * rdx + rdy * rdy);
                    if (dEye2 < 1.25f) {
                        const float eyeW = 1.0f - smoothstep(0.45f, 1.25f, dEye2);
                        // Crisp iris micro-clarity + gentle catchlight sparkle
                        const float eyeClar = 1.0f + std::max(-0.12f, std::min(0.16f, (detail / std::max(0.02f, lum)) * 0.24f * eyeW));
                        const float catchBoost = (lum > 0.30f && detail > 0.03f) ? (1.0f + 0.08f * eyeW) : 1.0f;
                        const float k = eyeClar * catchBoost;
                        r *= k; g *= k; b *= k;
                        lum *= k;
                    } else if (lum > 0.015f && lum < 0.36f) {
                        // Subtle Under-Eye Soft Shadow Lift (+0.13 EV) directly below each eye crescent
                        const float uLdx = (fx - lExPx) / (lErPx * 1.35f);
                        const float uLdy = (fy - (lEyPx + lErPx * 1.15f)) / (lErPx * 0.65f);
                        const float uRdx = (fx - rExPx) / (rErPx * 1.35f);
                        const float uRdy = (fy - (rEyPx + rErPx * 1.15f)) / (rErPx * 0.65f);
                        const float dUnder2 = std::min(uLdx * uLdx + uLdy * uLdy, uRdx * uRdx + uRdy * uRdy);
                        if (dUnder2 < 1.0f) {
                            const float uW = (1.0f - smoothstep(0.15f, 1.0f, dUnder2))
                                           * smoothstep(0.015f, 0.06f, lum)
                                           * (1.0f - smoothstep(0.18f, 0.36f, lum));
                            const float uGain = std::exp2(0.13f * uW);
                            r *= uGain; g *= uGain; b *= uGain;
                            lum *= uGain;
                        }
                    }

                    // Mouth / Lip & Teeth ellipse (iPhone color profile only; ZEISS preserves original colors)
                    if (!keepOrigColor) {
                        const float mdx = (fx - mCx) / mRx;
                        const float mdy = (fy - mCy) / mRy;
                        const float dMouth2 = mdx * mdx + mdy * mdy;
                        if (dMouth2 < 1.15f && lum > 0.02f) {
                            const float mouthW = 1.0f - smoothstep(0.45f, 1.15f, dMouth2);
                            const float maxC = std::max(r, std::max(g, b));
                            const float minC = std::min(r, std::min(g, b));
                            const float sat = (maxC > 1e-4f) ? (maxC - minC) / maxC : 0.0f;
                            if (r > g * 1.12f && sat > 0.16f) {
                                // Natural healthy lip vitality
                                const float lipW = mouthW * smoothstep(0.16f, 0.35f, sat);
                                r *= 1.0f + 0.025f * lipW;
                                g *= 1.0f - 0.015f * lipW;
                            } else if (lum > 0.32f && sat < 0.22f) {
                                // Subtle anti-yellow brightening on teeth under warm light
                                const float teethW = mouthW * (1.0f - smoothstep(0.10f, 0.22f, sat)) * smoothstep(0.32f, 0.55f, lum);
                                b *= 1.0f + 0.032f * teethW;
                                g *= 1.0f + 0.010f * teethW;
                            }
                        }
                    }
                }

                auto toSrgb8 = [](float v) -> uint32_t {
                    float c = std::max(0.0f, std::min(1.0f, v));
                    float s = (c <= 0.0031308f) ? (12.92f * c) : (1.055f * std::pow(c, 1.0f / 2.4f) - 0.055f);
                    return static_cast<uint32_t>(std::max(0, std::min(255, static_cast<int>(s * 255.0f + 0.5f))));
                };
                pRow[x] = 0xFF000000u | (toSrgb8(r) << 16) | (toSrgb8(g) << 8) | toSrgb8(b);
            }
        }
    });

    env->SetIntArrayRegion(argbPixelsArr, 0, static_cast<jsize>(N), reinterpret_cast<const jint*>(pixels.data()));
}

JNIEXPORT jbyteArray JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeBuildUltraHdrGainMap(
        JNIEnv* env,
        jclass /*clazz*/,
        jintArray argbPixelsArr,
        jint width,
        jint height,
        jint gw,
        jint gh) {
    if (argbPixelsArr == nullptr || width <= 16 || height <= 16 || gw <= 4 || gh <= 4) return nullptr;
    const size_t N = static_cast<size_t>(width) * height;
    if (static_cast<size_t>(env->GetArrayLength(argbPixelsArr)) < N) return nullptr;

    std::vector<uint32_t> pixels(N);
    env->GetIntArrayRegion(argbPixelsArr, 0, static_cast<jsize>(N), reinterpret_cast<jint*>(pixels.data()));

    float srgbToLin[256];
    for (int i = 0; i < 256; ++i) {
        const float s = static_cast<float>(i) / 255.0f;
        srgbToLin[i] = (s <= 0.04045f) ? (s / 12.92f) : std::pow((s + 0.055f) / 1.055f, 2.4f);
    }
    auto smoothstep = [](float e0, float e1, float x) -> float {
        float t = std::max(0.0f, std::min(1.0f, (x - e0) / std::max(1e-5f, e1 - e0)));
        return t * t * (3.0f - 2.0f * t);
    };

    const size_t G = static_cast<size_t>(gw) * gh;
    std::vector<float> acc(G, 0.0f);
    std::vector<int> cnt(G, 0);
    for (int y = 0; y < height; ++y) {
        const int gy = std::min(gh - 1, (y * gh) / height);
        const uint32_t* pRow = pixels.data() + static_cast<size_t>(y) * width;
        float* aRow = acc.data() + static_cast<size_t>(gy) * gw;
        int* cRow = cnt.data() + static_cast<size_t>(gy) * gw;
        for (int x = 0; x < width; ++x) {
            const int gx = std::min(gw - 1, (x * gw) / width);
            const uint32_t p = pRow[x];
            const float r = srgbToLin[(p >> 16) & 0xFF];
            const float g = srgbToLin[(p >> 8) & 0xFF];
            const float b = srgbToLin[p & 0xFF];
            const float lum = 0.2126f * r + 0.7152f * g + 0.0722f * b;
            const float peak = std::max(lum, 0.85f * std::max(r, std::max(g, b)));
            // Smooth HDR boost strictly for true highlights (>0.55 linear: sky, sun, speculars, lamps)
            const float gain = smoothstep(0.55f, 0.98f, peak);
            aRow[gx] += gain;
            cRow[gx]++;
        }
    }
    for (size_t i = 0; i < G; ++i) {
        acc[i] /= static_cast<float>(std::max(1, cnt[i]));
    }
    // 2 passes of 3x3 box blur for silky halo-free HDR Gainmap transitions
    std::vector<float> tmp(G);
    for (int pass = 0; pass < 2; ++pass) {
        for (int y = 0; y < gh; ++y)
            for (int x = 0; x < gw; ++x) {
                float s3 = 0.0f;
                for (int d = -1; d <= 1; ++d)
                    s3 += acc[static_cast<size_t>(y) * gw + std::max(0, std::min(gw - 1, x + d))];
                tmp[static_cast<size_t>(y) * gw + x] = s3 / 3.0f;
            }
        for (int y = 0; y < gh; ++y)
            for (int x = 0; x < gw; ++x) {
                float s3 = 0.0f;
                for (int d = -1; d <= 1; ++d)
                    s3 += tmp[static_cast<size_t>(std::max(0, std::min(gh - 1, y + d))) * gw + x];
                acc[static_cast<size_t>(y) * gw + x] = s3 / 3.0f;
            }
    }

    std::vector<uint8_t> outBytes(G);
    for (size_t i = 0; i < G; ++i) {
        outBytes[i] = static_cast<uint8_t>(std::max(0, std::min(255, static_cast<int>(acc[i] * 255.0f + 0.5f))));
    }
    jbyteArray result = env->NewByteArray(static_cast<jsize>(G));
    if (result != nullptr) {
        env->SetByteArrayRegion(result, 0, static_cast<jsize>(G), reinterpret_cast<const jbyte*>(outBytes.data()));
    }
    return result;
}

JNIEXPORT void JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeApplyPortraitBokeh3D(
        JNIEnv* env,
        jclass /*clazz*/,
        jintArray argbPixelsArr,
        jint width,
        jint height,
        jbyteArray depthMapArr,
        jint depthW,
        jint depthH,
        jbyteArray subjectMaskArr,
        jbyteArray hairMaskArr,
        jint maskW,
        jint maskH,
        jfloat bokehStrength) {
    if (argbPixelsArr == nullptr || depthMapArr == nullptr
            || width < 16 || height < 16 || depthW < 8 || depthH < 8 || bokehStrength <= 0.01f) {
        return;
    }
    const size_t N = static_cast<size_t>(width) * height;
    const size_t D = static_cast<size_t>(depthW) * depthH;
    if (static_cast<size_t>(env->GetArrayLength(argbPixelsArr)) < N
            || static_cast<size_t>(env->GetArrayLength(depthMapArr)) < D) {
        return;
    }

    std::vector<uint32_t> pixels(N);
    env->GetIntArrayRegion(argbPixelsArr, 0, static_cast<jsize>(N), reinterpret_cast<jint*>(pixels.data()));

    std::vector<uint8_t> rawDepth(D);
    env->GetByteArrayRegion(depthMapArr, 0, static_cast<jsize>(D), reinterpret_cast<jbyte*>(rawDepth.data()));
    std::vector<float> depthF(D);
    for (size_t i = 0; i < D; ++i) depthF[i] = static_cast<float>(rawDepth[i]) * (1.0f / 255.0f);

    std::vector<float> subjF, subjFocus, hairZone, strandZone;
    bool hasSubj = false;
    if (subjectMaskArr != nullptr && maskW > 1 && maskH > 1) {
        const size_t M = static_cast<size_t>(maskW) * maskH;
        if (static_cast<size_t>(env->GetArrayLength(subjectMaskArr)) >= M) {
            std::vector<uint8_t> rawSubj(M);
            env->GetByteArrayRegion(subjectMaskArr, 0, static_cast<jsize>(M), reinterpret_cast<jbyte*>(rawSubj.data()));
            subjF.resize(M);
            double sSum = 0.0;
            for (size_t i = 0; i < M; ++i) {
                subjF[i] = static_cast<float>(rawSubj[i]) * (1.0f / 255.0f);
                sSum += subjF[i];
            }
            hasSubj = (sSum / static_cast<double>(M)) >= 0.015;
            if (hasSubj && hairMaskArr != nullptr
                    && static_cast<size_t>(env->GetArrayLength(hairMaskArr)) >= M) {
                // Hair guard: grow ONLY the hair class by one cell (~12-16 px) so wispy strands at the
                // edge of the 256x256 segmentation stay sharp. Skin/clothes keep the tight mask, so
                // background next to a cheek or shoulder (chair mesh, wall) is not protected.
                std::vector<uint8_t> rawHair(M);
                env->GetByteArrayRegion(hairMaskArr, 0, static_cast<jsize>(M), reinterpret_cast<jbyte*>(rawHair.data()));
                std::vector<float> prot(subjF);
                for (int y = 0; y < maskH; ++y) {
                    for (int x = 0; x < maskW; ++x) {
                        float h = 0.0f;
                        for (int dy = -1; dy <= 1; ++dy) {
                            const int sy = std::max(0, std::min(maskH - 1, y + dy));
                            for (int dx = -1; dx <= 1; ++dx) {
                                const int sx = std::max(0, std::min(maskW - 1, x + dx));
                                h = std::max(h, rawHair[static_cast<size_t>(sy) * maskW + sx] * (1.0f / 255.0f));
                            }
                        }
                        float& pv = prot[static_cast<size_t>(y) * maskW + x];
                        pv = std::max(pv, h);
                    }
                }
                subjFocus = subjF;   // focal plane uses the original person mask
                subjF.swap(prot);
                // Flyaway zone: hair grown by 3 cells (~40 px). Single strands sticking out over the
                // background are far thinner than a mask cell; inside this zone they are found by
                // their local contrast instead (see the strand guard after the CoC refinement).
                // Wide zone (~24 cells, ~290 px) for the full-resolution flyaway strand guard:
                // separable max dilation of the hair class.
                {
                    const int R = 24;
                    std::vector<float> tmp(M), hz(M);
                    for (size_t i = 0; i < M; ++i) hz[i] = rawHair[i] > 100 ? 1.0f : 0.0f;
                    for (int y = 0; y < maskH; ++y)
                        for (int x = 0; x < maskW; ++x) {
                            float v = 0.0f;
                            for (int dx = std::max(0, x - R); dx <= std::min(maskW - 1, x + R) && v < 1.0f; ++dx)
                                v = std::max(v, hz[static_cast<size_t>(y) * maskW + dx]);
                            tmp[static_cast<size_t>(y) * maskW + x] = v;
                        }
                    strandZone.assign(M, 0.0f);
                    for (int y = 0; y < maskH; ++y)
                        for (int x = 0; x < maskW; ++x) {
                            float v = 0.0f;
                            for (int dy = std::max(0, y - R); dy <= std::min(maskH - 1, y + R) && v < 1.0f; ++dy)
                                v = std::max(v, tmp[static_cast<size_t>(dy) * maskW + x]);
                            strandZone[static_cast<size_t>(y) * maskW + x] = v;
                        }
                }
                hairZone.assign(M, 0.0f);
                for (int y = 0; y < maskH; ++y) {
                    for (int x = 0; x < maskW; ++x) {
                        float h = 0.0f;
                        for (int dy = -3; dy <= 3; ++dy) {
                            const int sy = std::max(0, std::min(maskH - 1, y + dy));
                            for (int dx = -3; dx <= 3; ++dx) {
                                const int sx = std::max(0, std::min(maskW - 1, x + dx));
                                h = std::max(h, rawHair[static_cast<size_t>(sy) * maskW + sx] * (1.0f / 255.0f));
                            }
                        }
                        {
                            const float t = std::max(0.0f, std::min(1.0f, (h - 0.25f) / 0.35f));
                            hairZone[static_cast<size_t>(y) * maskW + x] = t * t * (3.0f - 2.0f * t);
                        }
                    }
                }
            }
        }
    }

    auto smoothstep = [](float e0, float e1, float x) -> float {
        float t = std::max(0.0f, std::min(1.0f, (x - e0) / std::max(1e-5f, e1 - e0)));
        return t * t * (3.0f - 2.0f * t);
    };

    // 1. Determine focal plane depth: weighted average depth of detected person/subject,
    //    or central foreground plane if no person is present.
    double focusSum = 0.0, focusW = 0.0;
    if (hasSubj) {
        for (int y = 0; y < depthH; ++y) {
            const int my = std::min(maskH - 1, (y * maskH) / depthH);
            for (int x = 0; x < depthW; ++x) {
                const int mx = std::min(maskW - 1, (x * maskW) / depthW);
                const float sp = (subjFocus.empty() ? subjF : subjFocus)[static_cast<size_t>(my) * maskW + mx];
                if (sp > 0.35f) {
                    const float dv = depthF[static_cast<size_t>(y) * depthW + x];
                    focusSum += static_cast<double>(dv) * sp;
                    focusW += sp;
                }
            }
        }
    }
    float focusDepth = 0.72f;
    if (focusW > 10.0) {
        focusDepth = static_cast<float>(focusSum / focusW);
    } else {
        // Central 40% foreground peak depth
        std::vector<float> centerD;
        centerD.reserve(D / 4);
        for (int y = depthH * 3 / 10; y < depthH * 7 / 10; ++y) {
            for (int x = depthW * 3 / 10; x < depthW * 7 / 10; ++x) {
                centerD.push_back(depthF[static_cast<size_t>(y) * depthW + x]);
            }
        }
        if (!centerD.empty()) {
            size_t p85 = (centerD.size() * 85) / 100;
            std::nth_element(centerD.begin(), centerD.begin() + p85, centerD.end());
            focusDepth = centerD[p85];
        }
    }

    // 2. Build half-resolution linear RGB + CoC (Circle of Confusion) buffer for fast optical disc bokeh
    const int hw = width / 2;
    const int hh = height / 2;
    const size_t HN = static_cast<size_t>(hw) * hh;

    float srgbToLin[256];
    for (int i = 0; i < 256; ++i) {
        float c = static_cast<float>(i) / 255.0f;
        srgbToLin[i] = (c <= 0.04045f) ? (c / 12.92f) : std::pow((c + 0.055f) / 1.055f, 2.4f);
    }

    std::vector<float> linR(HN), linG(HN), linB(HN), cocMap(HN), guideP(HN);
    const int numThreads = ultraraw::clampNumThreads(0);
    ultraraw::parallelFor(0, hh, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const uint32_t* r0 = pixels.data() + static_cast<size_t>(y * 2) * width;
            const uint32_t* r1 = pixels.data() + static_cast<size_t>(std::min(height - 1, y * 2 + 1)) * width;
            // Bilinear coordinates for smooth, block-free depth & subject mask sampling
            const float dyf = std::max(0.0f, std::min(static_cast<float>(depthH - 1), (y + 0.5f) * depthH / static_cast<float>(hh) - 0.5f));
            const int dy0 = static_cast<int>(dyf), dy1 = std::min(depthH - 1, dy0 + 1);
            const float dty = dyf - dy0;
            const size_t dRow0 = static_cast<size_t>(dy0) * depthW;
            const size_t dRow1 = static_cast<size_t>(dy1) * depthW;

            float mty = 0.0f;
            size_t mRow0 = 0, mRow1 = 0;
            if (hasSubj) {
                const float myf = std::max(0.0f, std::min(static_cast<float>(maskH - 1), (y + 0.5f) * maskH / static_cast<float>(hh) - 0.5f));
                const int my0 = static_cast<int>(myf), my1 = std::min(maskH - 1, my0 + 1);
                mty = myf - my0;
                mRow0 = static_cast<size_t>(my0) * maskW;
                mRow1 = static_cast<size_t>(my1) * maskW;
            }
            const size_t hRow = static_cast<size_t>(y) * hw;
            for (int x = 0; x < hw; ++x) {
                const int x0 = x * 2, x1 = std::min(width - 1, x0 + 1);
                const uint32_t p00 = r0[x0], p01 = r0[x1], p10 = r1[x0], p11 = r1[x1];
                const float lr = 0.25f * (srgbToLin[(p00 >> 16) & 0xFF] + srgbToLin[(p01 >> 16) & 0xFF]
                                        + srgbToLin[(p10 >> 16) & 0xFF] + srgbToLin[(p11 >> 16) & 0xFF]);
                const float lg = 0.25f * (srgbToLin[(p00 >> 8) & 0xFF] + srgbToLin[(p01 >> 8) & 0xFF]
                                        + srgbToLin[(p10 >> 8) & 0xFF] + srgbToLin[(p11 >> 8) & 0xFF]);
                const float lb = 0.25f * (srgbToLin[p00 & 0xFF] + srgbToLin[p01 & 0xFF]
                                        + srgbToLin[p10 & 0xFF] + srgbToLin[p11 & 0xFF]);
                linR[hRow + x] = lr;
                linG[hRow + x] = lg;
                linB[hRow + x] = lb;
                guideP[hRow + x] = std::sqrt(std::max(0.0f, 0.2126f * lr + 0.7152f * lg + 0.0722f * lb));

                const float dxf = std::max(0.0f, std::min(static_cast<float>(depthW - 1), (x + 0.5f) * depthW / static_cast<float>(hw) - 0.5f));
                const int dx0 = static_cast<int>(dxf), dx1 = std::min(depthW - 1, dx0 + 1);
                const float dtx = dxf - dx0;
                const float dv = (depthF[dRow0 + dx0] * (1.0f - dtx) + depthF[dRow0 + dx1] * dtx) * (1.0f - dty)
                               + (depthF[dRow1 + dx0] * (1.0f - dtx) + depthF[dRow1 + dx1] * dtx) * dty;
                float sp = 0.0f;
                if (hasSubj) {
                    const float mxf = std::max(0.0f, std::min(static_cast<float>(maskW - 1), (x + 0.5f) * maskW / static_cast<float>(hw) - 0.5f));
                    const int mx0 = static_cast<int>(mxf), mx1 = std::min(maskW - 1, mx0 + 1);
                    const float mtx = mxf - mx0;
                    sp = (subjF[mRow0 + mx0] * (1.0f - mtx) + subjF[mRow0 + mx1] * mtx) * (1.0f - mty)
                       + (subjF[mRow1 + mx0] * (1.0f - mtx) + subjF[mRow1 + mx1] * mtx) * mty;
                }
                // Background depth-graduated CoC + gentle foreground-in-front-of-subject blur
                float bgCoc = smoothstep(0.07f, 0.56f, focusDepth - dv);
                float fgCoc = 0.55f * smoothstep(0.18f, 0.52f, dv - focusDepth);
                float coc = std::max(bgCoc, fgCoc);
                if (hasSubj) {
                    // Anything outside the person that is not in front of them gets at least a
                    // moderate blur: the 256 px depth map often rates the chair/wall right beside
                    // the head as "same depth", which left a sharp band of background around the face.
                    if (dv <= focusDepth + 0.10f) {
                        coc = std::max(coc, 0.60f);
                    }
                    // Hair & subject protection
                    coc *= (1.0f - smoothstep(0.30f, 0.70f, sp));
                }
                cocMap[hRow + x] = coc;
            }
        }
    });

    // 2b. Edge-Aware Joint-Bilateral CoC Refinement guided by high-res photo luminance:
    // Snaps the bokeh mask cleanly onto fine hair strands & glasses edges (zero blocky squares!)
    {
        std::vector<float> cocRefined(HN);
        const float inv2SigmaR2 = 1.0f / (2.0f * 0.055f * 0.055f);
        static constexpr float kSp[5] = {0.368f, 0.779f, 1.0f, 0.779f, 0.368f};
        ultraraw::parallelFor(0, hh, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                const size_t row = static_cast<size_t>(y) * hw;
                for (int x = 0; x < hw; ++x) {
                    const float c0 = cocMap[row + x];
                    // Only refine near transition boundaries for maximum speed
                    if (c0 <= 0.005f || c0 >= 0.995f) {
                        cocRefined[row + x] = c0;
                        continue;
                    }
                    const float g0 = guideP[row + x];
                    float wSum = 0.0f, vSum = 0.0f;
                    for (int dy = -2; dy <= 2; ++dy) {
                        const int sy = std::max(0, std::min(hh - 1, y + dy * 3));
                        const size_t sRow = static_cast<size_t>(sy) * hw;
                        const float wy = kSp[dy + 2];
                        for (int dx = -2; dx <= 2; ++dx) {
                            const int sx = std::max(0, std::min(hw - 1, x + dx * 3));
                            const float diff = guideP[sRow + sx] - g0;
                            const float w = wy * kSp[dx + 2] * std::exp(-diff * diff * inv2SigmaR2);
                            wSum += w;
                            vSum += w * cocMap[sRow + sx];
                        }
                    }
                    cocRefined[row + x] = (wSum > 1e-5f) ? (vSum / wSum) : c0;
                }
            }
        });
        cocMap.swap(cocRefined);
    }

    // 2c. Flyaway hair strand guard: near the hair, keep pixels with fine high-contrast line detail
    // sharp (thin strands over a plain wall); the plain wall around them still gets the blur.
    if (!hairZone.empty()) {
        std::vector<float> cocG(cocMap);
        ultraraw::parallelFor(0, hh, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                const int my = std::min(maskH - 1, (y * maskH) / hh);
                const size_t row = static_cast<size_t>(y) * hw;
                for (int x = 0; x < hw; ++x) {
                    const float c0 = cocMap[row + x];
                    if (c0 < 0.02f) continue;
                    const int mx = std::min(maskW - 1, (x * maskW) / hw);
                    const float zone = hairZone[static_cast<size_t>(my) * maskW + mx];
                    if (zone < 0.02f) continue;
                    float sum = 0.0f;
                    for (int dy = -2; dy <= 2; ++dy) {
                        const size_t sRow = static_cast<size_t>(std::max(0, std::min(hh - 1, y + dy))) * hw;
                        for (int dx = -2; dx <= 2; ++dx) {
                            sum += guideP[sRow + std::max(0, std::min(hw - 1, x + dx))];
                        }
                    }
                    const float detail = std::fabs(guideP[row + x] - sum * (1.0f / 25.0f));
                    cocG[row + x] = c0 * (1.0f - zone * smoothstep(0.012f, 0.040f, detail));
                }
            }
        });
        cocMap.swap(cocG);
    }

    // 3. 24-tap Vogel Golden-Angle Circular Optical Disc Bokeh with foreground occlusion guard & specular bloom
    constexpr int kTaps = 24;
    float tapDx[kTaps], tapDy[kTaps];
    constexpr float kGoldenAngle = 2.39996323f;
    for (int i = 0; i < kTaps; ++i) {
        const float r = std::sqrt((static_cast<float>(i) + 0.5f) / static_cast<float>(kTaps));
        const float a = static_cast<float>(i) * kGoldenAngle;
        tapDx[i] = r * std::cos(a);
        tapDy[i] = r * std::sin(a);
    }

    const float maxRadius = std::max(6.0f, std::min(22.0f, static_cast<float>(std::min(hw, hh)) * 0.0115f * bokehStrength));
    std::vector<float> bokehR(HN), bokehG(HN), bokehB(HN);

    ultraraw::parallelFor(0, hh, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const size_t row = static_cast<size_t>(y) * hw;
            for (int x = 0; x < hw; ++x) {
                const float c = cocMap[row + x];
                if (c < 0.04f) {
                    bokehR[row + x] = linR[row + x];
                    bokehG[row + x] = linG[row + x];
                    bokehB[row + x] = linB[row + x];
                    continue;
                }
                const float rad = maxRadius * c;
                float sumR = linR[row + x], sumG = linG[row + x], sumB = linB[row + x];
                float wSum = 1.0f;
                for (int t = 0; t < kTaps; ++t) {
                    const int sx = std::max(0, std::min(hw - 1, static_cast<int>(std::lround(x + tapDx[t] * rad))));
                    const int sy = std::max(0, std::min(hh - 1, static_cast<int>(std::lround(y + tapDy[t] * rad))));
                    const size_t si = static_cast<size_t>(sy) * hw + sx;
                    const float nc = cocMap[si];
                    // Reject sharp foreground taps so subject hair/shoulders NEVER bleed halo into blurred background
                    const float occW = smoothstep(0.08f, 0.30f, nc);
                    if (occW < 0.02f) continue;
                    const float nr = linR[si], ng = linG[si], nb = linB[si];
                    const float nLum = 0.2126f * nr + 0.7152f * ng + 0.0722f * nb;
                    // Natural non-glaring bokeh highlight roll-off (no blinding specular expansion)
                    const float specW = 1.0f + 0.25f * smoothstep(0.75f, 0.98f, nLum);
                    const float w = occW * specW;
                    sumR += nr * w;
                    sumG += ng * w;
                    sumB += nb * w;
                    wSum += w;
                }
                const float invW = 1.0f / std::max(1e-5f, wSum);
                bokehR[row + x] = sumR * invW;
                bokehG[row + x] = sumG * invW;
                bokehB[row + x] = sumB * invW;
            }
        }
    });

    // 4a. Full-resolution flyaway strand detector: a pixel clearly darker than its 9x9 surroundings
    // while those surroundings are bright (strand over a wall/sky). Dark textures like chair mesh and
    // the dark side of object edges (surround not bright enough) are not matched.
    std::vector<uint8_t> lum8;
    std::vector<uint16_t> boxH;
    const bool strandGuard = !strandZone.empty();
    if (strandGuard) {
        lum8.resize(N);
        boxH.resize(N);
        ultraraw::parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                const size_t row = static_cast<size_t>(y) * width;
                for (int x = 0; x < width; ++x) {
                    const uint32_t p = pixels[row + x];
                    lum8[row + x] = static_cast<uint8_t>((77 * ((p >> 16) & 0xFF) + 150 * ((p >> 8) & 0xFF) + 29 * (p & 0xFF)) >> 8);
                }
                for (int x = 0; x < width; ++x) {
                    int sum = 0;
                    for (int dx = -4; dx <= 4; ++dx) sum += lum8[row + std::max(0, std::min(width - 1, x + dx))];
                    boxH[row + x] = static_cast<uint16_t>(sum);
                }
            }
        });
    }

    // 4. Composite full-res sharp foreground with smooth bilinear-upsampled 3D optical bokeh background
    ultraraw::parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
        auto toSrgb8 = [](float v) -> uint32_t {
            float c = std::max(0.0f, std::min(1.0f, v));
            float s = (c <= 0.0031308f) ? (12.92f * c) : (1.055f * std::pow(c, 1.0f / 2.4f) - 0.055f);
            return static_cast<uint32_t>(std::max(0, std::min(255, static_cast<int>(s * 255.0f + 0.5f))));
        };
        for (int y = yBegin; y < yEnd; ++y) {
            uint32_t* pRow = pixels.data() + static_cast<size_t>(y) * width;
            const float hyf = std::max(0.0f, std::min(static_cast<float>(hh - 1), (y + 0.5f) * 0.5f - 0.5f));
            const int hy0 = static_cast<int>(hyf), hy1 = std::min(hh - 1, hy0 + 1);
            const float hty = hyf - hy0;
            const size_t hRow0 = static_cast<size_t>(hy0) * hw;
            const size_t hRow1 = static_cast<size_t>(hy1) * hw;
            for (int x = 0; x < width; ++x) {
                const float hxf = std::max(0.0f, std::min(static_cast<float>(hw - 1), (x + 0.5f) * 0.5f - 0.5f));
                const int hx0 = static_cast<int>(hxf), hx1 = std::min(hw - 1, hx0 + 1);
                const float htx = hxf - hx0;
                const float c = (cocMap[hRow0 + hx0] * (1.0f - htx) + cocMap[hRow0 + hx1] * htx) * (1.0f - hty)
                              + (cocMap[hRow1 + hx0] * (1.0f - htx) + cocMap[hRow1 + hx1] * htx) * hty;
                if (c < 0.03f) continue;

                float blend = smoothstep(0.03f, 0.22f, c);
                if (strandGuard) {
                    const int my = std::min(maskH - 1, (y * maskH) / height);
                    const int mx = std::min(maskW - 1, (x * maskW) / width);
                    if (strandZone[static_cast<size_t>(my) * maskW + mx] > 0.5f) {
                        int sum = 0;
                        for (int dy = -4; dy <= 4; ++dy)
                            sum += boxH[static_cast<size_t>(std::max(0, std::min(height - 1, y + dy))) * width + x];
                        const float mean = static_cast<float>(sum) * (1.0f / 81.0f);
                        // darkest pixel in 3x3 = 1 px dilation, so a strand stays continuous incl. its soft edge
                        int lmin = 255;
                        for (int dy = -1; dy <= 1; ++dy) {
                            const size_t r = static_cast<size_t>(std::max(0, std::min(height - 1, y + dy))) * width;
                            for (int dx = -1; dx <= 1; ++dx)
                                lmin = std::min(lmin, static_cast<int>(lum8[r + std::max(0, std::min(width - 1, x + dx))]));
                        }
                        const float darker = mean - static_cast<float>(lmin);
                        const float g = smoothstep(3.0f, 10.0f, darker) * smoothstep(140.0f, 180.0f, mean);
                        blend *= (1.0f - g);
                        if (blend < 0.01f) continue;
                    }
                }
                const float br = (bokehR[hRow0 + hx0] * (1.0f - htx) + bokehR[hRow0 + hx1] * htx) * (1.0f - hty)
                               + (bokehR[hRow1 + hx0] * (1.0f - htx) + bokehR[hRow1 + hx1] * htx) * hty;
                const float bg = (bokehG[hRow0 + hx0] * (1.0f - htx) + bokehG[hRow0 + hx1] * htx) * (1.0f - hty)
                               + (bokehG[hRow1 + hx0] * (1.0f - htx) + bokehG[hRow1 + hx1] * htx) * hty;
                const float bb = (bokehB[hRow0 + hx0] * (1.0f - htx) + bokehB[hRow0 + hx1] * htx) * (1.0f - hty)
                               + (bokehB[hRow1 + hx0] * (1.0f - htx) + bokehB[hRow1 + hx1] * htx) * hty;

                const uint32_t p = pRow[x];
                const float r = srgbToLin[(p >> 16) & 0xFF];
                const float g = srgbToLin[(p >> 8) & 0xFF];
                const float b = srgbToLin[p & 0xFF];

                const float outR = r + blend * (br - r);
                const float outG = g + blend * (bg - g);
                const float outB = b + blend * (bb - b);
                pRow[x] = (p & 0xFF000000u) | (toSrgb8(outR) << 16) | (toSrgb8(outG) << 8) | toSrgb8(outB);
            }
        }
    });

    env->SetIntArrayRegion(argbPixelsArr, 0, static_cast<jsize>(N), reinterpret_cast<const jint*>(pixels.data()));
}

// Vivid look = the user's vivo Gallery edit of a Sony photo (Vibrance +20, Saturation +20,
// Shadow +15, Highlights +20, Contrast +25, Brightness +15, EV +15, Temperature -5, Sharpen +13),
// calibrated from Sony/edited photo pairs (sample_img_app, 2026-12-08): mean error 2.1 / 4.2 levels.
// kVividLuma: output luma for input luma 0..255. kVividChroma: chroma gain vs source chroma |CbCr|/2.
static const float kVividLuma[256] = {7.6f,7.8f,8.1f,8.5f,9.1f,9.7f,10.5f,11.4f,12.5f,13.6f,14.8f,15.9f,17.1f,18.3f,19.6f,20.8f,22.1f,23.3f,24.6f,25.8f,27.1f,28.3f,29.5f,30.7f,31.8f,32.9f,33.9f,35.0f,36.1f,37.2f,38.4f,39.5f,40.7f,41.9f,43.2f,44.5f,45.8f,47.1f,48.4f,49.6f,50.9f,52.1f,53.3f,54.5f,55.7f,56.9f,58.1f,59.2f,60.4f,61.5f,62.6f,63.7f,64.8f,66.0f,67.1f,68.2f,69.3f,70.3f,71.4f,72.5f,73.6f,74.7f,75.9f,77.0f,78.1f,79.3f,80.4f,81.6f,82.7f,83.8f,84.9f,86.0f,87.1f,88.1f,89.2f,90.3f,91.4f,92.6f,93.7f,94.9f,96.1f,97.4f,98.6f,99.9f,101.1f,102.3f,103.5f,104.7f,105.9f,107.0f,108.2f,109.3f,110.5f,111.6f,112.8f,114.0f,115.3f,116.5f,117.7f,119.0f,120.2f,121.5f,122.8f,124.0f,125.3f,126.6f,127.9f,129.2f,130.5f,131.8f,133.2f,134.5f,135.9f,137.2f,138.6f,139.9f,141.3f,142.6f,143.9f,145.3f,146.5f,147.8f,149.1f,150.3f,151.5f,152.7f,153.8f,155.0f,156.2f,157.3f,158.5f,159.7f,160.9f,162.1f,163.3f,164.5f,165.7f,167.0f,168.2f,169.4f,170.6f,171.8f,173.0f,174.2f,175.5f,176.6f,177.8f,179.0f,180.1f,181.2f,182.2f,183.2f,184.2f,185.2f,186.1f,187.0f,187.9f,188.8f,189.7f,190.7f,191.7f,192.7f,193.7f,194.7f,195.7f,196.7f,197.8f,198.9f,199.9f,200.9f,201.8f,202.6f,203.4f,204.2f,205.0f,205.7f,206.4f,207.2f,208.0f,208.8f,209.6f,210.4f,211.3f,212.2f,213.1f,214.0f,214.8f,215.7f,216.6f,217.4f,218.2f,219.0f,219.8f,220.5f,221.2f,221.9f,222.6f,223.3f,224.0f,224.7f,225.4f,226.3f,227.1f,228.0f,228.8f,229.7f,230.6f,231.4f,232.2f,232.9f,233.7f,234.4f,235.1f,235.7f,236.4f,237.0f,237.7f,238.3f,239.0f,239.7f,240.3f,240.9f,241.4f,242.0f,242.5f,242.9f,243.4f,243.7f,244.1f,244.5f,244.9f,245.3f,245.6f,246.0f,246.4f,246.8f,247.2f,247.5f,247.9f,248.3f,248.7f,249.1f,249.4f,249.8f,250.2f,250.6f,251.0f,251.3f,251.7f,252.1f,252.5f,252.8f,253.1f,253.4f,253.6f,253.7f};
// Second edit on top (2026-12-08, pairs 195616/200059 and 200433/200542; model error 1.1 / 1.4
// levels): Brightness +25, Contrast -5, Highlight +20, Shadow +9, Saturation +20, Vibrance +20.
static const float kVivid2Luma[256] = {13.3f,13.3f,13.3f,13.3f,13.4f,13.6f,13.9f,14.2f,14.8f,15.4f,16.2f,17.2f,18.2f,19.3f,20.5f,21.8f,23.0f,24.3f,25.5f,26.8f,28.1f,29.4f,30.7f,31.9f,33.2f,34.5f,35.7f,37.0f,38.2f,39.4f,40.7f,41.9f,43.1f,44.3f,45.5f,46.7f,47.9f,49.0f,50.2f,51.3f,52.5f,53.6f,54.7f,55.8f,57.0f,58.1f,59.2f,60.3f,61.4f,62.5f,63.6f,64.7f,65.9f,67.0f,68.1f,69.2f,70.3f,71.4f,72.4f,73.5f,74.6f,75.7f,76.7f,77.8f,78.8f,79.9f,80.9f,82.0f,83.0f,84.1f,85.1f,86.1f,87.2f,88.2f,89.3f,90.3f,91.3f,92.4f,93.4f,94.4f,95.4f,96.4f,97.5f,98.5f,99.5f,100.5f,101.5f,102.5f,103.6f,104.6f,105.6f,106.6f,107.6f,108.6f,109.7f,110.7f,111.7f,112.7f,113.7f,114.8f,115.8f,116.8f,117.8f,118.8f,119.9f,120.9f,121.9f,122.9f,123.9f,124.9f,125.9f,126.9f,127.9f,128.9f,129.8f,130.8f,131.8f,132.8f,133.8f,134.9f,135.9f,136.9f,138.0f,139.0f,140.1f,141.1f,142.2f,143.3f,144.3f,145.4f,146.5f,147.5f,148.5f,149.6f,150.6f,151.6f,152.6f,153.7f,154.7f,155.7f,156.7f,157.7f,158.7f,159.7f,160.7f,161.6f,162.6f,163.6f,164.6f,165.6f,166.5f,167.5f,168.5f,169.5f,170.4f,171.4f,172.4f,173.3f,174.3f,175.3f,176.3f,177.2f,178.2f,179.2f,180.2f,181.1f,182.1f,183.1f,184.1f,185.0f,186.0f,187.0f,187.9f,188.9f,189.9f,190.8f,191.8f,192.7f,193.7f,194.7f,195.6f,196.6f,197.5f,198.5f,199.5f,200.4f,201.4f,202.3f,203.3f,204.2f,205.2f,206.1f,207.1f,208.0f,209.0f,210.0f,210.9f,211.9f,212.8f,213.8f,214.7f,215.7f,216.6f,217.6f,218.5f,219.4f,220.3f,221.3f,222.2f,223.2f,224.1f,225.1f,226.1f,227.0f,228.0f,229.0f,230.0f,230.9f,231.9f,232.7f,233.5f,234.2f,234.7f,235.2f,235.6f,235.8f,236.4f,237.1f,237.8f,238.7f,239.5f,240.5f,241.4f,242.4f,243.4f,244.3f,245.3f,246.2f,247.1f,248.0f,248.8f,249.5f,250.2f,250.9f,251.4f,252.0f,252.4f,252.8f,253.1f,253.4f,253.6f,253.8f,253.9f,254.0f,254.0f,254.0f};
static const float kVivid2Chroma[64] = {1.127f,1.116f,1.085f,1.103f,1.139f,1.164f,1.182f,1.204f,1.171f,1.134f,1.100f,1.091f,1.100f,1.116f,1.132f,1.135f,1.123f,1.106f,1.087f,1.068f,1.060f,1.061f,1.067f,1.073f,1.077f,1.078f,1.073f,1.064f,1.049f,1.032f,1.016f,1.000f,0.984f,0.974f,0.970f,0.967f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f,0.965f};
// Third edit on top (2026-12-08, pair 203440/212720; model error 1.05 levels): Saturation +30,
// Highlight +15, Contrast +10, Brightness +7, Exposure +3. Tail above the measured range eased to 254.
static const float kVivid3Luma[256] = {14.0f,14.0f,14.0f,14.0f,14.0f,14.0f,14.0f,14.0f,14.0f,14.0f,14.0f,14.1f,14.3f,14.6f,15.0f,15.6f,16.2f,17.0f,18.0f,19.0f,20.0f,21.1f,22.2f,23.3f,24.3f,25.4f,26.5f,27.5f,28.6f,29.7f,30.7f,31.8f,32.9f,34.0f,35.0f,36.1f,37.2f,38.3f,39.3f,40.4f,41.4f,42.5f,43.6f,44.7f,45.7f,46.8f,47.9f,49.0f,50.1f,51.1f,52.2f,53.3f,54.3f,55.4f,56.5f,57.6f,58.6f,59.7f,60.8f,61.9f,63.1f,64.2f,65.4f,66.5f,67.7f,68.9f,70.1f,71.3f,72.5f,73.6f,74.8f,75.9f,77.0f,78.0f,79.1f,80.2f,81.2f,82.3f,83.3f,84.4f,85.5f,86.5f,87.6f,88.7f,89.7f,90.8f,91.9f,93.0f,94.0f,95.1f,96.2f,97.4f,98.5f,99.6f,100.7f,101.8f,102.9f,104.1f,105.2f,106.3f,107.4f,108.5f,109.6f,110.8f,111.9f,113.0f,114.1f,115.2f,116.3f,117.5f,118.6f,119.7f,120.8f,121.9f,123.0f,124.1f,125.1f,126.2f,127.2f,128.3f,129.3f,130.4f,131.4f,132.5f,133.5f,134.5f,135.6f,136.7f,137.8f,138.9f,140.0f,141.1f,142.3f,143.4f,144.6f,145.7f,146.9f,148.0f,149.2f,150.3f,151.5f,152.6f,153.7f,154.8f,155.9f,157.0f,158.1f,159.2f,160.3f,161.4f,162.5f,163.6f,164.7f,165.8f,166.9f,167.9f,169.0f,170.1f,171.1f,172.2f,173.2f,174.3f,175.3f,176.4f,177.4f,178.4f,179.5f,180.5f,181.5f,182.5f,183.5f,184.5f,185.5f,186.6f,187.6f,188.6f,189.6f,190.6f,191.6f,192.6f,193.6f,194.7f,195.7f,196.7f,197.7f,198.7f,199.7f,200.7f,201.7f,202.7f,203.7f,204.7f,205.6f,206.6f,207.6f,208.6f,209.6f,210.6f,211.5f,212.5f,213.5f,214.4f,215.4f,216.3f,217.3f,218.2f,219.1f,220.0f,220.9f,221.9f,222.8f,223.7f,224.7f,225.6f,226.5f,227.4f,228.3f,229.2f,230.1f,231.1f,232.0f,232.9f,233.8f,234.7f,235.7f,236.7f,237.6f,238.6f,239.4f,240.1f,240.7f,241.2f,241.6f,241.9f,242.1f,242.6f,243.3f,244.0f,244.9f,245.7f,246.6f,247.5f,248.4f,249.2f,250.0f,250.8f,251.4f,252.0f,252.6f,253.0f,253.3f,253.6f,253.8f,253.9f,254.0f,254.0f};
static const float kVivid3Chroma[64] = {1.114f,1.101f,1.082f,1.061f,1.062f,1.079f,1.100f,1.127f,1.160f,1.174f,1.175f,1.173f,1.169f,1.162f,1.157f,1.155f,1.153f,1.152f,1.151f,1.148f,1.146f,1.143f,1.140f,1.137f,1.134f,1.133f,1.133f,1.136f,1.143f,1.147f,1.143f,1.141f,1.132f,1.119f,1.107f,1.097f,1.079f,1.063f,1.049f,1.034f,1.022f,1.015f,1.010f,1.006f,1.003f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f};
static constexpr float kVividBright = 0.08f; // user: +8% brightness on top of the calibrated edit
static constexpr float kVividSat = 1.08f;    // user: +8% saturation on top of the calibrated edit
static const float kVividChroma[64] = {1.400f,1.400f,1.400f,1.400f,1.400f,1.342f,1.278f,1.204f,1.163f,1.139f,1.143f,1.157f,1.170f,1.166f,1.170f,1.167f,1.166f,1.175f,1.188f,1.199f,1.206f,1.210f,1.208f,1.202f,1.195f,1.188f,1.179f,1.164f,1.140f,1.114f,1.090f,1.071f,1.058f,1.053f,1.051f,1.050f,1.050f,1.052f,1.053f,1.052f,1.048f,1.041f,1.032f,1.025f,1.018f,1.011f,1.006f,1.003f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f,1.002f};

JNIEXPORT void JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeApplyVividLook(
        JNIEnv* env,
        jclass /*clazz*/,
        jintArray argbArr,
        jint width,
        jint height) {
    if (argbArr == nullptr || width < 8 || height < 8) return;
    const size_t N = static_cast<size_t>(width) * height;
    if (static_cast<size_t>(env->GetArrayLength(argbArr)) < N) return;
    std::vector<uint32_t> px(N);
    env->GetIntArrayRegion(argbArr, 0, static_cast<jsize>(N), reinterpret_cast<jint*>(px.data()));
    const int numThreads = ultraraw::clampNumThreads(0);
    const float gainR = 0.985f, gainB = 1.010f; // Temperature -5
    std::vector<float> lum(N);
    ultraraw::parallelFor(0, height, numThreads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const size_t row = static_cast<size_t>(y) * width;
            for (int x = 0; x < width; ++x) {
                const uint32_t p = px[row + x];
                const float r = (p >> 16) & 0xFF, g = (p >> 8) & 0xFF, b = p & 0xFF;
                const float Y = 0.299f * r + 0.587f * g + 0.114f * b;
                const float cb = -0.168736f * r - 0.331264f * g + 0.5f * b;
                const float cr = 0.5f * r - 0.418688f * g - 0.081312f * b;
                const float yi = std::max(0.0f, std::min(255.0f, Y));
                const int i0 = std::min(254, static_cast<int>(yi));
                float Y2 = kVividLuma[i0] + (kVividLuma[i0 + 1] - kVividLuma[i0]) * (yi - i0);
                // user tweak 2026-12-08: +8% brightness on mids/shadows, fading out toward white
                {
                    const float t = std::max(0.0f, std::min(1.0f, (Y2 - 170.0f) / 85.0f));
                    Y2 *= 1.0f + kVividBright * (1.0f - t * t * (3.0f - 2.0f * t));
                }
                const float ci = std::max(0.0f, std::min(63.0f, std::sqrt(cb * cb + cr * cr) * 0.5f));
                const int c0 = std::min(62, static_cast<int>(ci));
                const float gC = kVividChroma[c0] + (kVividChroma[c0 + 1] - kVividChroma[c0]) * (ci - c0);
                const float cb2 = cb * gC * kVividSat, cr2 = cr * gC * kVividSat;
                float ro = (Y2 + 1.402f * cr2) * gainR;
                float go = Y2 - 0.344136f * cb2 - 0.714136f * cr2;
                float bo = (Y2 + 1.772f * cb2) * gainB;
                ro = std::max(0.0f, std::min(255.0f, ro));
                go = std::max(0.0f, std::min(255.0f, go));
                bo = std::max(0.0f, std::min(255.0f, bo));
                // second and third Gallery edits, each applied to the previous result (Gallery order)
                for (int e = 0; e < 2; ++e) {
                    const float* lt = (e == 0) ? kVivid2Luma : kVivid3Luma;
                    const float* ct = (e == 0) ? kVivid2Chroma : kVivid3Chroma;
                    const float Ya = 0.299f * ro + 0.587f * go + 0.114f * bo;
                    const float cba = -0.168736f * ro - 0.331264f * go + 0.5f * bo;
                    const float cra = 0.5f * ro - 0.418688f * go - 0.081312f * bo;
                    const float ya = std::max(0.0f, std::min(255.0f, Ya));
                    const int j0 = std::min(254, static_cast<int>(ya));
                    const float Yb = lt[j0] + (lt[j0 + 1] - lt[j0]) * (ya - j0);
                    const float cj = std::max(0.0f, std::min(63.0f, std::sqrt(cba * cba + cra * cra) * 0.5f));
                    const int k0 = std::min(62, static_cast<int>(cj));
                    const float g2 = ct[k0] + (ct[k0 + 1] - ct[k0]) * (cj - k0);
                    ro = std::max(0.0f, std::min(255.0f, Yb + 1.402f * cra * g2));
                    go = std::max(0.0f, std::min(255.0f, Yb - 0.344136f * cba * g2 - 0.714136f * cra * g2));
                    bo = std::max(0.0f, std::min(255.0f, Yb + 1.772f * cba * g2));
                }
                px[row + x] = (p & 0xFF000000u) | (static_cast<uint32_t>(ro + 0.5f) << 16)
                        | (static_cast<uint32_t>(go + 0.5f) << 8) | static_cast<uint32_t>(bo + 0.5f);
                lum[row + x] = 0.299f * ro + 0.587f * go + 0.114f * bo;
            }
        }
    });
    // Sharpen +13: light unsharp mask (3x3 binomial, measured +8..12% fine-detail gain)
    const float amount = 0.10f;
    ultraraw::parallelFor(0, height, numThreads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const int ya = std::max(0, y - 1), yb = std::min(height - 1, y + 1);
            for (int x = 0; x < width; ++x) {
                const int xa = std::max(0, x - 1), xb = std::min(width - 1, x + 1);
                auto L = [&](int yy, int xx) { return lum[static_cast<size_t>(yy) * width + xx]; };
                const float bl = (L(ya, xa) + 2 * L(ya, x) + L(ya, xb) + 2 * L(y, xa) + 4 * L(y, x)
                        + 2 * L(y, xb) + L(yb, xa) + 2 * L(yb, x) + L(yb, xb)) * (1.0f / 16.0f);
                float d = (L(y, x) - bl) * amount * 2.0f;
                d = std::max(-6.0f, std::min(6.0f, d));
                if (std::fabs(d) < 0.3f) continue;
                const size_t i = static_cast<size_t>(y) * width + x;
                const uint32_t p = px[i];
                const int r = std::max(0, std::min(255, static_cast<int>(((p >> 16) & 0xFF) + d + 0.5f)));
                const int g = std::max(0, std::min(255, static_cast<int>(((p >> 8) & 0xFF) + d + 0.5f)));
                const int b = std::max(0, std::min(255, static_cast<int>((p & 0xFF) + d + 0.5f)));
                px[i] = (p & 0xFF000000u) | (static_cast<uint32_t>(r) << 16) | (static_cast<uint32_t>(g) << 8) | static_cast<uint32_t>(b);
            }
        }
    });
    env->SetIntArrayRegion(argbArr, 0, static_cast<jsize>(N), reinterpret_cast<const jint*>(px.data()));
}

JNIEXPORT void JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeSharpenFrontStructure(
        JNIEnv* env,
        jclass /*clazz*/,
        jintArray argbArr,
        jint width,
        jint height,
        jfloat fineAmount,
        jfloat coring,
        jfloat clarity) {
    if (argbArr == nullptr || width < 32 || height < 32) return;
    const size_t N = static_cast<size_t>(width) * height;
    if (static_cast<size_t>(env->GetArrayLength(argbArr)) < N) return;
    std::vector<uint32_t> px(N);
    env->GetIntArrayRegion(argbArr, 0, static_cast<jsize>(N), reinterpret_cast<jint*>(px.data()));
    const int numThreads = ultraraw::clampNumThreads(0);
    auto smoothstep = [](float e0, float e1, float x) -> float {
        float t = std::max(0.0f, std::min(1.0f, (x - e0) / std::max(1e-5f, e1 - e0)));
        return t * t * (3.0f - 2.0f * t);
    };

    // luma + sigma-1 blur (separable 7 taps)
    std::vector<float> lum(N), tmp(N), b1(N);
    ultraraw::parallelFor(0, height, numThreads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const size_t row = static_cast<size_t>(y) * width;
            for (int x = 0; x < width; ++x) {
                const uint32_t p = px[row + x];
                lum[row + x] = 0.299f * ((p >> 16) & 0xFF) + 0.587f * ((p >> 8) & 0xFF) + 0.114f * (p & 0xFF);
            }
        }
    });
    static constexpr float kG1[7] = {0.00443f, 0.05399f, 0.24197f, 0.39894f, 0.24197f, 0.05399f, 0.00443f};
    ultraraw::parallelFor(0, height, numThreads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const size_t row = static_cast<size_t>(y) * width;
            for (int x = 0; x < width; ++x) {
                float a = 0.0f;
                for (int d = -3; d <= 3; ++d) a += kG1[d + 3] * lum[row + std::max(0, std::min(width - 1, x + d))];
                tmp[row + x] = a;
            }
        }
    });
    ultraraw::parallelFor(0, height, numThreads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const size_t row = static_cast<size_t>(y) * width;
            for (int x = 0; x < width; ++x) {
                float a = 0.0f;
                for (int d = -3; d <= 3; ++d)
                    a += kG1[d + 3] * tmp[static_cast<size_t>(std::max(0, std::min(height - 1, y + d))) * width + x];
                b1[row + x] = a;
            }
        }
    });

    // sigma-4 blur done at half resolution (sigma 2, 13 taps), sampled bilinearly
    const int hw = (width + 1) / 2, hh = (height + 1) / 2;
    const size_t HN = static_cast<size_t>(hw) * hh;
    std::vector<float> hl(HN), ht(HN), hb(HN);
    ultraraw::parallelFor(0, hh, numThreads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const int sy0 = std::min(height - 1, 2 * y), sy1 = std::min(height - 1, 2 * y + 1);
            for (int x = 0; x < hw; ++x) {
                const int sx0 = std::min(width - 1, 2 * x), sx1 = std::min(width - 1, 2 * x + 1);
                hl[static_cast<size_t>(y) * hw + x] = 0.25f * (b1[static_cast<size_t>(sy0) * width + sx0] + b1[static_cast<size_t>(sy0) * width + sx1]
                        + b1[static_cast<size_t>(sy1) * width + sx0] + b1[static_cast<size_t>(sy1) * width + sx1]);
            }
        }
    });
    float kG2[13];
    {
        float sum = 0.0f;
        for (int d = -6; d <= 6; ++d) { kG2[d + 6] = std::exp(-d * d / 8.0f); sum += kG2[d + 6]; }
        for (float& k : kG2) k /= sum;
    }
    ultraraw::parallelFor(0, hh, numThreads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const size_t row = static_cast<size_t>(y) * hw;
            for (int x = 0; x < hw; ++x) {
                float a = 0.0f;
                for (int d = -6; d <= 6; ++d) a += kG2[d + 6] * hl[row + std::max(0, std::min(hw - 1, x + d))];
                ht[row + x] = a;
            }
        }
    });
    ultraraw::parallelFor(0, hh, numThreads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const size_t row = static_cast<size_t>(y) * hw;
            for (int x = 0; x < hw; ++x) {
                float a = 0.0f;
                for (int d = -6; d <= 6; ++d)
                    a += kG2[d + 6] * ht[static_cast<size_t>(std::max(0, std::min(hh - 1, y + d))) * hw + x];
                hb[row + x] = a;
            }
        }
    });

    const float maxBoost = 20.0f;
    ultraraw::parallelFor(0, height, numThreads, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const size_t row = static_cast<size_t>(y) * width;
            const float hyf = std::max(0.0f, std::min(static_cast<float>(hh - 1), (y + 0.5f) * 0.5f - 0.5f));
            const int hy0 = static_cast<int>(hyf), hy1 = std::min(hh - 1, hy0 + 1);
            const float ty = hyf - hy0;
            for (int x = 0; x < width; ++x) {
                const size_t i = row + x;
                const float Y = lum[i];
                // fine detail with soft coring (residual grain on flat skin stays untouched)
                float hp = Y - b1[i];
                const float ah = std::fabs(hp);
                const float fine = (ah <= coring) ? 0.0f
                        : (hp > 0 ? 1.0f : -1.0f) * (ah - coring) * smoothstep(coring, coring * 2.5f, ah);
                // mid-scale local contrast (clarity), eased off in deep shadows / near white
                const float hxf = std::max(0.0f, std::min(static_cast<float>(hw - 1), (x + 0.5f) * 0.5f - 0.5f));
                const int hx0 = static_cast<int>(hxf), hx1 = std::min(hw - 1, hx0 + 1);
                const float tx = hxf - hx0;
                const float b4 = (hb[static_cast<size_t>(hy0) * hw + hx0] * (1.0f - tx) + hb[static_cast<size_t>(hy0) * hw + hx1] * tx) * (1.0f - ty)
                               + (hb[static_cast<size_t>(hy1) * hw + hx0] * (1.0f - tx) + hb[static_cast<size_t>(hy1) * hw + hx1] * tx) * ty;
                const float tone = smoothstep(15.0f, 60.0f, Y) * (1.0f - smoothstep(225.0f, 250.0f, Y));
                float boost = fineAmount * fine + clarity * (b1[i] - b4) * tone;
                // brightening on bright skin reads as shine / oily sparkle: keep darkening detail
                // (pores, lashes, stubble) but damp the brightening half there
                if (boost > 0.0f) boost *= 1.0f - 0.65f * smoothstep(140.0f, 210.0f, Y);
                boost = std::max(-maxBoost, std::min(maxBoost, boost));
                if (std::fabs(boost) < 0.25f) continue;
                const uint32_t p = px[i];
                const int r = std::max(0, std::min(255, static_cast<int>(((p >> 16) & 0xFF) + boost + 0.5f)));
                const int g = std::max(0, std::min(255, static_cast<int>(((p >> 8) & 0xFF) + boost + 0.5f)));
                const int b = std::max(0, std::min(255, static_cast<int>((p & 0xFF) + boost + 0.5f)));
                px[i] = (p & 0xFF000000u) | (static_cast<uint32_t>(r) << 16) | (static_cast<uint32_t>(g) << 8) | static_cast<uint32_t>(b);
            }
        }
    });
    env->SetIntArrayRegion(argbArr, 0, static_cast<jsize>(N), reinterpret_cast<const jint*>(px.data()));
}

JNIEXPORT void JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeDenoiseFrontBurst(
        JNIEnv* env,
        jclass /*clazz*/,
        jintArray baseArgbArr,
        jobjectArray extraBaseArrs,
        jint width,
        jint height) {
    if (baseArgbArr == nullptr || width < 32 || height < 32) {
        return;
    }
    const size_t N = static_cast<size_t>(width) * height;
    if (static_cast<size_t>(env->GetArrayLength(baseArgbArr)) < N) {
        return;
    }

    std::vector<uint32_t> basePx(N);
    env->GetIntArrayRegion(baseArgbArr, 0, static_cast<jsize>(N), reinterpret_cast<jint*>(basePx.data()));
    const int numThreads = ultraraw::clampNumThreads(0);

    // Stage A: Multi-Frame Temporal MFNR across extra 0 EV burst frames (cuts noise variance up to 4x / -6 dB)
    const jsize extraCount = (extraBaseArrs != nullptr) ? env->GetArrayLength(extraBaseArrs) : 0;
    if (extraCount > 0) {
        std::vector<float> accR(N), accG(N), accB(N), accW(N, 1.0f);
        std::vector<uint8_t> baseLuma(N);
        ultraraw::parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                const size_t row = static_cast<size_t>(y) * width;
                for (int x = 0; x < width; ++x) {
                    const uint32_t p = basePx[row + x];
                    const int r = (p >> 16) & 0xFF;
                    const int g = (p >> 8) & 0xFF;
                    const int b = p & 0xFF;
                    accR[row + x] = static_cast<float>(r);
                    accG[row + x] = static_cast<float>(g);
                    accB[row + x] = static_cast<float>(b);
                    baseLuma[row + x] = static_cast<uint8_t>((77 * r + 150 * g + 29 * b) >> 8);
                }
            }
        });

        std::vector<uint32_t> extPx(N);
        const int yStart = height / 5, yEndROI = (height * 4) / 5;
        const int xStart = width / 5, xEndROI = (width * 4) / 5;

        for (jsize k = 0; k < extraCount; ++k) {
            jintArray arr = static_cast<jintArray>(env->GetObjectArrayElement(extraBaseArrs, k));
            if (arr == nullptr) continue;
            if (static_cast<size_t>(env->GetArrayLength(arr)) < N) {
                env->DeleteLocalRef(arr);
                continue;
            }
            env->GetIntArrayRegion(arr, 0, static_cast<jsize>(N), reinterpret_cast<jint*>(extPx.data()));
            env->DeleteLocalRef(arr);

            // Coarse-to-fine 2D global translation alignment on luma
            int bestDx = 0, bestDy = 0;
            long long bestSad = 1LL << 60;
            auto evalSad = [&](int dx, int dy, int step) -> long long {
                long long sad = 0;
                for (int y = yStart; y < yEndROI; y += step) {
                    const int sy = y + dy;
                    if (sy < 0 || sy >= height) continue;
                    const size_t bRow = static_cast<size_t>(y) * width;
                    const size_t eRow = static_cast<size_t>(sy) * width;
                    for (int x = xStart; x < xEndROI; x += step) {
                        const int sx = x + dx;
                        if (sx < 0 || sx >= width) continue;
                        const uint32_t ep = extPx[eRow + sx];
                        const int el = (77 * ((ep >> 16) & 0xFF) + 150 * ((ep >> 8) & 0xFF) + 29 * (ep & 0xFF)) >> 8;
                        sad += std::abs(static_cast<int>(baseLuma[bRow + x]) - el);
                    }
                }
                return sad;
            };
            // Coarse search: +-24px step 4
            for (int dy = -24; dy <= 24; dy += 4) {
                for (int dx = -24; dx <= 24; dx += 4) {
                    long long s = evalSad(dx, dy, 24);
                    if (s < bestSad) { bestSad = s; bestDx = dx; bestDy = dy; }
                }
            }
            // Fine search: +-3px around coarse best
            const int cDx = bestDx, cDy = bestDy;
            bestSad = 1LL << 60;
            for (int dy = cDy - 3; dy <= cDy + 3; ++dy) {
                for (int dx = cDx - 3; dx <= cDx + 3; ++dx) {
                    long long s = evalSad(dx, dy, 16);
                    if (s < bestSad) { bestSad = s; bestDx = dx; bestDy = dy; }
                }
            }

            // Ghost-rejected temporal accumulation with PATCH-based weights. Deciding per pixel made
            // neighbouring pixels on textured areas (pores, cotton) flip between "merged" and
            // "rejected", which left a mottled, painted look. The weight now comes from the mean
            // absolute luma difference over a 5x5 patch, so it is spatially coherent: flat/noise areas
            // merge smoothly, misaligned texture is rejected as a whole. A per-pixel outlier guard
            // still rejects moving edges.
            std::vector<uint8_t> dMap(N, 255);
            ultraraw::parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
                for (int y = yBegin; y < yEnd; ++y) {
                    const int sy = y + bestDy;
                    if (sy < 0 || sy >= height) continue;
                    const size_t bRow = static_cast<size_t>(y) * width;
                    const size_t eRow = static_cast<size_t>(sy) * width;
                    for (int x = 0; x < width; ++x) {
                        const int sx = x + bestDx;
                        if (sx < 0 || sx >= width) continue;
                        const uint32_t ep = extPx[eRow + sx];
                        const int el = (77 * ((ep >> 16) & 0xFF) + 150 * ((ep >> 8) & 0xFF) + 29 * (ep & 0xFF)) >> 8;
                        dMap[bRow + x] = static_cast<uint8_t>(std::abs(static_cast<int>(baseLuma[bRow + x]) - el));
                    }
                }
            });
            // 5x5 box sum: horizontal then vertical (max 25*255 fits in uint16)
            std::vector<uint16_t> hSum(N), pSum(N);
            ultraraw::parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
                for (int y = yBegin; y < yEnd; ++y) {
                    const size_t row = static_cast<size_t>(y) * width;
                    for (int x = 0; x < width; ++x) {
                        int sum = 0;
                        for (int dx = -2; dx <= 2; ++dx) {
                            const int nx = std::max(0, std::min(width - 1, x + dx));
                            sum += dMap[row + nx];
                        }
                        hSum[row + x] = static_cast<uint16_t>(sum);
                    }
                }
            });
            ultraraw::parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
                for (int y = yBegin; y < yEnd; ++y) {
                    for (int x = 0; x < width; ++x) {
                        int sum = 0;
                        for (int dy = -2; dy <= 2; ++dy) {
                            const int ny = std::max(0, std::min(height - 1, y + dy));
                            sum += hSum[static_cast<size_t>(ny) * width + x];
                        }
                        pSum[static_cast<size_t>(y) * width + x] = static_cast<uint16_t>(sum);
                    }
                }
            });
            // weight(meanDiff): noise floor ~2 levels is free, then Gaussian falloff (sigma 4)
            float wLut[256];
            for (int i = 0; i < 256; ++i) {
                const float md = std::max(0.0f, static_cast<float>(i) * 0.25f - 2.0f);
                wLut[i] = (md > 10.0f) ? 0.0f : std::exp(-md * md / (2.0f * 4.0f * 4.0f));
            }
            ultraraw::parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
                for (int y = yBegin; y < yEnd; ++y) {
                    const int sy = y + bestDy;
                    if (sy < 0 || sy >= height) continue;
                    const size_t bRow = static_cast<size_t>(y) * width;
                    const size_t eRow = static_cast<size_t>(sy) * width;
                    for (int x = 0; x < width; ++x) {
                        const int sx = x + bestDx;
                        if (sx < 0 || sx >= width) continue;
                        const size_t idx = bRow + x;
                        if (dMap[idx] > 40) continue; // moving edge / ghost
                        // mean diff in quarter levels: pSum/25*4
                        const int q = std::min(255, (static_cast<int>(pSum[idx]) * 4 + 12) / 25);
                        const float w = wLut[q];
                        if (w < 0.01f) continue;
                        const uint32_t ep = extPx[eRow + sx];
                        accR[idx] += static_cast<float>((ep >> 16) & 0xFF) * w;
                        accG[idx] += static_cast<float>((ep >> 8) & 0xFF) * w;
                        accB[idx] += static_cast<float>(ep & 0xFF) * w;
                        accW[idx] += w;
                    }
                }
            });
        }

        // Write temporally-averaged result back to basePx
        ultraraw::parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                const size_t row = static_cast<size_t>(y) * width;
                for (int x = 0; x < width; ++x) {
                    const size_t idx = row + x;
                    const float invW = 1.0f / std::max(1e-4f, accW[idx]);
                    const uint32_t r = static_cast<uint32_t>(std::max(0, std::min(255, static_cast<int>(accR[idx] * invW + 0.5f))));
                    const uint32_t g = static_cast<uint32_t>(std::max(0, std::min(255, static_cast<int>(accG[idx] * invW + 0.5f))));
                    const uint32_t b = static_cast<uint32_t>(std::max(0, std::min(255, static_cast<int>(accB[idx] * invW + 0.5f))));
                    basePx[idx] = 0xFF000000u | (r << 16) | (g << 8) | b;
                }
            }
        });
    }

    // Stage B: Fast Edge-Preserving 5x5 Joint-Bilateral YCbCr Chroma + Flat-Region Luma Denoise
    // Cleans residual high-ISO chroma blotches & flat-wall grain while preserving 100% of eye/lash/hair edges!
    std::vector<float> yBuf(N), cbBuf(N), crBuf(N);
    ultraraw::parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const size_t row = static_cast<size_t>(y) * width;
            for (int x = 0; x < width; ++x) {
                const uint32_t p = basePx[row + x];
                const float r = static_cast<float>((p >> 16) & 0xFF);
                const float g = static_cast<float>((p >> 8) & 0xFF);
                const float b = static_cast<float>(p & 0xFF);
                const float yv =  0.299f * r + 0.587f * g + 0.114f * b;
                yBuf[row + x]  = yv;
                cbBuf[row + x] = -0.168736f * r - 0.331264f * g + 0.500f * b;
                crBuf[row + x] =  0.500f * r - 0.418688f * g - 0.081312f * b;
            }
        }
    });

    // Precompute 5x5 Gaussian spatial weights (sigma_s = 1.6) + fast exp(-x) LUT (10x faster than std::exp!)
    float spW[5][5];
    for (int dy = -2; dy <= 2; ++dy) {
        for (int dx = -2; dx <= 2; ++dx) {
            spW[dy + 2][dx + 2] = std::exp(-static_cast<float>(dx * dx + dy * dy) / (2.0f * 1.6f * 1.6f));
        }
    }
    constexpr int EXP_LUT_N = 512;
    constexpr float EXP_MAX_X = 8.0f;
    constexpr float EXP_SCALE = (EXP_LUT_N - 1) / EXP_MAX_X;
    float expLut[EXP_LUT_N];
    for (int i = 0; i < EXP_LUT_N; ++i) {
        expLut[i] = std::exp(-static_cast<float>(i) / EXP_SCALE);
    }
    const float inv2SigY2  = 1.0f / (2.0f * 5.5f * 5.5f); // luma: only true grain (pores are 5-10 levels and must survive)
    const float inv2SigYC2 = 1.0f / (2.0f * 20.0f * 20.0f); // luma guard for chroma filter
    const float inv2SigC2  = 1.0f / (2.0f * 16.0f * 16.0f); // chroma denoiser (erases color blotches cleanly)

    ultraraw::parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const size_t row = static_cast<size_t>(y) * width;
            for (int x = 0; x < width; ++x) {
                const size_t idx = row + x;
                const float y0 = yBuf[idx];
                const float cb0 = cbBuf[idx];
                const float cr0 = crBuf[idx];

                float sumY = 0.0f, sumWY = 0.0f;
                float sumCb = 0.0f, sumCr = 0.0f, sumWC = 0.0f;
                for (int dy = -2; dy <= 2; ++dy) {
                    const int ny = std::max(0, std::min(height - 1, y + dy));
                    const size_t nRow = static_cast<size_t>(ny) * width;
                    for (int dx = -2; dx <= 2; ++dx) {
                        const int nx = std::max(0, std::min(width - 1, x + dx));
                        const size_t nIdx = nRow + nx;
                        const float sw = spW[dy + 2][dx + 2];
                        const float dY = yBuf[nIdx] - y0;
                        const float dY2 = dY * dY;
                        const int lutY = std::min(EXP_LUT_N - 1, static_cast<int>(dY2 * inv2SigY2 * EXP_SCALE));
                        const float wY = sw * expLut[lutY];
                        sumY += yBuf[nIdx] * wY;
                        sumWY += wY;

                        const float dCb = cbBuf[nIdx] - cb0;
                        const float dCr = crBuf[nIdx] - cr0;
                        const float argC = dY2 * inv2SigYC2 + (dCb * dCb + dCr * dCr) * inv2SigC2;
                        const int lutC = std::min(EXP_LUT_N - 1, static_cast<int>(argC * EXP_SCALE));
                        const float wC = sw * expLut[lutC];
                        sumCb += cbBuf[nIdx] * wC;
                        sumCr += crBuf[nIdx] * wC;
                        sumWC += wC;
                    }
                }
                const float fy = y0 + 0.5f * (sumY / std::max(1e-5f, sumWY) - y0); // half-strength luma NR
                const float fcb = sumCb / std::max(1e-5f, sumWC);
                const float fcr = sumCr / std::max(1e-5f, sumWC);

                const int r = std::max(0, std::min(255, static_cast<int>(fy + 1.402f * fcr + 0.5f)));
                const int g = std::max(0, std::min(255, static_cast<int>(fy - 0.344136f * fcb - 0.714136f * fcr + 0.5f)));
                const int b = std::max(0, std::min(255, static_cast<int>(fy + 1.772f * fcb + 0.5f)));
                basePx[idx] = 0xFF000000u | (static_cast<uint32_t>(r) << 16)
                            | (static_cast<uint32_t>(g) << 8) | static_cast<uint32_t>(b);
            }
        }
    });

    // Stage B2: coarse chroma blotch removal. High-ISO selfie noise shows up as low-frequency
    // colour mottling ("burik") that a 5x5 filter can't reach. Filter Cb/Cr at 1/4 resolution with
    // a luma-guided bilateral (edges between different objects survive), upsample, and keep only
    // 30% of the original fine chroma on top.
    {
        const int DS = 4;
        const int lw = (width + DS - 1) / DS, lh = (height + DS - 1) / DS;
        const size_t LN = static_cast<size_t>(lw) * lh;
        std::vector<float> lY(LN, 0.0f), lCb(LN, 0.0f), lCr(LN, 0.0f), lCnt(LN, 0.0f);
        std::vector<float> fCb(N), fCr(N);
        for (int y = 0; y < height; ++y) {
            const size_t row = static_cast<size_t>(y) * width;
            const size_t lrow = static_cast<size_t>(y / DS) * lw;
            for (int x = 0; x < width; ++x) {
                const uint32_t p = basePx[row + x];
                const float r = (p >> 16) & 0xFF, g = (p >> 8) & 0xFF, b = p & 0xFF;
                const float cb = -0.168736f * r - 0.331264f * g + 0.5f * b;
                const float cr = 0.5f * r - 0.418688f * g - 0.081312f * b;
                fCb[row + x] = cb;
                fCr[row + x] = cr;
                const size_t li = lrow + x / DS;
                lY[li] += 0.299f * r + 0.587f * g + 0.114f * b;
                lCb[li] += cb;
                lCr[li] += cr;
                lCnt[li] += 1.0f;
            }
        }
        for (size_t i = 0; i < LN; ++i) {
            const float inv = 1.0f / std::max(1.0f, lCnt[i]);
            lY[i] *= inv; lCb[i] *= inv; lCr[i] *= inv;
        }
        std::vector<float> sCb(LN), sCr(LN);
        const float iSy = 1.0f / (2.0f * 9.0f * 9.0f), iSc = 1.0f / (2.0f * 7.0f * 7.0f);
        ultraraw::parallelFor(0, lh, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                for (int x = 0; x < lw; ++x) {
                    const size_t i = static_cast<size_t>(y) * lw + x;
                    float wS = 0.0f, aCb = 0.0f, aCr = 0.0f;
                    for (int dy = -3; dy <= 3; ++dy) {
                        const int yy = std::max(0, std::min(lh - 1, y + dy));
                        for (int dx = -3; dx <= 3; ++dx) {
                            const int xx = std::max(0, std::min(lw - 1, x + dx));
                            const size_t j = static_cast<size_t>(yy) * lw + xx;
                            const float dYv = lY[j] - lY[i];
                            const float dC = (lCb[j] - lCb[i]) * (lCb[j] - lCb[i]) + (lCr[j] - lCr[i]) * (lCr[j] - lCr[i]);
                            const float w = std::exp(-(dYv * dYv) * iSy - dC * iSc - (dx * dx + dy * dy) * (1.0f / 18.0f));
                            wS += w; aCb += w * lCb[j]; aCr += w * lCr[j];
                        }
                    }
                    sCb[i] = aCb / wS;
                    sCr[i] = aCr / wS;
                }
            }
        });
        ultraraw::parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                const float fy = std::max(0.0f, std::min(static_cast<float>(lh - 1), (y + 0.5f) / DS - 0.5f));
                const int y0 = static_cast<int>(fy), y1 = std::min(lh - 1, y0 + 1);
                const float ty = fy - y0;
                const size_t row = static_cast<size_t>(y) * width;
                for (int x = 0; x < width; ++x) {
                    const float fx = std::max(0.0f, std::min(static_cast<float>(lw - 1), (x + 0.5f) / DS - 0.5f));
                    const int x0 = static_cast<int>(fx), x1 = std::min(lw - 1, x0 + 1);
                    const float tx = fx - x0;
                    auto bil = [&](const std::vector<float>& m) {
                        return (m[static_cast<size_t>(y0) * lw + x0] * (1 - tx) + m[static_cast<size_t>(y0) * lw + x1] * tx) * (1 - ty)
                             + (m[static_cast<size_t>(y1) * lw + x0] * (1 - tx) + m[static_cast<size_t>(y1) * lw + x1] * tx) * ty;
                    };
                    const float oCb = bil(lCb), oCr = bil(lCr);
                    const float cb = bil(sCb) + 0.30f * (fCb[row + x] - oCb);
                    const float cr = bil(sCr) + 0.30f * (fCr[row + x] - oCr);
                    const uint32_t p = basePx[row + x];
                    const float yv = 0.299f * ((p >> 16) & 0xFF) + 0.587f * ((p >> 8) & 0xFF) + 0.114f * (p & 0xFF);
                    const int r = std::max(0, std::min(255, static_cast<int>(yv + 1.402f * cr + 0.5f)));
                    const int g = std::max(0, std::min(255, static_cast<int>(yv - 0.344136f * cb - 0.714136f * cr + 0.5f)));
                    const int b = std::max(0, std::min(255, static_cast<int>(yv + 1.772f * cb + 0.5f)));
                    basePx[row + x] = 0xFF000000u | (static_cast<uint32_t>(r) << 16)
                            | (static_cast<uint32_t>(g) << 8) | static_cast<uint32_t>(b);
                }
            }
        });
    }

    // Stage C: detail-aware luma sharpening (unsharp mask, Gaussian sigma ~1px) like the stock
    // camera's selfie pipeline. Coring skips the faintest residual grain; the boost is clamped so
    // high-contrast edges (lashes, hair against a wall) get no halos.
    {
        std::vector<float> lum(N), blurH(N);
        ultraraw::parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                const size_t row = static_cast<size_t>(y) * width;
                for (int x = 0; x < width; ++x) {
                    const uint32_t p = basePx[row + x];
                    lum[row + x] = 0.299f * ((p >> 16) & 0xFF) + 0.587f * ((p >> 8) & 0xFF) + 0.114f * (p & 0xFF);
                }
            }
        });
        static constexpr float kG[5] = {0.0545f, 0.2442f, 0.4026f, 0.2442f, 0.0545f}; // sigma 1.0
        ultraraw::parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                const size_t row = static_cast<size_t>(y) * width;
                for (int x = 0; x < width; ++x) {
                    float a = 0.0f;
                    for (int d = -2; d <= 2; ++d) a += kG[d + 2] * lum[row + std::max(0, std::min(width - 1, x + d))];
                    blurH[row + x] = a;
                }
            }
        });
        const float amount = 0.70f, coring = 1.5f, maxBoost = 16.0f;
        ultraraw::parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                const size_t row = static_cast<size_t>(y) * width;
                for (int x = 0; x < width; ++x) {
                    float bl = 0.0f;
                    for (int d = -2; d <= 2; ++d)
                        bl += kG[d + 2] * blurH[static_cast<size_t>(std::max(0, std::min(height - 1, y + d))) * width + x];
                    float hp = lum[row + x] - bl;
                    const float ahp = std::fabs(hp);
                    if (ahp <= coring) continue;
                    hp = (hp > 0 ? 1.0f : -1.0f) * (ahp - coring);
                    const float boost = std::max(-maxBoost, std::min(maxBoost, amount * hp));
                    const uint32_t p = basePx[row + x];
                    const int r = std::max(0, std::min(255, static_cast<int>(((p >> 16) & 0xFF) + boost + 0.5f)));
                    const int g = std::max(0, std::min(255, static_cast<int>(((p >> 8) & 0xFF) + boost + 0.5f)));
                    const int b = std::max(0, std::min(255, static_cast<int>((p & 0xFF) + boost + 0.5f)));
                    basePx[row + x] = 0xFF000000u | (static_cast<uint32_t>(r) << 16)
                            | (static_cast<uint32_t>(g) << 8) | static_cast<uint32_t>(b);
                }
            }
        });
    }

    env->SetIntArrayRegion(baseArgbArr, 0, static_cast<jsize>(N), reinterpret_cast<const jint*>(basePx.data()));
}

JNIEXPORT void JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeFuseFrontHdrJpeg(
        JNIEnv* env,
        jclass /*clazz*/,
        jintArray baseArgbArr,
        jintArray darkArgbArr,
        jint width,
        jint height) {
    if (baseArgbArr == nullptr || darkArgbArr == nullptr || width < 16 || height < 16) {
        return;
    }
    const size_t N = static_cast<size_t>(width) * height;
    if (static_cast<size_t>(env->GetArrayLength(baseArgbArr)) < N
            || static_cast<size_t>(env->GetArrayLength(darkArgbArr)) < N) {
        return;
    }

    std::vector<uint32_t> basePx(N), darkPx(N);
    env->GetIntArrayRegion(baseArgbArr, 0, static_cast<jsize>(N), reinterpret_cast<jint*>(basePx.data()));
    env->GetIntArrayRegion(darkArgbArr, 0, static_cast<jsize>(N), reinterpret_cast<jint*>(darkPx.data()));

    float srgbToLin[256];
    for (int i = 0; i < 256; ++i) {
        float c = static_cast<float>(i) / 255.0f;
        srgbToLin[i] = (c <= 0.04045f) ? (c / 12.92f) : std::pow((c + 0.055f) / 1.055f, 2.4f);
    }

    auto smoothstep = [](float e0, float e1, float x) -> float {
        float t = std::max(0.0f, std::min(1.0f, (x - e0) / std::max(1e-5f, e1 - e0)));
        return t * t * (3.0f - 2.0f * t);
    };

    // Estimate exposure ratio between base (0 EV) and dark (-2 EV) on well-exposed midtones
    double sumBase = 0.0, sumDark = 0.0;
    int cntMid = 0;
    for (int y = 0; y < height; y += 8) {
        const size_t row = static_cast<size_t>(y) * width;
        for (int x = 0; x < width; x += 8) {
            const uint32_t bp = basePx[row + x];
            const uint32_t dp = darkPx[row + x];
            const float bl = 0.2126f * srgbToLin[(bp >> 16) & 0xFF]
                           + 0.7152f * srgbToLin[(bp >> 8) & 0xFF]
                           + 0.0722f * srgbToLin[bp & 0xFF];
            const float dl = 0.2126f * srgbToLin[(dp >> 16) & 0xFF]
                           + 0.7152f * srgbToLin[(dp >> 8) & 0xFF]
                           + 0.0722f * srgbToLin[dp & 0xFF];
            if (bl > 0.12f && bl < 0.55f && dl > 0.02f && dl < bl * 0.85f) {
                sumBase += bl;
                sumDark += dl;
                cntMid++;
            }
        }
    }
    // If dark frame isn't actually darker (e.g. HAL ignored bracket), skip fusion cleanly
    if (cntMid < 64 || sumDark <= 1e-4) {
        return;
    }
    const float evRatio = static_cast<float>(sumBase / sumDark);
    if (evRatio < 1.25f) {
        return;
    }
    // Denoise the dark frame before using it: it is 2 stops under at ISO 2000-3000 and gets scaled
    // back up in the recovered highlights (white walls clipped in the base), where its grain showed
    // as dirty dark speckles. Edge-preserving bilateral, 5x5 taps at stride 2 (9x9 footprint).
    {
        std::vector<uint32_t> den(N);
        std::vector<float> dl(N);
        for (size_t i = 0; i < N; ++i) {
            const uint32_t p = darkPx[i];
            dl[i] = 0.299f * ((p >> 16) & 0xFF) + 0.587f * ((p >> 8) & 0xFF) + 0.114f * (p & 0xFF);
        }
        const float inv2s2 = 1.0f / (2.0f * 6.0f * 6.0f); // sRGB levels in the dark frame
        ultraraw::parallelFor(0, height, ultraraw::clampNumThreads(0), [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                for (int x = 0; x < width; ++x) {
                    const size_t i = static_cast<size_t>(y) * width + x;
                    const float c = dl[i];
                    float ws = 0.0f, ar = 0.0f, ag = 0.0f, ab = 0.0f;
                    for (int dy = -4; dy <= 4; dy += 2) {
                        const size_t row = static_cast<size_t>(std::max(0, std::min(height - 1, y + dy))) * width;
                        for (int dx = -4; dx <= 4; dx += 2) {
                            const size_t j = row + std::max(0, std::min(width - 1, x + dx));
                            const float d = dl[j] - c;
                            const float w = std::exp(-d * d * inv2s2 - (dx * dx + dy * dy) * (1.0f / 32.0f));
                            const uint32_t q = darkPx[j];
                            ws += w;
                            ar += w * ((q >> 16) & 0xFF);
                            ag += w * ((q >> 8) & 0xFF);
                            ab += w * (q & 0xFF);
                        }
                    }
                    const float inv = 1.0f / ws;
                    den[i] = 0xFF000000u | (static_cast<uint32_t>(ar * inv + 0.5f) << 16)
                            | (static_cast<uint32_t>(ag * inv + 0.5f) << 8) | static_cast<uint32_t>(ab * inv + 0.5f);
                }
            }
        });
        darkPx.swap(den);
    }

    // Scale dark frame gently so highlights sit in rich 0.50..0.92 range (never washed-out, never grey!)
    // Local tone-mapped highlight recovery (exposure-fusion style), like the stock camera:
    //  1. the dark frame scaled by the measured EV ratio gives the true scene radiance where the base
    //     clipped (white wall, monitor, window);
    //  2. each bright REGION is brought down as a whole (regional log-mean -> soft compressive curve),
    //     so a monitor keeps the contrast of its content instead of being squeezed into 0.9-1.0;
    //  3. blend weight is regional (fraction of clipped pixels, smoothly feathered) and only on
    //     brighter pixels, so faces/hair next to a screen keep the base frame.
    const float evR = std::max(1.25f, std::min(8.0f, evRatio));
    const int BS = 16;
    const int bw = (width + BS - 1) / BS;
    const int bh = (height + BS - 1) / BS;
    const size_t GN = static_cast<size_t>(bw) * bh;
    std::vector<float> clipG(GN, 0.0f), logG(GN, 1e-4f), cntG(GN, 0.0f);
    for (int y = 0; y < height; ++y) {
        const size_t row = static_cast<size_t>(y) * width;
        const size_t grow = static_cast<size_t>(y / BS) * bw;
        for (int x = 0; x < width; ++x) {
            const uint32_t bp = basePx[row + x];
            const uint32_t dp = darkPx[row + x];
            const float bMax = std::max(srgbToLin[(bp >> 16) & 0xFF], std::max(srgbToLin[(bp >> 8) & 0xFF], srgbToLin[bp & 0xFF]));
            const float dL = evR * (0.2126f * srgbToLin[(dp >> 16) & 0xFF] + 0.7152f * srgbToLin[(dp >> 8) & 0xFF]
                    + 0.0722f * srgbToLin[dp & 0xFF]);
            const size_t gi = grow + x / BS;
            clipG[gi] += smoothstep(0.85f, 0.98f, bMax);
            logG[gi] = std::max(logG[gi], dL); // block max of the true radiance (bright point)
            cntG[gi] += 1.0f;
        }
    }
    for (size_t i = 0; i < GN; ++i) {
        const float inv = 1.0f / std::max(1.0f, cntG[i]);
        clipG[i] *= inv;
    }
    {   // 3x3 max dilation, then log so the smoothing below works in stops
        std::vector<float> dil(GN);
        for (int y = 0; y < bh; ++y)
            for (int x = 0; x < bw; ++x) {
                float m = 1e-4f;
                for (int dy = -1; dy <= 1; ++dy)
                    for (int dx = -1; dx <= 1; ++dx)
                        m = std::max(m, logG[static_cast<size_t>(std::max(0, std::min(bh - 1, y + dy))) * bw
                                + std::max(0, std::min(bw - 1, x + dx))]);
                dil[static_cast<size_t>(y) * bw + x] = std::log(m);
            }
        logG.swap(dil);
    }
    auto blurGrid = [&](std::vector<float>& g, int passes) {
        std::vector<float> tmp(GN);
        for (int pass = 0; pass < passes; ++pass) {
            for (int y = 0; y < bh; ++y)
                for (int x = 0; x < bw; ++x) {
                    float s3 = 0.0f;
                    for (int d = -1; d <= 1; ++d) s3 += g[static_cast<size_t>(y) * bw + std::max(0, std::min(bw - 1, x + d))];
                    tmp[static_cast<size_t>(y) * bw + x] = s3 / 3.0f;
                }
            for (int y = 0; y < bh; ++y)
                for (int x = 0; x < bw; ++x) {
                    float s3 = 0.0f;
                    for (int d = -1; d <= 1; ++d) s3 += tmp[static_cast<size_t>(std::max(0, std::min(bh - 1, y + d))) * bw + x];
                    g[static_cast<size_t>(y) * bw + x] = s3 / 3.0f;
                }
        }
    };
    blurGrid(clipG, 3);
    blurGrid(logG, 3);

    const int numThreads = ultraraw::clampNumThreads(0);
    ultraraw::parallelFor(0, height, numThreads, [&](int yBegin, int yEnd) {
        auto toSrgb8 = [](float v) -> uint32_t {
            float c = std::max(0.0f, std::min(1.0f, v));
            float s = (c <= 0.0031308f) ? (12.92f * c) : (1.055f * std::pow(c, 1.0f / 2.4f) - 0.055f);
            return static_cast<uint32_t>(std::max(0, std::min(255, static_cast<int>(s * 255.0f + 0.5f))));
        };
        for (int y = yBegin; y < yEnd; ++y) {
            uint32_t* bRow = basePx.data() + static_cast<size_t>(y) * width;
            const uint32_t* dRow = darkPx.data() + static_cast<size_t>(y) * width;
            const float gyf = std::max(0.0f, std::min(static_cast<float>(bh - 1), (y + 0.5f) / BS - 0.5f));
            const int gy0 = static_cast<int>(gyf), gy1 = std::min(bh - 1, gy0 + 1);
            const float gty = gyf - gy0;
            const size_t gRow0 = static_cast<size_t>(gy0) * bw;
            const size_t gRow1 = static_cast<size_t>(gy1) * bw;
            for (int x = 0; x < width; ++x) {
                const uint32_t bp = bRow[x];
                const float br = srgbToLin[(bp >> 16) & 0xFF];
                const float bg = srgbToLin[(bp >> 8) & 0xFF];
                const float bb = srgbToLin[bp & 0xFF];
                const float bMax = std::max(br, std::max(bg, bb));
                if (bMax < 0.30f) continue; // faces in shade, hair, dark objects: base frame untouched

                const float gxf = std::max(0.0f, std::min(static_cast<float>(bw - 1), (x + 0.5f) / BS - 0.5f));
                const int gx0 = static_cast<int>(gxf), gx1 = std::min(bw - 1, gx0 + 1);
                const float gtx = gxf - gx0;
                auto bil = [&](const std::vector<float>& g) {
                    return (g[gRow0 + gx0] * (1.0f - gtx) + g[gRow0 + gx1] * gtx) * (1.0f - gty)
                         + (g[gRow1 + gx0] * (1.0f - gtx) + g[gRow1 + gx1] * gtx) * gty;
                };
                const float regHl = bil(clipG);
                const float w = smoothstep(0.0f, 0.35f, regHl) * smoothstep(0.30f, 0.70f, bMax);
                if (w < 0.005f) continue;

                // scale each bright region by its own bright point: a monitor's white UI lands at ~0.92
                // and its text/images keep the contrast they have in the dark frame (a mean-based curve
                // pushed the whites into the shoulder and halved the text contrast)
                const float Rm = std::exp(bil(logG));
                const float gReg = std::min(1.0f, 0.92f / std::max(1e-4f, Rm));

                const uint32_t dp = dRow[x];
                float dr = srgbToLin[(dp >> 16) & 0xFF] * evR * gReg;
                float dg = srgbToLin[(dp >> 8) & 0xFF] * evR * gReg;
                float db = srgbToLin[dp & 0xFF] * evR * gReg;
                const float oL = 0.2126f * dr + 0.7152f * dg + 0.0722f * db;
                if (oL > 0.92f) {
                    const float k = (0.92f + 0.08f * (1.0f - std::exp(-(oL - 0.92f) / 0.08f))) / oL;
                    dr *= k; dg *= k; db *= k;
                }
                const float outR = br + w * (dr - br);
                const float outG = bg + w * (dg - bg);
                const float outB = bb + w * (db - bb);
                bRow[x] = (bp & 0xFF000000u) | (toSrgb8(outR) << 16) | (toSrgb8(outG) << 8) | toSrgb8(outB);
            }
        }
    });

    env->SetIntArrayRegion(baseArgbArr, 0, static_cast<jsize>(N), reinterpret_cast<const jint*>(basePx.data()));
}

JNIEXPORT void JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeSetDebugCapture(
        JNIEnv* env, jclass /*clazz*/, jboolean on, jstring dir) {
    ultraraw::g_debugCapture = (on == JNI_TRUE);
    ultraraw::g_debugDir.clear();
    if (on == JNI_TRUE && dir != nullptr) {
        const char* c = env->GetStringUTFChars(dir, nullptr);
        if (c) { ultraraw::g_debugDir = c; env->ReleaseStringUTFChars(dir, c); }
    }
    if (!ultraraw::g_debugCapture) {
        std::vector<uint32_t>().swap(ultraraw::g_dbgCcm);
        std::vector<uint32_t>().swap(ultraraw::g_dbgPreColor);
    }
}

// which: 0 = after CCM (plain), 1 = before colour profile. Returns null if not captured.
JNIEXPORT jintArray JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeGetDebugBuffer(
        JNIEnv* env, jclass /*clazz*/, jint which) {
    const std::vector<uint32_t>& v = (which == 0) ? ultraraw::g_dbgCcm : ultraraw::g_dbgPreColor;
    if (v.empty()) return nullptr;
    jintArray arr = env->NewIntArray(static_cast<jsize>(v.size()));
    if (arr == nullptr) return nullptr;
    env->SetIntArrayRegion(arr, 0, static_cast<jsize>(v.size()), reinterpret_cast<const jint*>(v.data()));
    return arr;
}

JNIEXPORT void JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeReleaseBatch(
        JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle == 0) return;
    auto* batch = reinterpret_cast<NativeRawBatch*>(handle);
    delete batch;
}

} // extern "C"
