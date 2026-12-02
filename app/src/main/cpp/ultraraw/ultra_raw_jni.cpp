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
    const size_t cap = static_cast<size_t>(std::max(1, std::min(16, static_cast<int>(expectedFrames))));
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

    // 1. Reference Frame Selection (Tenengrad + Laplacian + Gyro stability) among Base Exposure frames
    auto tStage = Clock::now();
    std::vector<double> sharpnessScores;
    const int refIdx = ultraraw::selectSharpestReferenceFrame(
            batch->frames, meta.width, meta.height, meta.cfaPattern, meta.numThreads,
            &sharpnessScores, &frameEvScales, &batch->gyroRadPerSec);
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
    tStage = Clock::now();
    std::vector<uint32_t> argbPixels;
    ultraraw::applyColorScienceAndToneMap(linearRgb, meta, cfg, argbPixels);
    timings.toneMapMs = elapsedMs(tStage);

    timings.totalMs = elapsedMs(tTotal);
    const bool anyGpu = timings.srUsedGpu || timings.rlUsedGpu;
    const char* gpuName = anyGpu ? ultraraw::getVulkanGpuDeviceName() : "CPU";
    LOGI("ULTRA_RAW_TIMING v3-%s [gpu=%s sr2x=%s rl=%s] used=%d/%zu (base=%d hl=%d drop=%d) ref=%d thr=%d %dx%d | "
         "ref=%.1fms align=%.1fms sr2x=%.1fms ca=%.1fms(R=%.2f,B=%.2f) rl=%.1fms tone=%.1fms | TOTAL=%.1fms",
            anyGpu ? "HYBRID" : "CPU", gpuName,
            timings.srUsedGpu ? "GPU" : "CPU",
            timings.rlUsedGpu ? "GPU" : "CPU",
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

JNIEXPORT void JNICALL
Java_net_sourceforge_opencamera_ultraraw_UltraRawProcessor_nativeReleaseBatch(
        JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle == 0) return;
    auto* batch = reinterpret_cast<NativeRawBatch*>(handle);
    delete batch;
}

} // extern "C"
