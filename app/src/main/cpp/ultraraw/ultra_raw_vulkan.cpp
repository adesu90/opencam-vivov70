#include "ultra_raw_vulkan.h"

#if defined(__ANDROID__) && defined(ULTRA_RAW_ENABLE_VULKAN)

#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>

#include <android/log.h>
#include <dlfcn.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#define VK_LOG_TAG "UltraRawVulkan"
#define VK_LOGI(...) __android_log_print(ANDROID_LOG_INFO, VK_LOG_TAG, __VA_ARGS__)
#define VK_LOGW(...) __android_log_print(ANDROID_LOG_WARN, VK_LOG_TAG, __VA_ARGS__)
#define VK_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, VK_LOG_TAG, __VA_ARGS__)

namespace ultraraw {
namespace {

// Embedded Vulkan 1.1 SPIR-V binaries compiled at build time by NDK glslc (-O -mfmt=c)
static constexpr uint32_t kSpvSr2xEwa[] =
#include "sr2x_ewa_spv.inc"
;
static constexpr uint32_t kSpvLanczos2H[] =
#include "lanczos2_h_spv.inc"
;
static constexpr uint32_t kSpvLanczos2V[] =
#include "lanczos2_v_spv.inc"
;
static constexpr uint32_t kSpvRlRadialH[] =
#include "rl_radial_h_spv.inc"
;
static constexpr uint32_t kSpvRlRadialVRatio[] =
#include "rl_radial_v_ratio_spv.inc"
;
static constexpr uint32_t kSpvRlRadialVStep[] =
#include "rl_radial_v_step_spv.inc"
;
static constexpr uint32_t kSpvRlFinalClamp[] =
#include "rl_final_clamp_spv.inc"
;
static constexpr uint32_t kSpvShadowDenoise[] =
#include "shadow_denoise_spv.inc"
;
static constexpr uint32_t kSpvShadowDenoiseCoarse[] =
#include "shadow_denoise_coarse_spv.inc"
;
static constexpr uint32_t kSpvToneMap[] =
#include "tone_map_spv.inc"
;

// std140 UBO matching sr2x_ewa.comp / lanczos2_h.comp / lanczos2_v.comp
struct alignas(16) GpuSrParams {
    int32_t W;
    int32_t H;
    int32_t cfaPattern;
    int32_t numAlt;

    int32_t hasHighlightFrames;
    int32_t lscWidth;
    int32_t lscHeight;
    int32_t tilesX;

    int32_t tilesY;
    int32_t tileSizeFull;
    float tau;
    float isoSigma;

    float sigPerpMin;
    float sigParMax;
    float clipKnee;
    float clipCeil;

    float blackLevel[4];
    float invRange[4];
    float wb[4];
    float noiseS[4];
    float noiseO[4];
    float lanczosK0[4];
    float lanczosK1[4];
};
static_assert(sizeof(GpuSrParams) == 176, "GpuSrParams must match std140 layout");

// std430 FrameInfo matching sr2x_ewa.comp
struct GpuFrameInfo {
    uint32_t rawWordOffset;
    int32_t srcY0;
    int32_t srcRows;
    int32_t motionOffset;
    float evScale;
    float gyroWeight;
    int32_t isHighlight;
    int32_t pad0;
};
static_assert(sizeof(GpuFrameInfo) == 32, "GpuFrameInfo must match std430 layout");

struct GpuStripPushConstants {
    int32_t haloY0;
    int32_t haloRows1x;
    int32_t refSliceY0;
    int32_t refSliceRows;
    int32_t stripY0;
    int32_t stripRows1x;
};
static_assert(sizeof(GpuStripPushConstants) == 24, "GpuStripPushConstants size mismatch");

struct GpuRlPushConstants {
    int32_t W;
    int32_t H;
    float cx;
    float cy;
    float invMaxR2;
    float kC0;
    float kC1;
    float kC2;
    float kE0;
    float kE1;
    float kE2;
    float kE3;
    float noiseFloor;
    float strength;
};
static_assert(sizeof(GpuRlPushConstants) == 56, "GpuRlPushConstants size mismatch");

// std140 UBO matching tone_map.comp
struct alignas(16) GpuToneParams {
    int32_t W;
    int32_t H;
    int32_t w2;
    int32_t h2;

    int32_t w3;
    int32_t h3;
    int32_t w4;
    int32_t h4;

    int32_t w5;
    int32_t h5;
    int32_t off2;
    int32_t off3;

    int32_t off4;
    int32_t off5;
    int32_t colorProfile;
    int32_t useNightChroma;

    float ft;
    float lc;
    float gd;
    float cd;

    float comp;
    float effectiveShadowLiftEv;
    float chromaCeiling;
    float chromaMaxBlend;

    int32_t wReg;
    int32_t hReg;
    int32_t offReg;
    float extraShadowEv;

    float highlightWhitePoint;
    float pad0;
    float pad1;
    float pad2;
};
static_assert(sizeof(GpuToneParams) == 128, "GpuToneParams must match std140 layout");

struct GpuShadowDenoiseCoarsePC {
    int32_t wh;
    int32_t hh;
    float inv2SigL2;
    float inv2SigC2;
};

struct GpuShadowDenoisePC {
    int32_t W;
    int32_t H;
    int32_t stripY0;
    int32_t stripRows;
    int32_t haloY0;
    int32_t haloRows;
    float inv2SigLog2;
    float maxBlend;
};

struct GpuToneStripPC {
    int32_t stripY0;
    int32_t stripRows;
    int32_t haloY0;
    int32_t haloRows;
};
static_assert(sizeof(GpuToneStripPC) == 16, "GpuToneStripPC size mismatch");

constexpr uint64_t kFenceTimeoutNs = 3000000000ULL; // 3.0s safety timeout per GPU submit

struct VulkanProcs {
    PFN_vkGetInstanceProcAddr getInstanceProcAddr = nullptr;
    PFN_vkEnumerateInstanceVersion enumerateInstanceVersion = nullptr;
    PFN_vkCreateInstance createInstance = nullptr;
    PFN_vkDestroyInstance destroyInstance = nullptr;
    PFN_vkEnumeratePhysicalDevices enumeratePhysicalDevices = nullptr;
    PFN_vkGetPhysicalDeviceProperties getPhysicalDeviceProperties = nullptr;
    PFN_vkGetPhysicalDeviceMemoryProperties getPhysicalDeviceMemoryProperties = nullptr;
    PFN_vkGetPhysicalDeviceQueueFamilyProperties getPhysicalDeviceQueueFamilyProperties = nullptr;
    PFN_vkCreateDevice createDevice = nullptr;
    PFN_vkGetDeviceProcAddr getDeviceProcAddr = nullptr;

    // Device-level functions
    PFN_vkDestroyDevice destroyDevice = nullptr;
    PFN_vkGetDeviceQueue getDeviceQueue = nullptr;
    PFN_vkDeviceWaitIdle deviceWaitIdle = nullptr;
    PFN_vkCreateCommandPool createCommandPool = nullptr;
    PFN_vkDestroyCommandPool destroyCommandPool = nullptr;
    PFN_vkAllocateCommandBuffers allocateCommandBuffers = nullptr;
    PFN_vkFreeCommandBuffers freeCommandBuffers = nullptr;
    PFN_vkBeginCommandBuffer beginCommandBuffer = nullptr;
    PFN_vkEndCommandBuffer endCommandBuffer = nullptr;
    PFN_vkResetCommandBuffer resetCommandBuffer = nullptr;
    PFN_vkCreateFence createFence = nullptr;
    PFN_vkDestroyFence destroyFence = nullptr;
    PFN_vkResetFences resetFences = nullptr;
    PFN_vkWaitForFences waitForFences = nullptr;
    PFN_vkQueueSubmit queueSubmit = nullptr;

    PFN_vkCreateBuffer createBuffer = nullptr;
    PFN_vkDestroyBuffer destroyBuffer = nullptr;
    PFN_vkGetBufferMemoryRequirements getBufferMemoryRequirements = nullptr;
    PFN_vkAllocateMemory allocateMemory = nullptr;
    PFN_vkFreeMemory freeMemory = nullptr;
    PFN_vkBindBufferMemory bindBufferMemory = nullptr;
    PFN_vkMapMemory mapMemory = nullptr;
    PFN_vkUnmapMemory unmapMemory = nullptr;
    PFN_vkFlushMappedMemoryRanges flushMappedMemoryRanges = nullptr;
    PFN_vkInvalidateMappedMemoryRanges invalidateMappedMemoryRanges = nullptr;

    PFN_vkCreateShaderModule createShaderModule = nullptr;
    PFN_vkDestroyShaderModule destroyShaderModule = nullptr;
    PFN_vkCreatePipelineCache createPipelineCache = nullptr;
    PFN_vkDestroyPipelineCache destroyPipelineCache = nullptr;
    PFN_vkCreateDescriptorSetLayout createDescriptorSetLayout = nullptr;
    PFN_vkDestroyDescriptorSetLayout destroyDescriptorSetLayout = nullptr;
    PFN_vkCreatePipelineLayout createPipelineLayout = nullptr;
    PFN_vkDestroyPipelineLayout destroyPipelineLayout = nullptr;
    PFN_vkCreateComputePipelines createComputePipelines = nullptr;
    PFN_vkDestroyPipeline destroyPipeline = nullptr;

    PFN_vkCreateDescriptorPool createDescriptorPool = nullptr;
    PFN_vkDestroyDescriptorPool destroyDescriptorPool = nullptr;
    PFN_vkAllocateDescriptorSets allocateDescriptorSets = nullptr;
    PFN_vkUpdateDescriptorSets updateDescriptorSets = nullptr;

    PFN_vkCmdBindPipeline cmdBindPipeline = nullptr;
    PFN_vkCmdBindDescriptorSets cmdBindDescriptorSets = nullptr;
    PFN_vkCmdPushConstants cmdPushConstants = nullptr;
    PFN_vkCmdDispatch cmdDispatch = nullptr;
    PFN_vkCmdPipelineBarrier cmdPipelineBarrier = nullptr;
    PFN_vkCmdCopyBuffer cmdCopyBuffer = nullptr;
};

struct ComputeStage {
    VkDescriptorSetLayout setLayout = VK_NULL_HANDLE;
    VkPipelineLayout pipelineLayout = VK_NULL_HANDLE;
    VkPipeline pipeline = VK_NULL_HANDLE;
};

struct GpuBuffer {
    VkBuffer buffer = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    VkDeviceSize size = 0;
    void* mapped = nullptr;
    bool coherent = true;
};

class VulkanComputeEngine {
public:
    static VulkanComputeEngine& instance() {
        static VulkanComputeEngine engine;
        return engine;
    }

    std::mutex& mutex() { return mutex_; }

    bool ensureInitializedLocked() {
        if (ready_) return true;
        if (initFailed_) return false;
        if (!initInternal()) {
            cleanupInternal();
            initFailed_ = true;
            return false;
        }
        ready_ = true;
        return true;
    }

    void markDeviceLostLocked(const char* reason) {
        VK_LOGE("Vulkan compute device lost (%s); scheduling teardown & CPU fallback", reason);
        deviceLostPending_ = true;
        ready_ = false;
        initFailed_ = true;
    }

    void markTimeoutLocked(const char* reason) {
        VK_LOGE("Vulkan compute timed out (%s); disabling GPU for session & falling back to CPU", reason);
        timedOut_ = true;
        ready_ = false;
        initFailed_ = true;
    }

    bool isTimedOutLocked() const { return timedOut_; }

    void finalizePendingTeardownLocked() {
        if (deviceLostPending_ && !timedOut_) {
            deviceLostPending_ = false;
            cleanupInternal();
        }
    }

    const char* deviceName() const {
        return deviceName_.empty() ? "CPU" : deviceName_.c_str();
    }

    const VulkanProcs& vk() const { return vk_; }
    VkDevice device() const { return device_; }
    VkQueue computeQueue() const { return computeQueue_; }
    VkCommandPool commandPool() const { return commandPool_; }
    const VkPhysicalDeviceLimits& limits() const { return limits_; }

    const ComputeStage& stageSr2xEwa() const { return sr2xEwa_; }
    const ComputeStage& stageLanczos2H() const { return lanczos2H_; }
    const ComputeStage& stageLanczos2V() const { return lanczos2V_; }
    const ComputeStage& stageRlRadialH() const { return rlRadialH_; }
    const ComputeStage& stageRlRadialVRatio() const { return rlRadialVRatio_; }
    const ComputeStage& stageRlRadialVStep() const { return rlRadialVStep_; }
    const ComputeStage& stageRlFinalClamp() const { return rlFinalClamp_; }
    const ComputeStage& stageShadowDenoise() const { return shadowDenoise_; }
    const ComputeStage& stageShadowDenoiseCoarse() const { return shadowDenoiseCoarse_; }
    const ComputeStage& stageToneMap() const { return toneMap_; }

    bool allocateBufferLocked(
            VkDeviceSize size,
            VkBufferUsageFlags usage,
            bool hostVisible,
            GpuBuffer& outBuf) const {
        outBuf = {};
        if (size == 0) size = 16;

        VkBufferCreateInfo bci{};
        bci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
        bci.size = size;
        bci.usage = usage;
        bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;

        if (vk_.createBuffer(device_, &bci, nullptr, &outBuf.buffer) != VK_SUCCESS) {
            return false;
        }

        VkMemoryRequirements req{};
        vk_.getBufferMemoryRequirements(device_, outBuf.buffer, &req);

        uint32_t memTypeIndex = UINT32_MAX;
        bool coherent = true;
        if (hostVisible) {
            // Prefer unified zero-copy LPDDR5X on Adreno, cached by the CPU: results are read back several times faster
            memTypeIndex = findMemoryType(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT | VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT
                    | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT | VK_MEMORY_PROPERTY_HOST_CACHED_BIT);
            if (memTypeIndex == UINT32_MAX) memTypeIndex = findMemoryType(req.memoryTypeBits,
                    VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT | VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
            if (memTypeIndex == UINT32_MAX) {
                memTypeIndex = findMemoryType(req.memoryTypeBits,
                        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
            }
            if (memTypeIndex == UINT32_MAX) {
                memTypeIndex = findMemoryType(req.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT);
                coherent = false;
            }
        } else {
            memTypeIndex = findMemoryType(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
            if (memTypeIndex == UINT32_MAX) {
                memTypeIndex = findMemoryType(req.memoryTypeBits, 0);
            }
            coherent = true;
        }

        if (memTypeIndex == UINT32_MAX) {
            vk_.destroyBuffer(device_, outBuf.buffer, nullptr);
            outBuf = {};
            return false;
        }

        VkMemoryAllocateInfo mai{};
        mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        mai.allocationSize = req.size;
        mai.memoryTypeIndex = memTypeIndex;

        if (vk_.allocateMemory(device_, &mai, nullptr, &outBuf.memory) != VK_SUCCESS) {
            vk_.destroyBuffer(device_, outBuf.buffer, nullptr);
            outBuf = {};
            return false;
        }

        if (vk_.bindBufferMemory(device_, outBuf.buffer, outBuf.memory, 0) != VK_SUCCESS) {
            vk_.freeMemory(device_, outBuf.memory, nullptr);
            vk_.destroyBuffer(device_, outBuf.buffer, nullptr);
            outBuf = {};
            return false;
        }

        if (hostVisible) {
            if (vk_.mapMemory(device_, outBuf.memory, 0, VK_WHOLE_SIZE, 0, &outBuf.mapped) != VK_SUCCESS) {
                vk_.freeMemory(device_, outBuf.memory, nullptr);
                vk_.destroyBuffer(device_, outBuf.buffer, nullptr);
                outBuf = {};
                return false;
            }
        }

        outBuf.size = size;
        outBuf.coherent = coherent;
        return true;
    }

    void freeBufferLocked(GpuBuffer& buf) const {
        if (device_ == VK_NULL_HANDLE || timedOut_) {
            buf = {};
            return;
        }
        if (buf.mapped && buf.memory != VK_NULL_HANDLE) {
            vk_.unmapMemory(device_, buf.memory);
        }
        if (buf.buffer != VK_NULL_HANDLE) {
            vk_.destroyBuffer(device_, buf.buffer, nullptr);
        }
        if (buf.memory != VK_NULL_HANDLE) {
            vk_.freeMemory(device_, buf.memory, nullptr);
        }
        buf = {};
    }

    void flushIfNeededLocked(const GpuBuffer& buf) const {
        if (buf.coherent || buf.memory == VK_NULL_HANDLE) return;
        VkMappedMemoryRange range{};
        range.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE;
        range.memory = buf.memory;
        range.offset = 0;
        range.size = VK_WHOLE_SIZE;
        vk_.flushMappedMemoryRanges(device_, 1, &range);
    }

    void invalidateIfNeededLocked(const GpuBuffer& buf) const {
        if (buf.coherent || buf.memory == VK_NULL_HANDLE) return;
        VkMappedMemoryRange range{};
        range.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE;
        range.memory = buf.memory;
        range.offset = 0;
        range.size = VK_WHOLE_SIZE;
        vk_.invalidateMappedMemoryRanges(device_, 1, &range);
    }

    bool submitAndWaitLocked(VkCommandBuffer cmd, VkFence fence) {
        if (vk_.resetFences(device_, 1, &fence) != VK_SUCCESS) {
            return false;
        }
        VkSubmitInfo si{};
        si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        si.commandBufferCount = 1;
        si.pCommandBuffers = &cmd;

        VkResult res = vk_.queueSubmit(computeQueue_, 1, &si, fence);
        if (res != VK_SUCCESS) {
            VK_LOGE("vkQueueSubmit failed: %d", static_cast<int>(res));
            if (res == VK_ERROR_DEVICE_LOST) {
                markDeviceLostLocked("VK_ERROR_DEVICE_LOST on submit");
            }
            return false;
        }

        res = vk_.waitForFences(device_, 1, &fence, VK_TRUE, kFenceTimeoutNs);
        if (res != VK_SUCCESS) {
            VK_LOGE("vkWaitForFences failed/timed out: %d", static_cast<int>(res));
            if (res == VK_TIMEOUT) {
                markTimeoutLocked("fence wait timeout");
            } else {
                markDeviceLostLocked("waitForFences error");
            }
            return false;
        }
        return true;
    }

private:
    VulkanComputeEngine() = default;
    ~VulkanComputeEngine() {
        if (!timedOut_) {
            cleanupInternal();
        }
    }

    uint32_t findMemoryType(uint32_t typeBits, VkMemoryPropertyFlags required) const {
        for (uint32_t i = 0; i < memProps_.memoryTypeCount; ++i) {
            if ((typeBits & (1u << i)) != 0
                    && (memProps_.memoryTypes[i].propertyFlags & required) == required) {
                return i;
            }
        }
        return UINT32_MAX;
    }

    bool createStage(
            const uint32_t* spvCode,
            size_t spvBytes,
            const std::vector<VkDescriptorType>& bindingTypes,
            uint32_t pushConstantBytes,
            ComputeStage& outStage) {
        std::vector<VkDescriptorSetLayoutBinding> bindings(bindingTypes.size());
        for (size_t i = 0; i < bindingTypes.size(); ++i) {
            bindings[i].binding = static_cast<uint32_t>(i);
            bindings[i].descriptorType = bindingTypes[i];
            bindings[i].descriptorCount = 1;
            bindings[i].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
            bindings[i].pImmutableSamplers = nullptr;
        }

        VkDescriptorSetLayoutCreateInfo dlci{};
        dlci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
        dlci.bindingCount = static_cast<uint32_t>(bindings.size());
        dlci.pBindings = bindings.data();
        if (vk_.createDescriptorSetLayout(device_, &dlci, nullptr, &outStage.setLayout) != VK_SUCCESS) {
            return false;
        }

        VkPushConstantRange pcRange{};
        pcRange.stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
        pcRange.offset = 0;
        pcRange.size = pushConstantBytes;

        VkPipelineLayoutCreateInfo plci{};
        plci.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
        plci.setLayoutCount = 1;
        plci.pSetLayouts = &outStage.setLayout;
        if (pushConstantBytes > 0) {
            plci.pushConstantRangeCount = 1;
            plci.pPushConstantRanges = &pcRange;
        }
        if (vk_.createPipelineLayout(device_, &plci, nullptr, &outStage.pipelineLayout) != VK_SUCCESS) {
            return false;
        }

        VkShaderModuleCreateInfo smci{};
        smci.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
        smci.codeSize = spvBytes;
        smci.pCode = spvCode;

        VkShaderModule shaderModule = VK_NULL_HANDLE;
        if (vk_.createShaderModule(device_, &smci, nullptr, &shaderModule) != VK_SUCCESS) {
            return false;
        }

        VkComputePipelineCreateInfo cpci{};
        cpci.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
        cpci.stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        cpci.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
        cpci.stage.module = shaderModule;
        cpci.stage.pName = "main";
        cpci.layout = outStage.pipelineLayout;

        VkResult res = vk_.createComputePipelines(device_, pipelineCache_, 1, &cpci, nullptr, &outStage.pipeline);
        vk_.destroyShaderModule(device_, shaderModule, nullptr);
        return res == VK_SUCCESS;
    }

    void destroyStage(ComputeStage& st) {
        if (st.pipeline != VK_NULL_HANDLE) {
            vk_.destroyPipeline(device_, st.pipeline, nullptr);
            st.pipeline = VK_NULL_HANDLE;
        }
        if (st.pipelineLayout != VK_NULL_HANDLE) {
            vk_.destroyPipelineLayout(device_, st.pipelineLayout, nullptr);
            st.pipelineLayout = VK_NULL_HANDLE;
        }
        if (st.setLayout != VK_NULL_HANDLE) {
            vk_.destroyDescriptorSetLayout(device_, st.setLayout, nullptr);
            st.setLayout = VK_NULL_HANDLE;
        }
    }

    bool initInternal() {
        vkLib_ = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
        if (!vkLib_) {
            VK_LOGW("libvulkan.so not available: %s", dlerror());
            return false;
        }

        vk_.getInstanceProcAddr = reinterpret_cast<PFN_vkGetInstanceProcAddr>(
                dlsym(vkLib_, "vkGetInstanceProcAddr"));
        if (!vk_.getInstanceProcAddr) {
            VK_LOGW("vkGetInstanceProcAddr not found");
            return false;
        }

        vk_.enumerateInstanceVersion = reinterpret_cast<PFN_vkEnumerateInstanceVersion>(
                vk_.getInstanceProcAddr(nullptr, "vkEnumerateInstanceVersion"));
        vk_.createInstance = reinterpret_cast<PFN_vkCreateInstance>(
                vk_.getInstanceProcAddr(nullptr, "vkCreateInstance"));
        if (!vk_.createInstance) {
            VK_LOGW("vkCreateInstance not found");
            return false;
        }

        uint32_t loaderVersion = VK_API_VERSION_1_0;
        if (vk_.enumerateInstanceVersion) {
            vk_.enumerateInstanceVersion(&loaderVersion);
        }
        if (loaderVersion < VK_API_VERSION_1_1) {
            VK_LOGW("Vulkan loader version < 1.1 (0x%x); using CPU backend", loaderVersion);
            return false;
        }

        VkApplicationInfo appInfo{};
        appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
        appInfo.pApplicationName = "OpenCameraOMT-UltraRaw";
        appInfo.applicationVersion = VK_MAKE_VERSION(3, 0, 0);
        appInfo.pEngineName = "UltraRawHybridVulkan";
        appInfo.engineVersion = VK_MAKE_VERSION(1, 0, 0);
        appInfo.apiVersion = VK_API_VERSION_1_1;

        VkInstanceCreateInfo ici{};
        ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
        ici.pApplicationInfo = &appInfo;

        if (vk_.createInstance(&ici, nullptr, &instance_) != VK_SUCCESS) {
            VK_LOGW("vkCreateInstance failed");
            return false;
        }

        #define LOAD_INST(field, name) \
            vk_.field = reinterpret_cast<PFN_##name>(vk_.getInstanceProcAddr(instance_, #name)); \
            if (!vk_.field) { VK_LOGW("Missing instance proc: %s", #name); return false; }

        LOAD_INST(destroyInstance, vkDestroyInstance);
        LOAD_INST(enumeratePhysicalDevices, vkEnumeratePhysicalDevices);
        LOAD_INST(getPhysicalDeviceProperties, vkGetPhysicalDeviceProperties);
        LOAD_INST(getPhysicalDeviceMemoryProperties, vkGetPhysicalDeviceMemoryProperties);
        LOAD_INST(getPhysicalDeviceQueueFamilyProperties, vkGetPhysicalDeviceQueueFamilyProperties);
        LOAD_INST(createDevice, vkCreateDevice);
        LOAD_INST(getDeviceProcAddr, vkGetDeviceProcAddr);
        #undef LOAD_INST

        uint32_t devCount = 0;
        if (vk_.enumeratePhysicalDevices(instance_, &devCount, nullptr) != VK_SUCCESS || devCount == 0) {
            VK_LOGW("No Vulkan physical devices available");
            return false;
        }
        std::vector<VkPhysicalDevice> devices(devCount);
        if (vk_.enumeratePhysicalDevices(instance_, &devCount, devices.data()) != VK_SUCCESS) {
            return false;
        }

        // Score physical devices: prefer hardware GPU (discrete/integrated), skip CPU software rasterizers
        int bestScore = -1;
        VkPhysicalDevice chosenDev = VK_NULL_HANDLE;
        uint32_t chosenQueueFamily = UINT32_MAX;
        VkPhysicalDeviceProperties chosenProps{};

        for (VkPhysicalDevice pd : devices) {
            VkPhysicalDeviceProperties props{};
            vk_.getPhysicalDeviceProperties(pd, &props);
            if (props.apiVersion < VK_API_VERSION_1_1) continue;
            if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU) continue;
            if (props.limits.maxComputeWorkGroupInvocations < 128
                    || props.limits.maxComputeWorkGroupSize[0] < 16
                    || props.limits.maxComputeWorkGroupSize[1] < 8
                    || props.limits.maxPushConstantsSize < 64) {
                continue;
            }

            uint32_t qCount = 0;
            vk_.getPhysicalDeviceQueueFamilyProperties(pd, &qCount, nullptr);
            if (qCount == 0) continue;
            std::vector<VkQueueFamilyProperties> qProps(qCount);
            vk_.getPhysicalDeviceQueueFamilyProperties(pd, &qCount, qProps.data());

            uint32_t qIdx = UINT32_MAX;
            // Prefer dedicated compute queue if available; otherwise any compute-capable queue
            for (uint32_t i = 0; i < qCount; ++i) {
                if ((qProps[i].queueFlags & VK_QUEUE_COMPUTE_BIT) != 0
                        && (qProps[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) == 0) {
                    qIdx = i;
                    break;
                }
            }
            if (qIdx == UINT32_MAX) {
                for (uint32_t i = 0; i < qCount; ++i) {
                    if ((qProps[i].queueFlags & VK_QUEUE_COMPUTE_BIT) != 0) {
                        qIdx = i;
                        break;
                    }
                }
            }
            if (qIdx == UINT32_MAX) continue;

            int score = 10;
            if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) score = 100;
            else if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU) score = 80;
            else if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU) score = 20;

            if (score > bestScore) {
                bestScore = score;
                chosenDev = pd;
                chosenQueueFamily = qIdx;
                chosenProps = props;
            }
        }

        if (chosenDev == VK_NULL_HANDLE) {
            VK_LOGW("No suitable Vulkan 1.1 hardware compute GPU found; using CPU backend");
            return false;
        }

        physicalDevice_ = chosenDev;
        computeQueueFamily_ = chosenQueueFamily;
        limits_ = chosenProps.limits;
        deviceName_ = chosenProps.deviceName;
        vk_.getPhysicalDeviceMemoryProperties(physicalDevice_, &memProps_);

        float queuePriority = 1.0f;
        VkDeviceQueueCreateInfo qci{};
        qci.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
        qci.queueFamilyIndex = computeQueueFamily_;
        qci.queueCount = 1;
        qci.pQueuePriorities = &queuePriority;

        VkDeviceCreateInfo dci{};
        dci.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
        dci.queueCreateInfoCount = 1;
        dci.pQueueCreateInfos = &qci;

        if (vk_.createDevice(physicalDevice_, &dci, nullptr, &device_) != VK_SUCCESS) {
            VK_LOGW("vkCreateDevice failed for %s", deviceName_.c_str());
            return false;
        }

        #define LOAD_DEV(field, name) \
            vk_.field = reinterpret_cast<PFN_##name>(vk_.getDeviceProcAddr(device_, #name)); \
            if (!vk_.field) { VK_LOGW("Missing device proc: %s", #name); return false; }

        LOAD_DEV(destroyDevice, vkDestroyDevice);
        LOAD_DEV(getDeviceQueue, vkGetDeviceQueue);
        LOAD_DEV(deviceWaitIdle, vkDeviceWaitIdle);
        LOAD_DEV(createCommandPool, vkCreateCommandPool);
        LOAD_DEV(destroyCommandPool, vkDestroyCommandPool);
        LOAD_DEV(allocateCommandBuffers, vkAllocateCommandBuffers);
        LOAD_DEV(freeCommandBuffers, vkFreeCommandBuffers);
        LOAD_DEV(beginCommandBuffer, vkBeginCommandBuffer);
        LOAD_DEV(endCommandBuffer, vkEndCommandBuffer);
        LOAD_DEV(resetCommandBuffer, vkResetCommandBuffer);
        LOAD_DEV(createFence, vkCreateFence);
        LOAD_DEV(destroyFence, vkDestroyFence);
        LOAD_DEV(resetFences, vkResetFences);
        LOAD_DEV(waitForFences, vkWaitForFences);
        LOAD_DEV(queueSubmit, vkQueueSubmit);

        LOAD_DEV(createBuffer, vkCreateBuffer);
        LOAD_DEV(destroyBuffer, vkDestroyBuffer);
        LOAD_DEV(getBufferMemoryRequirements, vkGetBufferMemoryRequirements);
        LOAD_DEV(allocateMemory, vkAllocateMemory);
        LOAD_DEV(freeMemory, vkFreeMemory);
        LOAD_DEV(bindBufferMemory, vkBindBufferMemory);
        LOAD_DEV(mapMemory, vkMapMemory);
        LOAD_DEV(unmapMemory, vkUnmapMemory);
        LOAD_DEV(flushMappedMemoryRanges, vkFlushMappedMemoryRanges);
        LOAD_DEV(invalidateMappedMemoryRanges, vkInvalidateMappedMemoryRanges);

        LOAD_DEV(createShaderModule, vkCreateShaderModule);
        LOAD_DEV(destroyShaderModule, vkDestroyShaderModule);
        LOAD_DEV(createPipelineCache, vkCreatePipelineCache);
        LOAD_DEV(destroyPipelineCache, vkDestroyPipelineCache);
        LOAD_DEV(createDescriptorSetLayout, vkCreateDescriptorSetLayout);
        LOAD_DEV(destroyDescriptorSetLayout, vkDestroyDescriptorSetLayout);
        LOAD_DEV(createPipelineLayout, vkCreatePipelineLayout);
        LOAD_DEV(destroyPipelineLayout, vkDestroyPipelineLayout);
        LOAD_DEV(createComputePipelines, vkCreateComputePipelines);
        LOAD_DEV(destroyPipeline, vkDestroyPipeline);

        LOAD_DEV(createDescriptorPool, vkCreateDescriptorPool);
        LOAD_DEV(destroyDescriptorPool, vkDestroyDescriptorPool);
        LOAD_DEV(allocateDescriptorSets, vkAllocateDescriptorSets);
        LOAD_DEV(updateDescriptorSets, vkUpdateDescriptorSets);

        LOAD_DEV(cmdBindPipeline, vkCmdBindPipeline);
        LOAD_DEV(cmdBindDescriptorSets, vkCmdBindDescriptorSets);
        LOAD_DEV(cmdPushConstants, vkCmdPushConstants);
        LOAD_DEV(cmdDispatch, vkCmdDispatch);
        LOAD_DEV(cmdPipelineBarrier, vkCmdPipelineBarrier);
        LOAD_DEV(cmdCopyBuffer, vkCmdCopyBuffer);
        #undef LOAD_DEV

        vk_.getDeviceQueue(device_, computeQueueFamily_, 0, &computeQueue_);

        VkCommandPoolCreateInfo cpci{};
        cpci.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
        cpci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT | VK_COMMAND_POOL_CREATE_TRANSIENT_BIT;
        cpci.queueFamilyIndex = computeQueueFamily_;
        if (vk_.createCommandPool(device_, &cpci, nullptr, &commandPool_) != VK_SUCCESS) {
            return false;
        }

        VkPipelineCacheCreateInfo pcci{};
        pcci.sType = VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO;
        if (vk_.createPipelineCache(device_, &pcci, nullptr, &pipelineCache_) != VK_SUCCESS) {
            return false;
        }

        const VkDescriptorType UBO = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
        const VkDescriptorType SSBO = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;

        if (!createStage(kSpvSr2xEwa, sizeof(kSpvSr2xEwa),
                {UBO, SSBO, SSBO, SSBO, SSBO, SSBO, SSBO},
                sizeof(GpuStripPushConstants), sr2xEwa_)) {
            VK_LOGE("Failed to build sr2x_ewa Vulkan compute pipeline");
            return false;
        }
        if (!createStage(kSpvLanczos2H, sizeof(kSpvLanczos2H),
                {UBO, SSBO, SSBO},
                sizeof(GpuStripPushConstants), lanczos2H_)) {
            VK_LOGE("Failed to build lanczos2_h Vulkan compute pipeline");
            return false;
        }
        if (!createStage(kSpvLanczos2V, sizeof(kSpvLanczos2V),
                {UBO, SSBO, SSBO},
                sizeof(GpuStripPushConstants), lanczos2V_)) {
            VK_LOGE("Failed to build lanczos2_v Vulkan compute pipeline");
            return false;
        }
        if (!createStage(kSpvRlRadialH, sizeof(kSpvRlRadialH),
                {SSBO, SSBO, SSBO},
                sizeof(GpuRlPushConstants), rlRadialH_)) {
            VK_LOGE("Failed to build rl_radial_h Vulkan compute pipeline");
            return false;
        }
        if (!createStage(kSpvRlRadialVRatio, sizeof(kSpvRlRadialVRatio),
                {SSBO, SSBO, SSBO, SSBO},
                sizeof(GpuRlPushConstants), rlRadialVRatio_)) {
            VK_LOGE("Failed to build rl_radial_v_ratio Vulkan compute pipeline");
            return false;
        }
        if (!createStage(kSpvRlRadialVStep, sizeof(kSpvRlRadialVStep),
                {SSBO, SSBO, SSBO},
                sizeof(GpuRlPushConstants), rlRadialVStep_)) {
            VK_LOGE("Failed to build rl_radial_v_step Vulkan compute pipeline");
            return false;
        }
        if (!createStage(kSpvRlFinalClamp, sizeof(kSpvRlFinalClamp),
                {SSBO, SSBO, SSBO},
                sizeof(GpuRlPushConstants), rlFinalClamp_)) {
            VK_LOGE("Failed to build rl_final_clamp Vulkan compute pipeline");
            return false;
        }
        if (!createStage(kSpvShadowDenoise, sizeof(kSpvShadowDenoise),
                {SSBO, SSBO, SSBO},
                sizeof(GpuShadowDenoisePC), shadowDenoise_)) {
            VK_LOGE("Failed to build shadow_denoise Vulkan compute pipeline");
            return false;
        }
        if (!createStage(kSpvShadowDenoiseCoarse, sizeof(kSpvShadowDenoiseCoarse),
                {SSBO, SSBO, SSBO, SSBO, SSBO, SSBO},
                sizeof(GpuShadowDenoiseCoarsePC), shadowDenoiseCoarse_)) {
            VK_LOGE("Failed to build shadow_denoise_coarse Vulkan compute pipeline");
            return false;
        }
        if (!createStage(kSpvToneMap, sizeof(kSpvToneMap),
                {UBO, SSBO, SSBO, SSBO, SSBO, SSBO, SSBO},
                sizeof(GpuToneStripPC), toneMap_)) {
            VK_LOGE("Failed to build tone_map Vulkan compute pipeline");
            return false;
        }

        VK_LOGI("Vulkan Compute Engine ready: GPU=%s api=%u.%u.%u maxSSBO=%uMB qFamily=%u",
                deviceName_.c_str(),
                VK_VERSION_MAJOR(chosenProps.apiVersion),
                VK_VERSION_MINOR(chosenProps.apiVersion),
                VK_VERSION_PATCH(chosenProps.apiVersion),
                static_cast<unsigned>(limits_.maxStorageBufferRange / (1024u * 1024u)),
                computeQueueFamily_);
        return true;
    }

    void cleanupInternal() {
        if (device_ != VK_NULL_HANDLE) {
            if (vk_.deviceWaitIdle) vk_.deviceWaitIdle(device_);
            destroyStage(sr2xEwa_);
            destroyStage(lanczos2H_);
            destroyStage(lanczos2V_);
            destroyStage(rlRadialH_);
            destroyStage(rlRadialVRatio_);
            destroyStage(rlRadialVStep_);
            destroyStage(rlFinalClamp_);
            destroyStage(shadowDenoise_);
            destroyStage(shadowDenoiseCoarse_);
            destroyStage(toneMap_);
            if (pipelineCache_ != VK_NULL_HANDLE && vk_.destroyPipelineCache) {
                vk_.destroyPipelineCache(device_, pipelineCache_, nullptr);
                pipelineCache_ = VK_NULL_HANDLE;
            }
            if (commandPool_ != VK_NULL_HANDLE && vk_.destroyCommandPool) {
                vk_.destroyCommandPool(device_, commandPool_, nullptr);
                commandPool_ = VK_NULL_HANDLE;
            }
            if (vk_.destroyDevice) {
                vk_.destroyDevice(device_, nullptr);
            }
            device_ = VK_NULL_HANDLE;
        }
        if (instance_ != VK_NULL_HANDLE) {
            if (vk_.destroyInstance) {
                vk_.destroyInstance(instance_, nullptr);
            }
            instance_ = VK_NULL_HANDLE;
        }
        if (vkLib_) {
            dlclose(vkLib_);
            vkLib_ = nullptr;
        }
        computeQueue_ = VK_NULL_HANDLE;
        physicalDevice_ = VK_NULL_HANDLE;
        ready_ = false;
    }

    std::mutex mutex_;
    void* vkLib_ = nullptr;
    VulkanProcs vk_{};
    VkInstance instance_ = VK_NULL_HANDLE;
    VkPhysicalDevice physicalDevice_ = VK_NULL_HANDLE;
    VkDevice device_ = VK_NULL_HANDLE;
    VkQueue computeQueue_ = VK_NULL_HANDLE;
    uint32_t computeQueueFamily_ = 0;
    VkCommandPool commandPool_ = VK_NULL_HANDLE;
    VkPipelineCache pipelineCache_ = VK_NULL_HANDLE;
    VkPhysicalDeviceLimits limits_{};
    VkPhysicalDeviceMemoryProperties memProps_{};
    std::string deviceName_;

    ComputeStage sr2xEwa_{};
    ComputeStage lanczos2H_{};
    ComputeStage lanczos2V_{};
    ComputeStage rlRadialH_{};
    ComputeStage rlRadialVRatio_{};
    ComputeStage rlRadialVStep_{};
    ComputeStage rlFinalClamp_{};
    ComputeStage shadowDenoise_{};
    ComputeStage shadowDenoiseCoarse_{};
    ComputeStage toneMap_{};

    bool ready_ = false;
    bool initFailed_ = false;
    bool deviceLostPending_ = false;
    bool timedOut_ = false;
};

struct ScopedTeardownGuard {
    VulkanComputeEngine& eng;
    explicit ScopedTeardownGuard(VulkanComputeEngine& e) : eng(e) {}
    ~ScopedTeardownGuard() { eng.finalizePendingTeardownLocked(); }
};

struct ScopedGpuBuffer {
    VulkanComputeEngine& eng;
    GpuBuffer buf{};
    explicit ScopedGpuBuffer(VulkanComputeEngine& e) : eng(e) {}
    ~ScopedGpuBuffer() { eng.freeBufferLocked(buf); }
    ScopedGpuBuffer(const ScopedGpuBuffer&) = delete;
    ScopedGpuBuffer& operator=(const ScopedGpuBuffer&) = delete;
};

struct ScopedFence {
    VulkanComputeEngine& eng;
    VkFence fence = VK_NULL_HANDLE;
    explicit ScopedFence(VulkanComputeEngine& e) : eng(e) {}
    ~ScopedFence() {
        if (fence != VK_NULL_HANDLE && eng.device() != VK_NULL_HANDLE && !eng.isTimedOutLocked()) {
            eng.vk().destroyFence(eng.device(), fence, nullptr);
        }
    }
};

struct ScopedDescriptorPool {
    VulkanComputeEngine& eng;
    VkDescriptorPool pool = VK_NULL_HANDLE;
    explicit ScopedDescriptorPool(VulkanComputeEngine& e) : eng(e) {}
    ~ScopedDescriptorPool() {
        if (pool != VK_NULL_HANDLE && eng.device() != VK_NULL_HANDLE && !eng.isTimedOutLocked()) {
            eng.vk().destroyDescriptorPool(eng.device(), pool, nullptr);
        }
    }
};

struct ScopedCommandBuffer {
    VulkanComputeEngine& eng;
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    explicit ScopedCommandBuffer(VulkanComputeEngine& e) : eng(e) {}
    ~ScopedCommandBuffer() {
        if (cmd != VK_NULL_HANDLE && eng.device() != VK_NULL_HANDLE && !eng.isTimedOutLocked()) {
            eng.vk().freeCommandBuffers(eng.device(), eng.commandPool(), 1, &cmd);
        }
    }
};

void emitComputeBarrier(
        const VulkanProcs& vk,
        VkCommandBuffer cmd,
        VkPipelineStageFlags srcStage,
        VkPipelineStageFlags dstStage,
        VkAccessFlags srcAccess,
        VkAccessFlags dstAccess) {
    VkMemoryBarrier barrier{};
    barrier.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
    barrier.srcAccessMask = srcAccess;
    barrier.dstAccessMask = dstAccess;
    vk.cmdPipelineBarrier(cmd, srcStage, dstStage, 0, 1, &barrier, 0, nullptr, 0, nullptr);
}

void writeBufferDescriptors(
        const VulkanProcs& vk,
        VkDevice device,
        VkDescriptorSet dstSet,
        const std::vector<std::pair<VkDescriptorType, const GpuBuffer*>>& entries) {
    std::vector<VkDescriptorBufferInfo> infos(entries.size());
    std::vector<VkWriteDescriptorSet> writes(entries.size());
    for (size_t i = 0; i < entries.size(); ++i) {
        infos[i].buffer = entries[i].second->buffer;
        infos[i].offset = 0;
        infos[i].range = VK_WHOLE_SIZE;

        writes[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[i].dstSet = dstSet;
        writes[i].dstBinding = static_cast<uint32_t>(i);
        writes[i].descriptorCount = 1;
        writes[i].descriptorType = entries[i].first;
        writes[i].pBufferInfo = &infos[i];
    }
    vk.updateDescriptorSets(device, static_cast<uint32_t>(writes.size()), writes.data(), 0, nullptr);
}

inline uint32_t divCeil(uint32_t n, uint32_t d) {
    return (n + d - 1u) / d;
}

} // namespace

const char* getVulkanGpuDeviceName() {
    auto& eng = VulkanComputeEngine::instance();
    std::lock_guard<std::mutex> lock(eng.mutex());
    if (!eng.ensureInitializedLocked()) {
        return "CPU";
    }
    return eng.deviceName();
}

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
        std::vector<float>& outRgbLinear) {
    if (!cfg.use2xAnisotropicSr) {
        return false;
    }
    const int W = meta.width;
    const int H = meta.height;
    if (W <= 0 || H <= 0 || (W & 1) != 0 || altFrames.empty()) {
        return false;
    }

    auto& eng = VulkanComputeEngine::instance();
    std::lock_guard<std::mutex> lock(eng.mutex());
    if (!eng.ensureInitializedLocked()) {
        return false;
    }
    ScopedTeardownGuard teardownGuard(eng);

    const int numAlt = static_cast<int>(altFrames.size());
    const int totalSlots = 1 + numAlt;

    // Verify all alt motion fields share consistent tiling dimensions
    const MotionField& mf0 = motionFields[altFrames[0].index];
    const int tilesX = mf0.tilesX;
    const int tilesY = mf0.tilesY;
    const int tileSizeFull = std::max(1, mf0.tileSizeFull);
    if (tilesX <= 0 || tilesY <= 0) {
        return false;
    }
    const size_t tilesPerFrame = static_cast<size_t>(tilesX) * tilesY;
    for (const auto& af : altFrames) {
        const auto& mf = motionFields[af.index];
        if (mf.tilesX != tilesX || mf.tilesY != tilesY || mf.tileSizeFull != tileSizeFull
                || mf.dx.size() < tilesPerFrame || mf.dy.size() < tilesPerFrame) {
            return false;
        }
    }

    // Strip geometry (64 1x rows + +/-2 halo = max 68 1x rows = 136 2x rows)
    constexpr int STRIP_H = 64;
    constexpr int MAX_HALO_1X = STRIP_H + 4;
    constexpr int MAX_REF_SLICE_1X = MAX_HALO_1X + 4;
    const int W2 = W * 2;
    const int maxHalo2x = MAX_HALO_1X * 2;

    // Pre-scan worst-case total raw rows needed across all strips (including handheld shake margin)
    size_t maxTotalRawRowsPerStrip = 0;
    const float tileFullF = static_cast<float>(tileSizeFull);
    for (int stripY0 = 0; stripY0 < H; stripY0 += STRIP_H) {
        const int stripY1 = std::min(H, stripY0 + STRIP_H);
        const int haloY0 = std::max(0, stripY0 - 2);
        const int haloY1 = std::min(H, stripY1 + 2);

        const int refSrcY0 = std::max(0, haloY0 - 1);
        const int refSrcY1 = std::min(H, haloY1 + 1);
        size_t rowsSum = static_cast<size_t>(refSrcY1 - refSrcY0);

        const int tyMin = std::max(0, static_cast<int>(std::floor((static_cast<float>(haloY0) + 0.5f) / tileFullF - 0.5f)));
        const int tyMax = std::min(tilesY - 1, static_cast<int>(std::ceil((static_cast<float>(haloY1 - 1) + 0.5f) / tileFullF - 0.5f)));

        for (const auto& af : altFrames) {
            const auto& mf = motionFields[af.index];
            float minDy = 1e9f, maxDy = -1e9f;
            for (int ty = tyMin; ty <= tyMax; ++ty) {
                const size_t rowBase = static_cast<size_t>(ty) * tilesX;
                for (int tx = 0; tx < tilesX; ++tx) {
                    const float dy = mf.dy[rowBase + tx];
                    if (dy < minDy) minDy = dy;
                    if (dy > maxDy) maxDy = dy;
                }
            }
            if (minDy > maxDy) { minDy = 0.0f; maxDy = 0.0f; }
            const int srcY0 = std::max(0, std::min(H - 1, static_cast<int>(std::floor(static_cast<float>(haloY0) + minDy)) - 3));
            const int srcY1 = std::max(srcY0 + 1, std::min(H, static_cast<int>(std::ceil(static_cast<float>(haloY1) + maxDy)) + 3));
            rowsSum += static_cast<size_t>(srcY1 - srcY0);
        }
        if (rowsSum > maxTotalRawRowsPerStrip) {
            maxTotalRawRowsPerStrip = rowsSum;
        }
    }

    const VkDeviceSize uboBytes = sizeof(GpuSrParams);
    const VkDeviceSize refRgbSliceBytes = static_cast<VkDeviceSize>(MAX_REF_SLICE_1X) * W * 3 * sizeof(float);
    const VkDeviceSize rawSlicesBytes = static_cast<VkDeviceSize>(maxTotalRawRowsPerStrip) * W * sizeof(uint16_t);
    const VkDeviceSize frameMetaBytes = static_cast<VkDeviceSize>(totalSlots) * sizeof(GpuFrameInfo);
    const VkDeviceSize motionBytes = static_cast<VkDeviceSize>(numAlt) * tilesPerFrame * 4 * sizeof(float);
    const bool hasLsc = (meta.lscWidth > 1 && meta.lscHeight > 1
            && static_cast<int>(meta.lscMap.size()) >= meta.lscWidth * meta.lscHeight * 4);
    const VkDeviceSize lscBytes = hasLsc
            ? static_cast<VkDeviceSize>(meta.lscWidth) * meta.lscHeight * 4 * sizeof(float)
            : static_cast<VkDeviceSize>(4 * sizeof(float));
    const VkDeviceSize strip2xBytes = static_cast<VkDeviceSize>(maxHalo2x) * W2 * 4 * sizeof(float);
    const VkDeviceSize horizTmpBytes = static_cast<VkDeviceSize>(maxHalo2x) * W * 4 * sizeof(float);
    const VkDeviceSize outStripBytes = static_cast<VkDeviceSize>(STRIP_H) * W * 3 * sizeof(float);

    // Check against hardware SSBO size cap (and 96 MB safety cap for rawSlices)
    const VkDeviceSize maxSsbo = eng.limits().maxStorageBufferRange;
    if (rawSlicesBytes > 96ULL * 1024ULL * 1024ULL
            || refRgbSliceBytes > maxSsbo
            || rawSlicesBytes > maxSsbo
            || motionBytes > maxSsbo
            || strip2xBytes > maxSsbo
            || horizTmpBytes > maxSsbo
            || outStripBytes > maxSsbo) {
        VK_LOGW("SR2x buffer exceeds GPU limit (rawSlices=%llu MB, maxSSBO=%llu MB); fallback to CPU",
                static_cast<unsigned long long>(rawSlicesBytes / (1024ULL * 1024ULL)),
                static_cast<unsigned long long>(maxSsbo / (1024ULL * 1024ULL)));
        return false;
    }

    // Allocate all buffers (RAII-scoped: automatically freed on return)
    ScopedGpuBuffer uboBuf(eng), refSliceBuf(eng), rawSlicesBuf(eng), frameMetaBuf(eng);
    ScopedGpuBuffer motionBuf(eng), lscBuf(eng), strip2xBuf(eng), horizTmpBuf(eng), outStripBuf(eng);

    if (!eng.allocateBufferLocked(uboBytes, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, true, uboBuf.buf)
            || !eng.allocateBufferLocked(refRgbSliceBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, refSliceBuf.buf)
            || !eng.allocateBufferLocked(rawSlicesBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, rawSlicesBuf.buf)
            || !eng.allocateBufferLocked(frameMetaBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, frameMetaBuf.buf)
            || !eng.allocateBufferLocked(motionBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, motionBuf.buf)
            || !eng.allocateBufferLocked(lscBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, lscBuf.buf)
            || !eng.allocateBufferLocked(strip2xBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false, strip2xBuf.buf)
            || !eng.allocateBufferLocked(horizTmpBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false, horizTmpBuf.buf)
            || !eng.allocateBufferLocked(outStripBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, outStripBuf.buf)) {
        VK_LOGW("Failed to allocate Vulkan SR2x buffers; fallback to CPU");
        return false;
    }

    // Populate constant UBO
    GpuSrParams params{};
    params.W = W;
    params.H = H;
    params.cfaPattern = meta.cfaPattern;
    params.numAlt = numAlt;
    params.hasHighlightFrames = hasHighlightFrames ? 1 : 0;
    params.lscWidth = hasLsc ? meta.lscWidth : 0;
    params.lscHeight = hasLsc ? meta.lscHeight : 0;
    params.tilesX = tilesX;
    params.tilesY = tilesY;
    params.tileSizeFull = tileSizeFull;
    params.tau = std::max(1.5f, cfg.ghostRejectSigma);
    params.isoSigma = std::max(0.32f, cfg.splatSigma);
    params.sigPerpMin = std::max(0.22f, cfg.anisoSigmaPerp);
    params.sigParMax = std::max(params.isoSigma, cfg.anisoSigmaPar);
    params.clipKnee = cfg.highlightClipKnee;
    params.clipCeil = cfg.highlightClipCeil;
    for (int c = 0; c < 4; ++c) {
        params.blackLevel[c] = meta.blackLevel[c];
        params.invRange[c] = invRange[c];
        params.wb[c] = wb[c];
        params.noiseS[c] = meta.noiseProfileS[c];
        params.noiseO[c] = meta.noiseProfileO[c];
        params.lanczosK0[c] = lanczosK[c];
        params.lanczosK1[c] = lanczosK[c + 4];
    }
    std::memcpy(uboBuf.buf.mapped, &params, sizeof(params));
    eng.flushIfNeededLocked(uboBuf.buf);

    // Upload motion vectors ONCE for all accepted alternate frames
    auto* motionDst = static_cast<float*>(motionBuf.buf.mapped);
    for (int ai = 0; ai < numAlt; ++ai) {
        const auto& mf = motionFields[altFrames[ai].index];
        const bool hasConf = mf.confidence.size() >= tilesPerFrame;
        float* frameDst = motionDst + static_cast<size_t>(ai) * tilesPerFrame * 4;
        for (size_t t = 0; t < tilesPerFrame; ++t) {
            frameDst[t * 4 + 0] = mf.dx[t];
            frameDst[t * 4 + 1] = mf.dy[t];
            frameDst[t * 4 + 2] = hasConf ? mf.confidence[t] : 1.0f;
            frameDst[t * 4 + 3] = 0.0f;
        }
    }
    eng.flushIfNeededLocked(motionBuf.buf);

    // Upload LSC map ONCE
    if (hasLsc) {
        std::memcpy(lscBuf.buf.mapped, meta.lscMap.data(), lscBytes);
    } else {
        const float ones[4] = {1.0f, 1.0f, 1.0f, 1.0f};
        std::memcpy(lscBuf.buf.mapped, ones, sizeof(ones));
    }
    eng.flushIfNeededLocked(lscBuf.buf);

    // Create descriptor pool & 3 descriptor sets (1 per stage)
    ScopedDescriptorPool dpool(eng);
    VkDescriptorPoolSize poolSizes[2] = {
        {VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 3},
        {VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 10}
    };
    VkDescriptorPoolCreateInfo dpci{};
    dpci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    dpci.maxSets = 3;
    dpci.poolSizeCount = 2;
    dpci.pPoolSizes = poolSizes;
    if (eng.vk().createDescriptorPool(eng.device(), &dpci, nullptr, &dpool.pool) != VK_SUCCESS) {
        return false;
    }

    VkDescriptorSetLayout layouts[3] = {
        eng.stageSr2xEwa().setLayout,
        eng.stageLanczos2H().setLayout,
        eng.stageLanczos2V().setLayout
    };
    VkDescriptorSet sets[3] = {};
    VkDescriptorSetAllocateInfo dsai{};
    dsai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
    dsai.descriptorPool = dpool.pool;
    dsai.descriptorSetCount = 3;
    dsai.pSetLayouts = layouts;
    if (eng.vk().allocateDescriptorSets(eng.device(), &dsai, sets) != VK_SUCCESS) {
        return false;
    }

    const VkDescriptorType UBO = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
    const VkDescriptorType SSBO = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    writeBufferDescriptors(eng.vk(), eng.device(), sets[0], {
        {UBO, &uboBuf.buf},
        {SSBO, &refSliceBuf.buf},
        {SSBO, &rawSlicesBuf.buf},
        {SSBO, &frameMetaBuf.buf},
        {SSBO, &motionBuf.buf},
        {SSBO, &lscBuf.buf},
        {SSBO, &strip2xBuf.buf}
    });
    writeBufferDescriptors(eng.vk(), eng.device(), sets[1], {
        {UBO, &uboBuf.buf},
        {SSBO, &strip2xBuf.buf},
        {SSBO, &horizTmpBuf.buf}
    });
    writeBufferDescriptors(eng.vk(), eng.device(), sets[2], {
        {UBO, &uboBuf.buf},
        {SSBO, &horizTmpBuf.buf},
        {SSBO, &outStripBuf.buf}
    });

    // Allocate reusable command buffer + fence
    ScopedCommandBuffer cmdWrap(eng);
    VkCommandBufferAllocateInfo cbai{};
    cbai.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cbai.commandPool = eng.commandPool();
    cbai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cbai.commandBufferCount = 1;
    if (eng.vk().allocateCommandBuffers(eng.device(), &cbai, &cmdWrap.cmd) != VK_SUCCESS) {
        return false;
    }

    ScopedFence fenceWrap(eng);
    VkFenceCreateInfo fci{};
    fci.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    if (eng.vk().createFence(eng.device(), &fci, nullptr, &fenceWrap.fence) != VK_SUCCESS) {
        return false;
    }

    outRgbLinear.resize(static_cast<size_t>(W) * H * 3);
    const auto& vk = eng.vk();
    const uint32_t wordsPerRow = static_cast<uint32_t>(W / 2);

    // Stream image strip-by-strip (48 fast ~5ms GPU chunks -> zero TDR, smooth UI!)
    for (int stripY0 = 0; stripY0 < H; stripY0 += STRIP_H) {
        const int stripY1 = std::min(H, stripY0 + STRIP_H);
        const int stripRows1x = stripY1 - stripY0;
        const int haloY0 = std::max(0, stripY0 - 2);
        const int haloY1 = std::min(H, stripY1 + 2);
        const int haloRows1x = haloY1 - haloY0;
        const int haloRows2x = haloRows1x * 2;

        // 1. Copy reference linear RGB slice [haloY0-2 .. haloY1+2)
        const int refSliceY0 = std::max(0, haloY0 - 2);
        const int refSliceY1 = std::min(H, haloY1 + 2);
        const int refSliceRows = refSliceY1 - refSliceY0;
        std::memcpy(refSliceBuf.buf.mapped,
                refRgb.data() + static_cast<size_t>(refSliceY0) * W * 3,
                static_cast<size_t>(refSliceRows) * W * 3 * sizeof(float));
        eng.flushIfNeededLocked(refSliceBuf.buf);

        // 2. Pack active RAW row slices for ref frame + all accepted alt frames
        auto* rawDstWords = static_cast<uint32_t*>(rawSlicesBuf.buf.mapped);
        auto* metaDst = static_cast<GpuFrameInfo*>(frameMetaBuf.buf.mapped);
        uint32_t curWordOffset = 0;

        // Slot 0: Reference frame
        const int refSrcY0 = std::max(0, haloY0 - 1);
        const int refSrcY1 = std::min(H, haloY1 + 1);
        const int refSrcRows = refSrcY1 - refSrcY0;
        std::memcpy(rawDstWords + curWordOffset,
                frames[refIndex].data() + static_cast<size_t>(refSrcY0) * W,
                static_cast<size_t>(refSrcRows) * W * sizeof(uint16_t));
        metaDst[0] = {curWordOffset, refSrcY0, refSrcRows, 0, 1.0f, 1.0f, 0, 0};
        curWordOffset += static_cast<uint32_t>(refSrcRows) * wordsPerRow;

        const int tyMin = std::max(0, static_cast<int>(std::floor((static_cast<float>(haloY0) + 0.5f) / tileFullF - 0.5f)));
        const int tyMax = std::min(tilesY - 1, static_cast<int>(std::ceil((static_cast<float>(haloY1 - 1) + 0.5f) / tileFullF - 0.5f)));

        // Slots 1..numAlt: Alternate frames
        for (int ai = 0; ai < numAlt; ++ai) {
            const auto& af = altFrames[ai];
            const auto& mf = motionFields[af.index];
            float minDy = 1e9f, maxDy = -1e9f;
            for (int ty = tyMin; ty <= tyMax; ++ty) {
                const size_t rowBase = static_cast<size_t>(ty) * tilesX;
                for (int tx = 0; tx < tilesX; ++tx) {
                    const float dy = mf.dy[rowBase + tx];
                    if (dy < minDy) minDy = dy;
                    if (dy > maxDy) maxDy = dy;
                }
            }
            if (minDy > maxDy) { minDy = 0.0f; maxDy = 0.0f; }
            const int srcY0 = std::max(0, std::min(H - 1, static_cast<int>(std::floor(static_cast<float>(haloY0) + minDy)) - 3));
            const int srcY1 = std::max(srcY0 + 1, std::min(H, static_cast<int>(std::ceil(static_cast<float>(haloY1) + maxDy)) + 3));
            const int srcRows = srcY1 - srcY0;
            const uint32_t neededWords = static_cast<uint32_t>(srcRows) * wordsPerRow;
            if (static_cast<VkDeviceSize>(curWordOffset + neededWords) * sizeof(uint32_t) > rawSlicesBytes) {
                return false;
            }

            std::memcpy(rawDstWords + curWordOffset,
                    frames[af.index].data() + static_cast<size_t>(srcY0) * W,
                    static_cast<size_t>(srcRows) * W * sizeof(uint16_t));
            metaDst[ai + 1] = {
                curWordOffset,
                srcY0,
                srcRows,
                static_cast<int32_t>(static_cast<size_t>(ai) * tilesPerFrame),
                af.evScale,
                af.gyroWeight,
                af.isHighlight ? 1 : 0,
                0
            };
            curWordOffset += neededWords;
        }
        eng.flushIfNeededLocked(rawSlicesBuf.buf);
        eng.flushIfNeededLocked(frameMetaBuf.buf);

        // 3. Record 3-stage strip compute pipeline: sr2x_ewa -> lanczos2_h -> lanczos2_v
        if (vk.resetCommandBuffer(cmdWrap.cmd, 0) != VK_SUCCESS) {
            return false;
        }
        VkCommandBufferBeginInfo cbbi{};
        cbbi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        cbbi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        if (vk.beginCommandBuffer(cmdWrap.cmd, &cbbi) != VK_SUCCESS) {
            return false;
        }

        GpuStripPushConstants pc{haloY0, haloRows1x, refSliceY0, refSliceRows, stripY0, stripRows1x};

        // Pass 1: 2x Anisotropic EWA Super-Resolution + Dual-Exposure Linear Fusion
        vk.cmdBindPipeline(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE, eng.stageSr2xEwa().pipeline);
        vk.cmdBindDescriptorSets(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE,
                eng.stageSr2xEwa().pipelineLayout, 0, 1, &sets[0], 0, nullptr);
        vk.cmdPushConstants(cmdWrap.cmd, eng.stageSr2xEwa().pipelineLayout,
                VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
        vk.cmdDispatch(cmdWrap.cmd, divCeil(static_cast<uint32_t>(W), 16u),
                divCeil(static_cast<uint32_t>(haloRows1x), 8u), 1u);

        emitComputeBarrier(vk, cmdWrap.cmd,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);

        // Pass 2A: Separable Horizontal 8-Tap Anti-Ringing Lanczos2 (2W -> W)
        vk.cmdBindPipeline(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE, eng.stageLanczos2H().pipeline);
        vk.cmdBindDescriptorSets(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE,
                eng.stageLanczos2H().pipelineLayout, 0, 1, &sets[1], 0, nullptr);
        vk.cmdPushConstants(cmdWrap.cmd, eng.stageLanczos2H().pipelineLayout,
                VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
        vk.cmdDispatch(cmdWrap.cmd, divCeil(static_cast<uint32_t>(W), 16u),
                divCeil(static_cast<uint32_t>(haloRows2x), 8u), 1u);

        emitComputeBarrier(vk, cmdWrap.cmd,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);

        // Pass 2B: Separable Vertical 8-Tap Anti-Ringing Lanczos2 (2H -> H)
        vk.cmdBindPipeline(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE, eng.stageLanczos2V().pipeline);
        vk.cmdBindDescriptorSets(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE,
                eng.stageLanczos2V().pipelineLayout, 0, 1, &sets[2], 0, nullptr);
        vk.cmdPushConstants(cmdWrap.cmd, eng.stageLanczos2V().pipelineLayout,
                VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
        vk.cmdDispatch(cmdWrap.cmd, divCeil(static_cast<uint32_t>(W), 16u),
                divCeil(static_cast<uint32_t>(stripRows1x), 8u), 1u);

        emitComputeBarrier(vk, cmdWrap.cmd,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);

        if (vk.endCommandBuffer(cmdWrap.cmd) != VK_SUCCESS) {
            return false;
        }
        if (!eng.submitAndWaitLocked(cmdWrap.cmd, fenceWrap.fence)) {
            return false;
        }

        // 4. Copy finished 1x RGB strip directly into outRgbLinear
        eng.invalidateIfNeededLocked(outStripBuf.buf);
        std::memcpy(outRgbLinear.data() + static_cast<size_t>(stripY0) * W * 3,
                outStripBuf.buf.mapped,
                static_cast<size_t>(stripRows1x) * W * 3 * sizeof(float));
    }

    return true;
}

bool tryGpuRestoreOpticalEdgeAcuity(
        const std::vector<float>& origY,
        int width,
        int height,
        const UltraRawMetadata& meta,
        const PipelineConfig& cfg,
        std::vector<float>& outScaleY) {
    if (cfg.rlIterations <= 0 || cfg.rlDampStrength <= 0.0f || width <= 0 || height <= 0) {
        return false;
    }
    const size_t N = static_cast<size_t>(width) * height;
    if (origY.size() < N) {
        return false;
    }

    auto& eng = VulkanComputeEngine::instance();
    std::lock_guard<std::mutex> lock(eng.mutex());
    if (!eng.ensureInitializedLocked()) {
        return false;
    }
    ScopedTeardownGuard teardownGuard(eng);

    const VkDeviceSize planeBytes = static_cast<VkDeviceSize>(N) * sizeof(float);
    if (planeBytes > eng.limits().maxStorageBufferRange) {
        VK_LOGW("RL plane (%llu MB) exceeds GPU maxSSBO (%llu MB); fallback to CPU",
                static_cast<unsigned long long>(planeBytes / (1024ULL * 1024ULL)),
                static_cast<unsigned long long>(eng.limits().maxStorageBufferRange / (1024ULL * 1024ULL)));
        return false;
    }

    // Allocate 5 scalar planes (50.3 MB each at 12.6MP; ratioBuf is reused for final scaleOut!)
    ScopedGpuBuffer origBuf(eng), estBuf(eng), ratioBuf(eng), tmpHCBuf(eng), tmpHEBuf(eng);
    if (!eng.allocateBufferLocked(planeBytes,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT, true, origBuf.buf)
            || !eng.allocateBufferLocked(planeBytes,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT, false, estBuf.buf)
            || !eng.allocateBufferLocked(planeBytes,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, ratioBuf.buf)
            || !eng.allocateBufferLocked(planeBytes,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false, tmpHCBuf.buf)
            || !eng.allocateBufferLocked(planeBytes,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false, tmpHEBuf.buf)) {
        VK_LOGW("Failed to allocate Vulkan RL buffers; fallback to CPU");
        return false;
    }

    // Upload origY ONCE
    std::memcpy(origBuf.buf.mapped, origY.data(), planeBytes);
    eng.flushIfNeededLocked(origBuf.buf);

    // Precompute exact 5-tap center & 7-tap corner Gaussian PSF kernels matching ultra_raw_tone.cpp
    const float sigC = std::max(0.2f, cfg.rlSigmaCenter);
    const float inv2sC = 1.0f / (2.0f * sigC * sigC);
    const float wc1 = std::exp(-1.0f * inv2sC);
    const float wc2 = std::exp(-4.0f * inv2sC);
    const float invSumC = 1.0f / (1.0f + 2.0f * wc1 + 2.0f * wc2);
    const float kC0 = invSumC;
    const float kC1 = wc1 * invSumC;
    const float kC2 = wc2 * invSumC;

    float kE0 = kC0, kE1 = kC1, kE2 = kC2, kE3 = 0.0f;
    if (std::fabs(cfg.rlSigmaCorner - cfg.rlSigmaCenter) >= 0.05f) {
        const float sigE = std::max(0.2f, cfg.rlSigmaCorner);
        const float inv2sE = 1.0f / (2.0f * sigE * sigE);
        const float we1 = std::exp(-1.0f * inv2sE);
        const float we2 = std::exp(-4.0f * inv2sE);
        const float we3 = std::exp(-9.0f * inv2sE);
        const float invSumE = 1.0f / (1.0f + 2.0f * (we1 + we2 + we3));
        kE0 = invSumE;
        kE1 = we1 * invSumE;
        kE2 = we2 * invSumE;
        kE3 = we3 * invSumE;
    }

    const float cx = 0.5f * static_cast<float>(width - 1);
    const float cy = 0.5f * static_cast<float>(height - 1);
    const float invMaxR2 = 1.0f / std::max(1.0f, cx * cx + cy * cy);
    const float noiseFloor = std::sqrt(std::max(1e-7f, meta.noiseProfileO[1])) * 2.5f + 0.0015f;
    const float strength = std::max(0.0f, std::min(1.0f, cfg.rlDampStrength));

    GpuRlPushConstants pc{
        width, height, cx, cy, invMaxR2,
        kC0, kC1, kC2,
        kE0, kE1, kE2, kE3,
        noiseFloor, strength
    };

    // 5 descriptor sets:
    //  0: rl_radial_h (estY -> tmpHC, tmpHE)
    //  1: rl_radial_v_ratio (tmpHC, tmpHE, origY -> ratio)
    //  2: rl_radial_h (ratio -> tmpHC, tmpHE)
    //  3: rl_radial_v_step (tmpHC, tmpHE, estY)
    //  4: rl_final_clamp (origY, estY -> ratio [reused as outScaleY])
    ScopedDescriptorPool dpool(eng);
    VkDescriptorPoolSize poolSize{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 16};
    VkDescriptorPoolCreateInfo dpci{};
    dpci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    dpci.maxSets = 5;
    dpci.poolSizeCount = 1;
    dpci.pPoolSizes = &poolSize;
    if (eng.vk().createDescriptorPool(eng.device(), &dpci, nullptr, &dpool.pool) != VK_SUCCESS) {
        return false;
    }

    VkDescriptorSetLayout layouts[5] = {
        eng.stageRlRadialH().setLayout,
        eng.stageRlRadialVRatio().setLayout,
        eng.stageRlRadialH().setLayout,
        eng.stageRlRadialVStep().setLayout,
        eng.stageRlFinalClamp().setLayout
    };
    VkDescriptorSet sets[5] = {};
    VkDescriptorSetAllocateInfo dsai{};
    dsai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
    dsai.descriptorPool = dpool.pool;
    dsai.descriptorSetCount = 5;
    dsai.pSetLayouts = layouts;
    if (eng.vk().allocateDescriptorSets(eng.device(), &dsai, sets) != VK_SUCCESS) {
        return false;
    }

    const VkDescriptorType SSBO = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    writeBufferDescriptors(eng.vk(), eng.device(), sets[0], {{SSBO, &estBuf.buf}, {SSBO, &tmpHCBuf.buf}, {SSBO, &tmpHEBuf.buf}});
    writeBufferDescriptors(eng.vk(), eng.device(), sets[1], {{SSBO, &tmpHCBuf.buf}, {SSBO, &tmpHEBuf.buf}, {SSBO, &origBuf.buf}, {SSBO, &ratioBuf.buf}});
    writeBufferDescriptors(eng.vk(), eng.device(), sets[2], {{SSBO, &ratioBuf.buf}, {SSBO, &tmpHCBuf.buf}, {SSBO, &tmpHEBuf.buf}});
    writeBufferDescriptors(eng.vk(), eng.device(), sets[3], {{SSBO, &tmpHCBuf.buf}, {SSBO, &tmpHEBuf.buf}, {SSBO, &estBuf.buf}});
    writeBufferDescriptors(eng.vk(), eng.device(), sets[4], {{SSBO, &origBuf.buf}, {SSBO, &estBuf.buf}, {SSBO, &ratioBuf.buf}});

    ScopedCommandBuffer cmdWrap(eng);
    VkCommandBufferAllocateInfo cbai{};
    cbai.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cbai.commandPool = eng.commandPool();
    cbai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cbai.commandBufferCount = 1;
    if (eng.vk().allocateCommandBuffers(eng.device(), &cbai, &cmdWrap.cmd) != VK_SUCCESS) {
        return false;
    }

    ScopedFence fenceWrap(eng);
    VkFenceCreateInfo fci{};
    fci.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    if (eng.vk().createFence(eng.device(), &fci, nullptr, &fenceWrap.fence) != VK_SUCCESS) {
        return false;
    }

    const auto& vk = eng.vk();
    const uint32_t gx = divCeil(static_cast<uint32_t>(width), 16u);
    const uint32_t gy = divCeil(static_cast<uint32_t>(height), 8u);

    // Submit in short 2-iteration batches so each GPU burst is ~25-40ms (0 UI jank / 0 TDR risk!)
    constexpr int kItersPerBatch = 2;
    for (int iterStart = 0; iterStart < cfg.rlIterations; iterStart += kItersPerBatch) {
        const int iterEnd = std::min(cfg.rlIterations, iterStart + kItersPerBatch);
        const bool isFirstBatch = (iterStart == 0);
        const bool isLastBatch = (iterEnd == cfg.rlIterations);

        if (vk.resetCommandBuffer(cmdWrap.cmd, 0) != VK_SUCCESS) {
            return false;
        }
        VkCommandBufferBeginInfo cbbi{};
        cbbi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        cbbi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        if (vk.beginCommandBuffer(cmdWrap.cmd, &cbbi) != VK_SUCCESS) {
            return false;
        }

        if (isFirstBatch) {
            VkBufferCopy copyRegion{0, 0, planeBytes};
            vk.cmdCopyBuffer(cmdWrap.cmd, origBuf.buf.buffer, estBuf.buf.buffer, 1, &copyRegion);
            emitComputeBarrier(vk, cmdWrap.cmd,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
        }

        for (int iter = iterStart; iter < iterEnd; ++iter) {
            // 1. Horizontal dual-sigma PSF on estY
            vk.cmdBindPipeline(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE, eng.stageRlRadialH().pipeline);
            vk.cmdBindDescriptorSets(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE,
                    eng.stageRlRadialH().pipelineLayout, 0, 1, &sets[0], 0, nullptr);
            vk.cmdPushConstants(cmdWrap.cmd, eng.stageRlRadialH().pipelineLayout,
                    VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
            vk.cmdDispatch(cmdWrap.cmd, gx, gy, 1u);

            emitComputeBarrier(vk, cmdWrap.cmd,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);

            // 2. Vertical dual-sigma PSF + radial blend + ratio = clamp(origY / blurred, 0.65, 1.45)
            vk.cmdBindPipeline(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE, eng.stageRlRadialVRatio().pipeline);
            vk.cmdBindDescriptorSets(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE,
                    eng.stageRlRadialVRatio().pipelineLayout, 0, 1, &sets[1], 0, nullptr);
            vk.cmdPushConstants(cmdWrap.cmd, eng.stageRlRadialVRatio().pipelineLayout,
                    VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
            vk.cmdDispatch(cmdWrap.cmd, gx, gy, 1u);

            emitComputeBarrier(vk, cmdWrap.cmd,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);

            // 3. Horizontal dual-sigma PSF on ratio
            vk.cmdBindPipeline(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE, eng.stageRlRadialH().pipeline);
            vk.cmdBindDescriptorSets(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE,
                    eng.stageRlRadialH().pipelineLayout, 0, 1, &sets[2], 0, nullptr);
            vk.cmdPushConstants(cmdWrap.cmd, eng.stageRlRadialH().pipelineLayout,
                    VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
            vk.cmdDispatch(cmdWrap.cmd, gx, gy, 1u);

            emitComputeBarrier(vk, cmdWrap.cmd,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);

            // 4. Vertical dual-sigma PSF + radial blend + estY = max(1e-5, estY * corr)
            vk.cmdBindPipeline(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE, eng.stageRlRadialVStep().pipeline);
            vk.cmdBindDescriptorSets(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE,
                    eng.stageRlRadialVStep().pipelineLayout, 0, 1, &sets[3], 0, nullptr);
            vk.cmdPushConstants(cmdWrap.cmd, eng.stageRlRadialVStep().pipelineLayout,
                    VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
            vk.cmdDispatch(cmdWrap.cmd, gx, gy, 1u);

            emitComputeBarrier(vk, cmdWrap.cmd,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
        }

        if (isLastBatch) {
            // 5. Strict 3x3 [localMin, localMax] overshoot clamp + edge gate -> scaleY into ratioBuf
            vk.cmdBindPipeline(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE, eng.stageRlFinalClamp().pipeline);
            vk.cmdBindDescriptorSets(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE,
                    eng.stageRlFinalClamp().pipelineLayout, 0, 1, &sets[4], 0, nullptr);
            vk.cmdPushConstants(cmdWrap.cmd, eng.stageRlFinalClamp().pipelineLayout,
                    VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
            vk.cmdDispatch(cmdWrap.cmd, gx, gy, 1u);

            emitComputeBarrier(vk, cmdWrap.cmd,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
        }

        if (vk.endCommandBuffer(cmdWrap.cmd) != VK_SUCCESS) {
            return false;
        }
        if (!eng.submitAndWaitLocked(cmdWrap.cmd, fenceWrap.fence)) {
            return false;
        }
    }

    eng.invalidateIfNeededLocked(ratioBuf.buf);
    outScaleY.resize(N);
    std::memcpy(outScaleY.data(), ratioBuf.buf.mapped, planeBytes);
    return true;
}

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
        std::vector<float>& Cbh2) {
    if (wh < 16 || hh < 16) return false;
    const size_t Nh = static_cast<size_t>(wh) * hh;
    if (Lh.size() < Nh || Crh.size() < Nh || Cbh.size() < Nh) return false;

    auto& eng = VulkanComputeEngine::instance();
    std::lock_guard<std::mutex> lock(eng.mutex());
    if (!eng.ensureInitializedLocked()) return false;
    ScopedTeardownGuard teardownGuard(eng);

    const VkDeviceSize bytes = static_cast<VkDeviceSize>(Nh) * sizeof(float);
    if (bytes > eng.limits().maxStorageBufferRange) return false;

    ScopedGpuBuffer inL(eng), inCr(eng), inCb(eng), outL(eng), outCr(eng), outCb(eng);
    if (!eng.allocateBufferLocked(bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, inL.buf)
            || !eng.allocateBufferLocked(bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, inCr.buf)
            || !eng.allocateBufferLocked(bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, inCb.buf)
            || !eng.allocateBufferLocked(bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, outL.buf)
            || !eng.allocateBufferLocked(bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, outCr.buf)
            || !eng.allocateBufferLocked(bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, outCb.buf)) {
        return false;
    }

    std::memcpy(inL.buf.mapped, Lh.data(), static_cast<size_t>(bytes));
    std::memcpy(inCr.buf.mapped, Crh.data(), static_cast<size_t>(bytes));
    std::memcpy(inCb.buf.mapped, Cbh.data(), static_cast<size_t>(bytes));
    eng.flushIfNeededLocked(inL.buf);
    eng.flushIfNeededLocked(inCr.buf);
    eng.flushIfNeededLocked(inCb.buf);

    ScopedDescriptorPool dpool(eng);
    VkDescriptorPoolSize poolSize{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 6};
    VkDescriptorPoolCreateInfo dpci{};
    dpci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    dpci.maxSets = 1;
    dpci.poolSizeCount = 1;
    dpci.pPoolSizes = &poolSize;
    if (eng.vk().createDescriptorPool(eng.device(), &dpci, nullptr, &dpool.pool) != VK_SUCCESS) return false;

    VkDescriptorSetLayout layout = eng.stageShadowDenoiseCoarse().setLayout;
    VkDescriptorSet dset = VK_NULL_HANDLE;
    VkDescriptorSetAllocateInfo dsai{};
    dsai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
    dsai.descriptorPool = dpool.pool;
    dsai.descriptorSetCount = 1;
    dsai.pSetLayouts = &layout;
    if (eng.vk().allocateDescriptorSets(eng.device(), &dsai, &dset) != VK_SUCCESS) return false;

    const VkDescriptorType SSBO = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    writeBufferDescriptors(eng.vk(), eng.device(), dset, {
        {SSBO, &inL.buf},
        {SSBO, &inCr.buf},
        {SSBO, &inCb.buf},
        {SSBO, &outL.buf},
        {SSBO, &outCr.buf},
        {SSBO, &outCb.buf}
    });

    ScopedCommandBuffer cmdWrap(eng);
    VkCommandBufferAllocateInfo cbai{};
    cbai.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cbai.commandPool = eng.commandPool();
    cbai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cbai.commandBufferCount = 1;
    if (eng.vk().allocateCommandBuffers(eng.device(), &cbai, &cmdWrap.cmd) != VK_SUCCESS) return false;

    ScopedFence fenceWrap(eng);
    VkFenceCreateInfo fci{};
    fci.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    if (eng.vk().createFence(eng.device(), &fci, nullptr, &fenceWrap.fence) != VK_SUCCESS) return false;

    const auto& vk = eng.vk();
    VkCommandBufferBeginInfo bi{};
    bi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    if (vk.beginCommandBuffer(cmdWrap.cmd, &bi) != VK_SUCCESS) return false;

    GpuShadowDenoiseCoarsePC pc{wh, hh, inv2SigL2, inv2SigC2};
    vk.cmdBindPipeline(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE, eng.stageShadowDenoiseCoarse().pipeline);
    vk.cmdBindDescriptorSets(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE,
            eng.stageShadowDenoiseCoarse().pipelineLayout, 0, 1, &dset, 0, nullptr);
    vk.cmdPushConstants(cmdWrap.cmd, eng.stageShadowDenoiseCoarse().pipelineLayout,
            VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
    vk.cmdDispatch(cmdWrap.cmd,
            static_cast<uint32_t>((wh + 15) / 16),
            static_cast<uint32_t>((hh + 7) / 8), 1);

    if (vk.endCommandBuffer(cmdWrap.cmd) != VK_SUCCESS) return false;
    if (!eng.submitAndWaitLocked(cmdWrap.cmd, fenceWrap.fence)) return false;

    eng.invalidateIfNeededLocked(outL.buf);
    eng.invalidateIfNeededLocked(outCr.buf);
    eng.invalidateIfNeededLocked(outCb.buf);
    Lh2.resize(Nh);
    Crh2.resize(Nh);
    Cbh2.resize(Nh);
    std::memcpy(Lh2.data(), outL.buf.mapped, static_cast<size_t>(bytes));
    std::memcpy(Crh2.data(), outCr.buf.mapped, static_cast<size_t>(bytes));
    std::memcpy(Cbh2.data(), outCb.buf.mapped, static_cast<size_t>(bytes));
    return true;
}

bool tryGpuShadowLumaDenoise(
        std::vector<float>& srgbLin,
        std::vector<float>& logLuma,
        int width,
        int height,
        float sigmaLog,
        float maxBlend) {
    if (width < 32 || height < 32 || maxBlend <= 0.005f || sigmaLog <= 1e-4f) return false;
    const size_t N = static_cast<size_t>(width) * height;
    if (srgbLin.size() < N * 3 || logLuma.size() < N) return false;

    auto& eng = VulkanComputeEngine::instance();
    std::lock_guard<std::mutex> lock(eng.mutex());
    if (!eng.ensureInitializedLocked()) return false;
    ScopedTeardownGuard teardownGuard(eng);

    // Strip height = 512 rows (+4 halo rows max for 5x5 kernel) -> ~30 MB peak VRAM!
    const int stripMaxRows = std::min(height, 512);
    const int haloMaxRows = std::min(height, stripMaxRows + 4);
    const VkDeviceSize inLogBytes = static_cast<VkDeviceSize>(width) * haloMaxRows * sizeof(float);
    const VkDeviceSize rgbStripBytes = static_cast<VkDeviceSize>(width) * stripMaxRows * 3 * sizeof(float);
    const VkDeviceSize outLogBytes = static_cast<VkDeviceSize>(width) * stripMaxRows * sizeof(float);
    if (rgbStripBytes > eng.limits().maxStorageBufferRange) return false;

    ScopedGpuBuffer inLogBuf(eng), rgbBuf(eng), outLogBuf(eng);
    if (!eng.allocateBufferLocked(inLogBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, inLogBuf.buf)
            || !eng.allocateBufferLocked(rgbStripBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, rgbBuf.buf)
            || !eng.allocateBufferLocked(outLogBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, outLogBuf.buf)) {
        return false;
    }

    ScopedDescriptorPool dpool(eng);
    VkDescriptorPoolSize poolSize{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 3};
    VkDescriptorPoolCreateInfo dpci{};
    dpci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    dpci.maxSets = 1;
    dpci.poolSizeCount = 1;
    dpci.pPoolSizes = &poolSize;
    if (eng.vk().createDescriptorPool(eng.device(), &dpci, nullptr, &dpool.pool) != VK_SUCCESS) return false;

    VkDescriptorSetLayout layout = eng.stageShadowDenoise().setLayout;
    VkDescriptorSet dset = VK_NULL_HANDLE;
    VkDescriptorSetAllocateInfo dsai{};
    dsai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
    dsai.descriptorPool = dpool.pool;
    dsai.descriptorSetCount = 1;
    dsai.pSetLayouts = &layout;
    if (eng.vk().allocateDescriptorSets(eng.device(), &dsai, &dset) != VK_SUCCESS) return false;

    const VkDescriptorType SSBO = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    writeBufferDescriptors(eng.vk(), eng.device(), dset, {
        {SSBO, &inLogBuf.buf},
        {SSBO, &rgbBuf.buf},
        {SSBO, &outLogBuf.buf}
    });

    ScopedCommandBuffer cmdWrap(eng);
    VkCommandBufferAllocateInfo cbai{};
    cbai.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cbai.commandPool = eng.commandPool();
    cbai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cbai.commandBufferCount = 1;
    if (eng.vk().allocateCommandBuffers(eng.device(), &cbai, &cmdWrap.cmd) != VK_SUCCESS) return false;

    ScopedFence fenceWrap(eng);
    VkFenceCreateInfo fci{};
    fci.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    if (eng.vk().createFence(eng.device(), &fci, nullptr, &fenceWrap.fence) != VK_SUCCESS) return false;

    std::vector<float> cleanLog(N);
    const float inv2SigLog2 = 1.0f / (2.0f * sigmaLog * sigmaLog);
    const auto& vk = eng.vk();

    for (int stripY0 = 0; stripY0 < height; stripY0 += stripMaxRows) {
        const int stripRows = std::min(stripMaxRows, height - stripY0);
        const int haloY0 = std::max(0, stripY0 - 2);
        const int haloY1 = std::min(height, stripY0 + stripRows + 2);
        const int haloRows = haloY1 - haloY0;

        std::memcpy(inLogBuf.buf.mapped,
                logLuma.data() + static_cast<size_t>(haloY0) * width,
                static_cast<size_t>(haloRows) * width * sizeof(float));
        eng.flushIfNeededLocked(inLogBuf.buf);

        std::memcpy(rgbBuf.buf.mapped,
                srgbLin.data() + static_cast<size_t>(stripY0) * width * 3,
                static_cast<size_t>(stripRows) * width * 3 * sizeof(float));
        eng.flushIfNeededLocked(rgbBuf.buf);

        VkCommandBufferBeginInfo bi{};
        bi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        if (vk.beginCommandBuffer(cmdWrap.cmd, &bi) != VK_SUCCESS) return false;

        GpuShadowDenoisePC pc{width, height, stripY0, stripRows, haloY0, haloRows, inv2SigLog2, maxBlend};
        vk.cmdBindPipeline(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE, eng.stageShadowDenoise().pipeline);
        vk.cmdBindDescriptorSets(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE,
                eng.stageShadowDenoise().pipelineLayout, 0, 1, &dset, 0, nullptr);
        vk.cmdPushConstants(cmdWrap.cmd, eng.stageShadowDenoise().pipelineLayout,
                VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
        vk.cmdDispatch(cmdWrap.cmd,
                static_cast<uint32_t>((width + 15) / 16),
                static_cast<uint32_t>((stripRows + 7) / 8), 1);

        if (vk.endCommandBuffer(cmdWrap.cmd) != VK_SUCCESS) return false;
        if (!eng.submitAndWaitLocked(cmdWrap.cmd, fenceWrap.fence)) return false;

        eng.invalidateIfNeededLocked(rgbBuf.buf);
        eng.invalidateIfNeededLocked(outLogBuf.buf);
        std::memcpy(srgbLin.data() + static_cast<size_t>(stripY0) * width * 3,
                rgbBuf.buf.mapped,
                static_cast<size_t>(stripRows) * width * 3 * sizeof(float));
        std::memcpy(cleanLog.data() + static_cast<size_t>(stripY0) * width,
                outLogBuf.buf.mapped,
                static_cast<size_t>(stripRows) * width * sizeof(float));
    }
    logLuma.swap(cleanLog);
    return true;
}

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
        std::vector<uint32_t>& outArgb8888) {
    if (width <= 0 || height <= 0) return false;
    const size_t N = static_cast<size_t>(width) * height;
    if (srgbLin.size() < N * 3 || logLuma.size() < N || fineBlur.size() < N
            || chromaCr.size() < N || chromaCb.size() < N) {
        return false;
    }

    auto& eng = VulkanComputeEngine::instance();
    std::lock_guard<std::mutex> lock(eng.mutex());
    if (!eng.ensureInitializedLocked()) {
        return false;
    }
    ScopedTeardownGuard teardownGuard(eng);

    // Strip height = 512 rows (+2 halo rows max) -> ~24 MB srgbLin strip, ~44 MB total peak VRAM!
    const int stripMaxRows = std::min(height, 512);
    const int haloMaxRows = std::min(height, stripMaxRows + 2);
    const VkDeviceSize uboBytes = sizeof(GpuToneParams);
    const VkDeviceSize srgbStripBytes = static_cast<VkDeviceSize>(width) * haloMaxRows * 3 * sizeof(float);
    const VkDeviceSize scalarStripBytes = static_cast<VkDeviceSize>(width) * stripMaxRows * sizeof(float);
    const VkDeviceSize chromaStripBytes = static_cast<VkDeviceSize>(width) * haloMaxRows * 2 * sizeof(float);
    const VkDeviceSize outStripBytes = static_cast<VkDeviceSize>(width) * stripMaxRows * sizeof(uint32_t);

    // Pack coarse pyramid levels (l2, l3, l4, l5) + optional Vivid regionLumHalf into one flat buffer
    const int off2 = 0;
    const int off3 = off2 + static_cast<int>(l2.size());
    const int off4 = off3 + static_cast<int>(l3.size());
    const int off5 = off4 + static_cast<int>(l4.size());
    const int offReg = off5 + static_cast<int>(l5.size());
    const bool hasReg = (extraShadowEv > 0.0f && !regionLumHalf.empty() && wReg >= 2 && hReg >= 2);
    const size_t totalPyrFloats = std::max<size_t>(1,
            static_cast<size_t>(offReg) + (hasReg ? regionLumHalf.size() : 0));
    const VkDeviceSize pyrBytes = static_cast<VkDeviceSize>(totalPyrFloats) * sizeof(float);

    if (srgbStripBytes > eng.limits().maxStorageBufferRange
            || pyrBytes > eng.limits().maxStorageBufferRange) {
        return false;
    }

    ScopedGpuBuffer uboBuf(eng), srgbBuf(eng), logBuf(eng), fineBuf(eng), pyrBuf(eng), chromaBuf(eng), outBuf(eng);
    if (!eng.allocateBufferLocked(uboBytes, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, true, uboBuf.buf)
            || !eng.allocateBufferLocked(srgbStripBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, srgbBuf.buf)
            || !eng.allocateBufferLocked(scalarStripBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, logBuf.buf)
            || !eng.allocateBufferLocked(scalarStripBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, fineBuf.buf)
            || !eng.allocateBufferLocked(pyrBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, pyrBuf.buf)
            || !eng.allocateBufferLocked(chromaStripBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, chromaBuf.buf)
            || !eng.allocateBufferLocked(outStripBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, outBuf.buf)) {
        VK_LOGW("Failed to allocate Vulkan tone_map buffers; fallback to CPU");
        return false;
    }

    GpuToneParams ubo{};
    ubo.W = width;
    ubo.H = height;
    ubo.w2 = std::max(1, w2);
    ubo.h2 = std::max(1, h2);
    ubo.w3 = std::max(1, w3);
    ubo.h3 = std::max(1, h3);
    ubo.w4 = std::max(1, w4);
    ubo.h4 = std::max(1, h4);
    ubo.w5 = std::max(1, w5);
    ubo.h5 = std::max(1, h5);
    ubo.off2 = off2;
    ubo.off3 = off3;
    ubo.off4 = off4;
    ubo.off5 = off5;
    ubo.colorProfile = colorProfile;
    ubo.useNightChroma = useNightChroma ? 1 : 0;
    ubo.ft = ft;
    ubo.lc = lc;
    ubo.gd = gd;
    ubo.cd = cd;
    ubo.comp = comp;
    ubo.effectiveShadowLiftEv = effectiveShadowLiftEv;
    ubo.chromaCeiling = chromaCeiling;
    ubo.chromaMaxBlend = chromaMaxBlend;
    ubo.wReg = hasReg ? wReg : 0;
    ubo.hReg = hasReg ? hReg : 0;
    ubo.offReg = offReg;
    ubo.extraShadowEv = hasReg ? extraShadowEv : 0.0f;
    ubo.highlightWhitePoint = std::max(2.5f, highlightWhitePoint);
    std::memcpy(uboBuf.buf.mapped, &ubo, sizeof(ubo));
    eng.flushIfNeededLocked(uboBuf.buf);

    // Upload coarse pyramid (+ optional Vivid regionLumHalf) once
    auto* pyrDst = static_cast<float*>(pyrBuf.buf.mapped);
    if (!l2.empty()) std::memcpy(pyrDst + off2, l2.data(), l2.size() * sizeof(float));
    if (!l3.empty()) std::memcpy(pyrDst + off3, l3.data(), l3.size() * sizeof(float));
    if (!l4.empty()) std::memcpy(pyrDst + off4, l4.data(), l4.size() * sizeof(float));
    if (!l5.empty()) std::memcpy(pyrDst + off5, l5.data(), l5.size() * sizeof(float));
    if (hasReg) std::memcpy(pyrDst + offReg, regionLumHalf.data(), regionLumHalf.size() * sizeof(float));
    eng.flushIfNeededLocked(pyrBuf.buf);

    ScopedDescriptorPool dpool(eng);
    VkDescriptorPoolSize poolSizes[2] = {
        {VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 1},
        {VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 6}
    };
    VkDescriptorPoolCreateInfo dpci{};
    dpci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    dpci.maxSets = 1;
    dpci.poolSizeCount = 2;
    dpci.pPoolSizes = poolSizes;
    if (eng.vk().createDescriptorPool(eng.device(), &dpci, nullptr, &dpool.pool) != VK_SUCCESS) {
        return false;
    }

    VkDescriptorSetLayout layout = eng.stageToneMap().setLayout;
    VkDescriptorSet dset = VK_NULL_HANDLE;
    VkDescriptorSetAllocateInfo dsai{};
    dsai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
    dsai.descriptorPool = dpool.pool;
    dsai.descriptorSetCount = 1;
    dsai.pSetLayouts = &layout;
    if (eng.vk().allocateDescriptorSets(eng.device(), &dsai, &dset) != VK_SUCCESS) {
        return false;
    }

    const VkDescriptorType UBO = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
    const VkDescriptorType SSBO = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    writeBufferDescriptors(eng.vk(), eng.device(), dset, {
        {UBO,  &uboBuf.buf},
        {SSBO, &srgbBuf.buf},
        {SSBO, &logBuf.buf},
        {SSBO, &fineBuf.buf},
        {SSBO, &pyrBuf.buf},
        {SSBO, &chromaBuf.buf},
        {SSBO, &outBuf.buf}
    });

    ScopedCommandBuffer cmdWrap(eng);
    VkCommandBufferAllocateInfo cbai{};
    cbai.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cbai.commandPool = eng.commandPool();
    cbai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cbai.commandBufferCount = 1;
    if (eng.vk().allocateCommandBuffers(eng.device(), &cbai, &cmdWrap.cmd) != VK_SUCCESS) {
        return false;
    }

    ScopedFence fenceWrap(eng);
    VkFenceCreateInfo fci{};
    fci.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    if (eng.vk().createFence(eng.device(), &fci, nullptr, &fenceWrap.fence) != VK_SUCCESS) {
        return false;
    }

    outArgb8888.resize(N);
    const auto& vk = eng.vk();
    const uint32_t gx = divCeil(static_cast<uint32_t>(width), 16u);

    for (int stripY0 = 0; stripY0 < height; stripY0 += stripMaxRows) {
        const int stripRows = std::min(stripMaxRows, height - stripY0);
        const int haloY0 = std::max(0, stripY0 - 1);
        const int haloY1 = std::min(height, stripY0 + stripRows + 1);
        const int haloRows = haloY1 - haloY0;

        // Upload strip inputs
        const size_t srgbCount = static_cast<size_t>(width) * haloRows * 3;
        std::memcpy(srgbBuf.buf.mapped,
                srgbLin.data() + static_cast<size_t>(haloY0) * width * 3,
                srgbCount * sizeof(float));
        eng.flushIfNeededLocked(srgbBuf.buf);

        const size_t stripPixels = static_cast<size_t>(width) * stripRows;
        std::memcpy(logBuf.buf.mapped,
                logLuma.data() + static_cast<size_t>(stripY0) * width,
                stripPixels * sizeof(float));
        eng.flushIfNeededLocked(logBuf.buf);

        std::memcpy(fineBuf.buf.mapped,
                fineBlur.data() + static_cast<size_t>(stripY0) * width,
                stripPixels * sizeof(float));
        eng.flushIfNeededLocked(fineBuf.buf);

        // Interleave Cr/Cb into vec2 for coalesced GPU memory reads
        auto* chromaDst = static_cast<float*>(chromaBuf.buf.mapped);
        const size_t haloPixels = static_cast<size_t>(width) * haloRows;
        const size_t haloOffset = static_cast<size_t>(haloY0) * width;
        const float* crSrc = chromaCr.data() + haloOffset;
        const float* cbSrc = chromaCb.data() + haloOffset;
        for (size_t i = 0; i < haloPixels; ++i) {
            chromaDst[i * 2 + 0] = crSrc[i];
            chromaDst[i * 2 + 1] = cbSrc[i];
        }
        eng.flushIfNeededLocked(chromaBuf.buf);

        if (vk.resetCommandBuffer(cmdWrap.cmd, 0) != VK_SUCCESS) {
            return false;
        }
        VkCommandBufferBeginInfo cbbi{};
        cbbi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        cbbi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        if (vk.beginCommandBuffer(cmdWrap.cmd, &cbbi) != VK_SUCCESS) {
            return false;
        }

        GpuToneStripPC pc{stripY0, stripRows, haloY0, haloRows};
        vk.cmdBindPipeline(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE, eng.stageToneMap().pipeline);
        vk.cmdBindDescriptorSets(cmdWrap.cmd, VK_PIPELINE_BIND_POINT_COMPUTE,
                eng.stageToneMap().pipelineLayout, 0, 1, &dset, 0, nullptr);
        vk.cmdPushConstants(cmdWrap.cmd, eng.stageToneMap().pipelineLayout,
                VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
        vk.cmdDispatch(cmdWrap.cmd, gx, divCeil(static_cast<uint32_t>(stripRows), 8u), 1u);

        emitComputeBarrier(vk, cmdWrap.cmd,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);

        if (vk.endCommandBuffer(cmdWrap.cmd) != VK_SUCCESS) {
            return false;
        }
        if (!eng.submitAndWaitLocked(cmdWrap.cmd, fenceWrap.fence)) {
            return false;
        }

        eng.invalidateIfNeededLocked(outBuf.buf);
        std::memcpy(outArgb8888.data() + static_cast<size_t>(stripY0) * width,
                outBuf.buf.mapped,
                stripPixels * sizeof(uint32_t));
    }

    return true;
}

} // namespace ultraraw

#else // Non-Android host builds or Vulkan disabled: clean CPU fallback stubs

namespace ultraraw {

const char* getVulkanGpuDeviceName() {
    return "CPU";
}

bool tryGpuMergeMultiFrameSuperResRgb(
        const std::vector<std::vector<uint16_t>>& /*frames*/,
        int /*refIndex*/,
        const std::vector<float>& /*refRgb*/,
        const std::vector<GpuAltFrameDesc>& /*altFrames*/,
        bool /*hasHighlightFrames*/,
        const std::vector<MotionField>& /*motionFields*/,
        const UltraRawMetadata& /*meta*/,
        const PipelineConfig& /*cfg*/,
        const float /*invRange*/[4],
        const float /*wb*/[4],
        const float /*lanczosK*/[8],
        std::vector<float>& /*outRgbLinear*/) {
    return false;
}

bool tryGpuRestoreOpticalEdgeAcuity(
        const std::vector<float>& /*origY*/,
        int /*width*/,
        int /*height*/,
        const UltraRawMetadata& /*meta*/,
        const PipelineConfig& /*cfg*/,
        std::vector<float>& /*outScaleY*/) {
    return false;
}

bool tryGpuShadowCoarseDenoise(
        const std::vector<float>& /*Lh*/,
        const std::vector<float>& /*Crh*/,
        const std::vector<float>& /*Cbh*/,
        int /*wh*/,
        int /*hh*/,
        float /*inv2SigL2*/,
        float /*inv2SigC2*/,
        std::vector<float>& /*Lh2*/,
        std::vector<float>& /*Crh2*/,
        std::vector<float>& /*Cbh2*/) {
    return false;
}

bool tryGpuShadowLumaDenoise(
        std::vector<float>& /*srgbLin*/,
        std::vector<float>& /*logLuma*/,
        int /*width*/,
        int /*height*/,
        float /*sigmaLog*/,
        float /*maxBlend*/) {
    return false;
}

bool tryGpuApplyToneMapAndColorScience(
        const std::vector<float>& /*srgbLin*/,
        const std::vector<float>& /*logLuma*/,
        const std::vector<float>& /*fineBlur*/,
        const std::vector<float>& /*l2*/, int /*w2*/, int /*h2*/,
        const std::vector<float>& /*l3*/, int /*w3*/, int /*h3*/,
        const std::vector<float>& /*l4*/, int /*w4*/, int /*h4*/,
        const std::vector<float>& /*l5*/, int /*w5*/, int /*h5*/,
        const std::vector<float>& /*chromaCr*/,
        const std::vector<float>& /*chromaCb*/,
        int /*width*/,
        int /*height*/,
        int /*colorProfile*/,
        bool /*useNightChroma*/,
        float /*ft*/,
        float /*lc*/,
        float /*gd*/,
        float /*cd*/,
        float /*comp*/,
        float /*highlightWhitePoint*/,
        float /*effectiveShadowLiftEv*/,
        float /*chromaCeiling*/,
        float /*chromaMaxBlend*/,
        const std::vector<float>& /*regionLumHalf*/,
        int /*wReg*/,
        int /*hReg*/,
        float /*extraShadowEv*/,
        std::vector<uint32_t>& /*outArgb8888*/) {
    return false;
}

} // namespace ultraraw

#endif // defined(__ANDROID__) && defined(ULTRA_RAW_ENABLE_VULKAN)
