/*
 * Copyright (C) 2016 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#include "VulkanManager.h"

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <android/sync.h>
#include <com_android_graphics_hwui_flags.h>
#include <gui/TraceUtils.h>
#include <include/android/vk/AndroidVulkanMemoryAllocator.h>
#include <include/gpu/ganesh/GrBackendSemaphore.h>
#include <include/gpu/ganesh/GrBackendSurface.h>
#include <include/gpu/ganesh/GrDirectContext.h>
#include <include/gpu/ganesh/GrTypes.h>
#include <include/gpu/ganesh/SkSurfaceGanesh.h>
#include <include/gpu/ganesh/vk/GrVkBackendSemaphore.h>
#include <include/gpu/ganesh/vk/GrVkBackendSurface.h>
#include <include/gpu/ganesh/vk/GrVkDirectContext.h>
#include <include/gpu/ganesh/vk/GrVkTypes.h>
#include <include/gpu/MutableTextureState.h>
#include <include/gpu/graphite/BackendSemaphore.h>
#include <include/gpu/graphite/Context.h>
#include <include/gpu/graphite/Recorder.h>
#include <include/gpu/graphite/Recording.h>
#include <include/gpu/graphite/vk/VulkanGraphiteContext.h>
#include <include/gpu/graphite/vk/VulkanGraphiteTypes.h>
#include <include/gpu/vk/VulkanBackendContext.h>
#include <include/gpu/vk/VulkanMemoryAllocator.h>
#include <include/gpu/vk/VulkanMutableTextureState.h>
#include <ui/FatVector.h>

#include <sstream>

#include "Properties.h"
#include "RenderThread.h"
#include "utils/TimeUtils.h"
#include "hwui_vk_sem_pool.h"
#include "renderstate/RenderState.h"

namespace hwui_flags = com::android::graphics::hwui::flags;

namespace android {
namespace uirenderer {
namespace renderthread {

// Not all of these are strictly required, but are all enabled if present. Only
// extensions that hwui itself wants to use are added. The ones implicitly used by Skia
// are added by Skia itself via VulkanPreferredFeatures.
static std::array<std::string_view, 26> sEnableExtensions{
        VK_KHR_EXTERNAL_MEMORY_CAPABILITIES_EXTENSION_NAME,
        VK_KHR_EXTERNAL_MEMORY_EXTENSION_NAME,
        VK_KHR_SURFACE_EXTENSION_NAME,
        VK_KHR_SWAPCHAIN_EXTENSION_NAME,
        VK_KHR_IMAGE_FORMAT_LIST_EXTENSION_NAME,
        VK_EXT_IMAGE_DRM_FORMAT_MODIFIER_EXTENSION_NAME,
        VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME,
        VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME,
        VK_KHR_EXTERNAL_SEMAPHORE_FD_EXTENSION_NAME,
        VK_KHR_ANDROID_SURFACE_EXTENSION_NAME,
        VK_EXT_GLOBAL_PRIORITY_EXTENSION_NAME,
        VK_EXT_GLOBAL_PRIORITY_QUERY_EXTENSION_NAME,
        VK_KHR_GLOBAL_PRIORITY_EXTENSION_NAME,
        VK_EXT_DEVICE_FAULT_EXTENSION_NAME,
        VK_EXT_FRAME_BOUNDARY_EXTENSION_NAME,
        VK_ANDROID_FRAME_BOUNDARY_EXTENSION_NAME,
};

static bool shouldEnableExtension(const std::string_view& extension) {
    for (const auto& it : sEnableExtensions) {
        if (it == extension) {
            return true;
        }
    }
    return false;
}

#define GET_PROC(F) m##F = (PFN_vk##F)vkGetInstanceProcAddr(VK_NULL_HANDLE, "vk" #F)
#define GET_INST_PROC(F) m##F = (PFN_vk##F)vkGetInstanceProcAddr(mInstance, "vk" #F)
#define GET_DEV_PROC(F) m##F = (PFN_vk##F)vkGetDeviceProcAddr(mDevice, "vk" #F)

// cache a weakptr to the context to enable a second thread to share the same vulkan state
static wp<VulkanManager> sWeakInstance = nullptr;
static std::mutex sLock;
static std::string sVkInitFailedReason = "";

const std::string& VulkanManager::getInitFailedReason() {
    return sVkInitFailedReason;
}

sp<VulkanManager> VulkanManager::getInstance() {
    std::lock_guard _lock{sLock};
    sp<VulkanManager> vulkanManager = sWeakInstance.promote();
    if (!vulkanManager.get()) {
        vulkanManager = new VulkanManager();
        sWeakInstance = vulkanManager;
    }

    return vulkanManager;
}

sp<VulkanManager> VulkanManager::peekInstance() {
    std::lock_guard _lock{sLock};
    return sWeakInstance.promote();
}

void VulkanManager::destroySemaphoreTrampoline(void* userData, uint64_t handle) {
    auto* self = static_cast<VulkanManager*>(userData);
    if (self && self->mDevice != VK_NULL_HANDLE && self->mDestroySemaphore && handle != 0) {
        self->mDestroySemaphore(self->mDevice, reinterpret_cast<VkSemaphore>(handle), nullptr);
    }
}

VulkanManager::~VulkanManager() {
    if (mUploadDevice != VK_NULL_HANDLE && mUploadDevice != mDevice) {
        mDestroyDevice(mUploadDevice, nullptr);
        mUploadDevice = VK_NULL_HANDLE;
    }
    if (mDevice != VK_NULL_HANDLE) {
        if (mGraphicsQueue != VK_NULL_HANDLE && mQueueWaitIdle) {
            mQueueWaitIdle(mGraphicsQueue);
        }
        mDeviceWaitIdle(mDevice);

        std::vector<DeferredSurfaceCleanup> pending;
        {
            std::lock_guard<std::mutex> lock(mDeferredCleanupsLock);
            pending.swap(mDeferredCleanups);
        }
        for (auto& item : pending) {
            if (item.fence != VK_NULL_HANDLE && mDestroyFence) {
                mDestroyFence(mDevice, item.fence, nullptr);
            }
        }
        pending.clear();

        if (mSignalSemaphorePool != nullptr) {
            hwui_vk_rs_sem_pool_destroy(mSignalSemaphorePool, destroySemaphoreTrampoline, this);
            mSignalSemaphorePool = nullptr;
        }

        mDestroyDevice(mDevice, nullptr);
    } else if (mSignalSemaphorePool != nullptr) {
        hwui_vk_rs_sem_pool_destroy(mSignalSemaphorePool, destroySemaphoreTrampoline, this);
        mSignalSemaphorePool = nullptr;
    }

    if (mInstance != VK_NULL_HANDLE) {
        mDestroyInstance(mInstance, nullptr);
    }

    mGraphicsQueue = VK_NULL_HANDLE;
    mAHBUploadQueue = VK_NULL_HANDLE;
    mDevice = VK_NULL_HANDLE;
    mPhysicalDevice = VK_NULL_HANDLE;
    mInstance = VK_NULL_HANDLE;
    mInstanceExtensionsOwner.clear();
    mInstanceExtensions.clear();
    mDeviceExtensionsOwner.clear();
    mDeviceExtensions.clear();
    mPhysicalDeviceFeatures2 = {};
    mDeviceFaultFeatures = {};
    mGlobalPriorityQueryFeatures = {};
}

bool VulkanManager::setupDevice() {
    VkResult err;

    constexpr VkApplicationInfo app_info = {
            VK_STRUCTURE_TYPE_APPLICATION_INFO,  // sType
            nullptr,                             // pNext
            "android framework",                 // pApplicationName
            0,                                   // applicationVersion
            "android framework",                 // pEngineName
            0,                                   // engineVerison
            mAPIVersion,                         // apiVersion
    };

    {
        GET_PROC(EnumerateInstanceExtensionProperties);

        uint32_t extensionCount = 0;
        err = mEnumerateInstanceExtensionProperties(nullptr, &extensionCount, nullptr);
        if (VK_SUCCESS != err) {
            sVkInitFailedReason = "Failed to enumerate instance extensions (count)";
            return false;
        }
        mInstanceExtensionsOwner.resize(extensionCount);
        err = mEnumerateInstanceExtensionProperties(nullptr, &extensionCount,
                                                    mInstanceExtensionsOwner.data());
        if (VK_SUCCESS != err) {
            sVkInitFailedReason = "Failed to enumerate instance extensions (data)";
            return false;
        }
        bool hasKHRSurfaceExtension = false;
        bool hasKHRAndroidSurfaceExtension = false;
        for (const VkExtensionProperties& extension : mInstanceExtensionsOwner) {
            if (!shouldEnableExtension(extension.extensionName)) {
                ALOGV("Not enabling instance extension %s", extension.extensionName);
                continue;
            }
            ALOGV("Enabling instance extension %s", extension.extensionName);
            mInstanceExtensions.push_back(extension.extensionName);
            if (!strcmp(extension.extensionName, VK_KHR_SURFACE_EXTENSION_NAME)) {
                hasKHRSurfaceExtension = true;
            }
            if (!strcmp(extension.extensionName, VK_KHR_ANDROID_SURFACE_EXTENSION_NAME)) {
                hasKHRAndroidSurfaceExtension = true;
            }
        }
        if (!hasKHRSurfaceExtension || !hasKHRAndroidSurfaceExtension) {
            sVkInitFailedReason = "Missing required surface extensions";
            return false;
        }
    }

    // Let Skia enable instance extensions.
    mVulkanFeatures.init(mAPIVersion);
    mVulkanFeatures.addToInstanceExtensions(mInstanceExtensionsOwner.data(),
                                            mInstanceExtensionsOwner.size(),
                                            mInstanceExtensions);

    const VkInstanceCreateInfo instance_create = {
            VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,  // sType
            nullptr,                                 // pNext
            0,                                       // flags
            &app_info,                               // pApplicationInfo
            0,                                       // enabledLayerNameCount
            nullptr,                                 // ppEnabledLayerNames
            (uint32_t)mInstanceExtensions.size(),    // enabledExtensionNameCount
            mInstanceExtensions.data(),              // ppEnabledExtensionNames
    };

    GET_PROC(CreateInstance);
    err = mCreateInstance(&instance_create, nullptr, &mInstance);
    if (err < 0) {
        sVkInitFailedReason = "Failed to create Vulkan instance";
        return false;
    }

    GET_INST_PROC(CreateDevice);
    GET_INST_PROC(DestroyDevice);
    GET_INST_PROC(DestroyInstance);
    GET_INST_PROC(EnumerateDeviceExtensionProperties);
    GET_INST_PROC(EnumeratePhysicalDevices);
    GET_INST_PROC(GetPhysicalDeviceFeatures2);
    GET_INST_PROC(GetPhysicalDeviceImageFormatProperties2);
    GET_INST_PROC(GetPhysicalDeviceProperties);
    GET_INST_PROC(GetPhysicalDeviceQueueFamilyProperties2);
    GET_INST_PROC(GetDeviceQueue);

    auto vk_init_failed = [&](const std::string& reason) -> bool {
        sVkInitFailedReason = reason;
        ALOGW("Vulkan initialization failed: %s", reason.c_str());
        if (mUploadDevice != VK_NULL_HANDLE && mUploadDevice != mDevice) {
            mDestroyDevice(mUploadDevice, nullptr);
            mUploadDevice = VK_NULL_HANDLE;
        }
        if (mDevice != VK_NULL_HANDLE) {
            mDestroyDevice(mDevice, nullptr);
            mDevice = VK_NULL_HANDLE;
        }
        if (mInstance != VK_NULL_HANDLE) {
            mDestroyInstance(mInstance, nullptr);
            mInstance = VK_NULL_HANDLE;
        }
        return false;
    };

    uint32_t gpuCount;
    if (mEnumeratePhysicalDevices(mInstance, &gpuCount, nullptr) || !gpuCount) {
        return vk_init_failed("Failed to enumerate physical devices (count)");
    }
    // Just returning the first physical device instead of getting the whole array. Since there
    // should only be one device on android.
    gpuCount = 1;
    err = mEnumeratePhysicalDevices(mInstance, &gpuCount, &mPhysicalDevice);
    // VK_INCOMPLETE is returned when the count we provide is less than the total device count.
    if (err && VK_INCOMPLETE != err) {
        return vk_init_failed("Failed to enumerate physical devices (data)");
    }

    VkPhysicalDeviceProperties physDeviceProperties;
    mGetPhysicalDeviceProperties(mPhysicalDevice, &physDeviceProperties);
    if (physDeviceProperties.apiVersion < VK_MAKE_VERSION(1, 1, 0)) {
        return vk_init_failed("Physical device Vulkan version < 1.1");
    }
    mDriverVersion = physDeviceProperties.driverVersion;

    // query to get the initial queue props size
    uint32_t queueCount = 0;
    mGetPhysicalDeviceQueueFamilyProperties2(mPhysicalDevice, &queueCount, nullptr);
    if (!queueCount) {
        return vk_init_failed("Physical device has 0 queue families");
    }

    // now get the actual queue props
    std::unique_ptr<VkQueueFamilyProperties2[]>
            queueProps(new VkQueueFamilyProperties2[queueCount]);
    // query the global priority, this ignored if VK_EXT_global_priority isn't supported
    std::vector<VkQueueFamilyGlobalPriorityPropertiesEXT> queuePriorityProps(queueCount);
    for (uint32_t i = 0; i < queueCount; i++) {
        queuePriorityProps[i].sType = VK_STRUCTURE_TYPE_QUEUE_FAMILY_GLOBAL_PRIORITY_PROPERTIES_EXT;
        queuePriorityProps[i].pNext = nullptr;
        queueProps[i].sType = VK_STRUCTURE_TYPE_QUEUE_FAMILY_PROPERTIES_2;
        queueProps[i].pNext = &queuePriorityProps[i];
    }
    mGetPhysicalDeviceQueueFamilyProperties2(mPhysicalDevice, &queueCount, queueProps.get());

    constexpr auto kRequestedQueueCount = 2;

    // iterate to find the graphics queue
    mGraphicsQueueIndex = queueCount;
    uint32_t availableQueueCount = 0;
    for (uint32_t i = 0; i < queueCount; i++) {
        if (queueProps[i].queueFamilyProperties.queueFlags & VK_QUEUE_GRAPHICS_BIT) {
            mGraphicsQueueIndex = i;
            availableQueueCount = queueProps[i].queueFamilyProperties.queueCount;
            break;
        }
    }
    if (mGraphicsQueueIndex == queueCount || availableQueueCount == 0) {
        return vk_init_failed("Failed to find graphics queue family");
    }

    uint32_t queuesToRequest = kRequestedQueueCount;
    if (hwui_flags::vulkan_default_and_fallback()) {
        queuesToRequest = std::min((uint32_t)kRequestedQueueCount, availableQueueCount);
    } else {
        if (availableQueueCount < kRequestedQueueCount) {
            return vk_init_failed("Physical device does not support 2 queues (fallback disabled)");
        }
    }

    mPhysicalDeviceFeatures2 = {};
    mPhysicalDeviceFeatures2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
    void** tailPNext = &mPhysicalDeviceFeatures2.pNext;

    {
        uint32_t extensionCount = 0;
        err = mEnumerateDeviceExtensionProperties(mPhysicalDevice, nullptr, &extensionCount,
                                                  nullptr);
        if (VK_SUCCESS != err) {
            return vk_init_failed("Failed to enumerate device extensions (count)");
        }
        mDeviceExtensionsOwner.resize(extensionCount);
        err = mEnumerateDeviceExtensionProperties(mPhysicalDevice, nullptr, &extensionCount,
                                                  mDeviceExtensionsOwner.data());
        if (VK_SUCCESS != err) {
            return vk_init_failed("Failed to enumerate device extensions (data)");
        }
        bool hasKHRSwapchainExtension = false;
        bool hasGlobalPriority = mAPIVersion >= VK_API_VERSION_1_4;
        for (const VkExtensionProperties& extension : mDeviceExtensionsOwner) {
            if (!shouldEnableExtension(extension.extensionName)) {
                ALOGV("Not enabling device extension %s", extension.extensionName);
                continue;
            }
            ALOGV("Enabling device extension %s", extension.extensionName);
            mDeviceExtensions.push_back(extension.extensionName);
            if (!strcmp(extension.extensionName, VK_KHR_SWAPCHAIN_EXTENSION_NAME)) {
                hasKHRSwapchainExtension = true;
            }
            else if (!strcmp(extension.extensionName, VK_EXT_DEVICE_FAULT_EXTENSION_NAME)) {
                mDeviceFaultFeatures = {};
                mDeviceFaultFeatures.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FAULT_FEATURES_EXT;
                *tailPNext = &mDeviceFaultFeatures;
                tailPNext = &mDeviceFaultFeatures.pNext;
            }
            else if (!strcmp(extension.extensionName, VK_KHR_GLOBAL_PRIORITY_EXTENSION_NAME) ||
                     !strcmp(extension.extensionName,
                             VK_EXT_GLOBAL_PRIORITY_QUERY_EXTENSION_NAME)) {
                hasGlobalPriority = true;
            }
        }
        if (!hasKHRSwapchainExtension) {
            return vk_init_failed("Missing required swapchain extension");
        }

        if (hasGlobalPriority) {
            mGlobalPriorityQueryFeatures = {};
            mGlobalPriorityQueryFeatures.sType =
                    VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_GLOBAL_PRIORITY_QUERY_FEATURES_EXT;
            *tailPNext = &mGlobalPriorityQueryFeatures;
            tailPNext = &mGlobalPriorityQueryFeatures.pNext;
        }
    }

    // Let Skia add features to be queried.
    mVulkanFeatures.addFeaturesToQuery(mDeviceExtensionsOwner.data(),
                                       mDeviceExtensionsOwner.size(), mPhysicalDeviceFeatures2);

    // Query to get the physical device features
    mGetPhysicalDeviceFeatures2(mPhysicalDevice, &mPhysicalDeviceFeatures2);
    // Robust buffer access can reduce performance on some platforms. It is not needed by
    // HWUI.
    mPhysicalDeviceFeatures2.features.robustBufferAccess = VK_FALSE;

    // Let Skia enable extensions and features.
    mVulkanFeatures.addFeaturesToEnable(mDeviceExtensions, mPhysicalDeviceFeatures2);

    auto getProc = [](const char* proc_name, VkInstance instance, VkDevice device) {
        if (device != VK_NULL_HANDLE) {
            return vkGetDeviceProcAddr(device, proc_name);
        }
        return vkGetInstanceProcAddr(instance, proc_name);
    };

    mExtensions.init(getProc, mInstance, mPhysicalDevice, mInstanceExtensions.size(),
                      mInstanceExtensions.data(), mDeviceExtensions.size(),
                      mDeviceExtensions.data());

    if (!mExtensions.hasExtension(VK_KHR_EXTERNAL_SEMAPHORE_FD_EXTENSION_NAME, 1)) {
        return vk_init_failed("Missing required external semaphore extension");
    }

    float queuePriorities[kRequestedQueueCount] = {0.0};

    void* queueNextPtr = nullptr;

    VkDeviceQueueGlobalPriorityCreateInfoEXT queuePriorityCreateInfo;

    if (Properties::contextPriority != 0 &&
        (mExtensions.hasExtension(VK_EXT_GLOBAL_PRIORITY_EXTENSION_NAME, 2) ||
         mExtensions.hasExtension(VK_KHR_GLOBAL_PRIORITY_EXTENSION_NAME, 1))) {
        VkQueueGlobalPriorityEXT globalPriority;
        switch (Properties::contextPriority) {
            case EGL_CONTEXT_PRIORITY_LOW_IMG:
                globalPriority = VK_QUEUE_GLOBAL_PRIORITY_LOW_EXT;
                break;
            case EGL_CONTEXT_PRIORITY_MEDIUM_IMG:
                globalPriority = VK_QUEUE_GLOBAL_PRIORITY_MEDIUM_EXT;
                break;
            case EGL_CONTEXT_PRIORITY_HIGH_IMG:
                globalPriority = VK_QUEUE_GLOBAL_PRIORITY_HIGH_EXT;
                break;
            default:
                LOG_ALWAYS_FATAL("Unsupported context priority");
        }

        // check if the requested priority is reported by the query
        bool attachGlobalPriority = false;
        if (mGlobalPriorityQueryFeatures.globalPriorityQuery) {
            for (uint32_t i = 0; i < queuePriorityProps[mGraphicsQueueIndex].priorityCount; i++) {
                if (queuePriorityProps[mGraphicsQueueIndex].priorities[i] == globalPriority) {
                    attachGlobalPriority = true;
                    break;
                }
            }
        } else {
            // Querying is not supported so attempt queue creation with requested priority anyways
            // If the priority turns out not to be supported, the driver *may* fail with
            // VK_ERROR_NOT_PERMITTED_KHR
            attachGlobalPriority = true;
        }

        if (attachGlobalPriority) {
            memset(&queuePriorityCreateInfo, 0, sizeof(VkDeviceQueueGlobalPriorityCreateInfoEXT));
            queuePriorityCreateInfo.sType =
                    VK_STRUCTURE_TYPE_DEVICE_QUEUE_GLOBAL_PRIORITY_CREATE_INFO_EXT;
            queuePriorityCreateInfo.pNext = nullptr;
            queuePriorityCreateInfo.globalPriority = globalPriority;
            queueNextPtr = &queuePriorityCreateInfo;
        } else {
            // If globalPriorityQuery is enabled, attempting queue creation with an unsupported
            // priority will return VK_ERROR_INITIALIZATION_FAILED.
            //
            // SysUI and Launcher will request HIGH when SF has RT but it is a known issue that
            // upstream drm drivers currently lack a way to grant them the granular privileges
            // they need for HIGH (but not RT) so they will fail queue creation.
            // For now, drop the unsupported global priority request so that queue creation
            // succeeds.
            //
            // Once that is fixed, this should probably be a fatal error indicating an improper
            // request or an app needs to get the correct privileges.
            ALOGW("Requested context priority is not supported by the queue");
        }
    }

    VkDeviceQueueCreateInfo queueInfo = {
            VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,  // sType
            queueNextPtr,                                // pNext
            0,                                           // VkDeviceQueueCreateFlags
            mGraphicsQueueIndex,                         // queueFamilyIndex
            queuesToRequest,                             // queueCount
            queuePriorities,                             // pQueuePriorities
    };

    const VkDeviceCreateInfo deviceInfo = {
            VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,  // sType
            &mPhysicalDeviceFeatures2,             // pNext
            0,                                     // VkDeviceCreateFlags
            1,                                     // queueCreateInfoCount
            &queueInfo,                            // pQueueCreateInfos
            0,                                     // layerCount
            nullptr,                               // ppEnabledLayerNames
            (uint32_t)mDeviceExtensions.size(),    // extensionCount
            mDeviceExtensions.data(),              // ppEnabledExtensionNames
            nullptr,                               // ppEnabledFeatures
    };

    err = mCreateDevice(mPhysicalDevice, &deviceInfo, nullptr, &mDevice);
    if (err == VK_ERROR_NOT_PERMITTED_KHR && queueNextPtr != nullptr) {
        ALOGW("vkCreateDevice failed with VK_ERROR_NOT_PERMITTED_KHR for requested global "
              "priority; retrying without global priority");
        queueInfo.pNext = nullptr;
        err = mCreateDevice(mPhysicalDevice, &deviceInfo, nullptr, &mDevice);
    }
    if (err != VK_SUCCESS) {
        return vk_init_failed("Failed to create logical device");
    }

    if (hwui_flags::vulkan_default_and_fallback() && availableQueueCount < 2) {
        err = mCreateDevice(mPhysicalDevice, &deviceInfo, nullptr, &mUploadDevice);
        if (err != VK_SUCCESS) {
            return vk_init_failed("Failed to create upload logical device");
        }
        ALOGI("VulkanManager: created separate upload device");
    } else {
        mUploadDevice = mDevice;
    }

    GET_DEV_PROC(AllocateCommandBuffers);
    GET_DEV_PROC(BeginCommandBuffer);
    GET_DEV_PROC(CmdPipelineBarrier);
    GET_DEV_PROC(CreateCommandPool);
    GET_DEV_PROC(CreateFence);
    GET_DEV_PROC(CreateSemaphore);
    GET_DEV_PROC(DestroyCommandPool);
    GET_DEV_PROC(DestroyFence);
    GET_DEV_PROC(DestroySemaphore);
    GET_DEV_PROC(DeviceWaitIdle);
    GET_DEV_PROC(EndCommandBuffer);
    GET_DEV_PROC(FreeCommandBuffers);
    GET_DEV_PROC(GetSemaphoreFdKHR);
    GET_DEV_PROC(ImportSemaphoreFdKHR);
    GET_DEV_PROC(QueueSubmit);
    GET_DEV_PROC(QueueWaitIdle);
    GET_DEV_PROC(ResetCommandBuffer);
    GET_DEV_PROC(ResetFences);
    GET_DEV_PROC(WaitForFences);
    GET_DEV_PROC(GetFenceStatus);
    GET_DEV_PROC(FrameBoundaryANDROID);

    mSignalSemaphorePool = hwui_vk_rs_sem_pool_create(16);
    return true;
}

bool VulkanManager::initialize() {
    std::call_once(mInitFlag, [&] {
        GET_PROC(EnumerateInstanceVersion);
        if (!mEnumerateInstanceVersion) {
            sVkInitFailedReason = "Failed to load vkEnumerateInstanceVersion";
            ALOGW("%s", sVkInitFailedReason.c_str());
            return;
        }
        uint32_t instanceVersion;
        if (mEnumerateInstanceVersion(&instanceVersion) != VK_SUCCESS) {
            sVkInitFailedReason = "vkEnumerateInstanceVersion failed";
            ALOGW("%s", sVkInitFailedReason.c_str());
            return;
        }
        if (instanceVersion < VK_MAKE_VERSION(1, 1, 0)) {
            sVkInitFailedReason = "Vulkan 1.1 not supported by instance";
            ALOGW("%s", sVkInitFailedReason.c_str());
            return;
        }

        if (!this->setupDevice()) {
            return;
        }

        mGetDeviceQueue(mDevice, mGraphicsQueueIndex, 0, &mGraphicsQueue);
        if (hwui_flags::vulkan_default_and_fallback() && mUploadDevice != mDevice) {
            mGetDeviceQueue(mUploadDevice, mGraphicsQueueIndex, 0, &mAHBUploadQueue);
        } else {
            mGetDeviceQueue(mDevice, mGraphicsQueueIndex, 1, &mAHBUploadQueue);
        }

        if (Properties::enablePartialUpdates && Properties::useBufferAge) {
            mSwapBehavior = SwapBehavior::BufferAge;
        }

        mInitialized = true;
    });
    return mInitialized;
}

namespace {
void onVkDeviceFault(const std::string& contextLabel, const std::string& description,
                     const std::vector<VkDeviceFaultAddressInfoEXT>& addressInfos,
                     const std::vector<VkDeviceFaultVendorInfoEXT>& vendorInfos,
                     const std::vector<std::byte>& vendorBinaryData) {
    // The final crash string should contain as much differentiating info as possible, up to 1024
    // bytes. As this final message is constructed, the same information is also dumped to the logs
    // but in a more verbose format. Building the crash string is unsightly, so the clearer logging
    // statement is always placed first to give context.
    ALOGE("VK_ERROR_DEVICE_LOST (%s context): %s", contextLabel.c_str(), description.c_str());
    std::stringstream crashMsg;
    crashMsg << "VK_ERROR_DEVICE_LOST (" << contextLabel;

    if (!addressInfos.empty()) {
        ALOGE("%zu VkDeviceFaultAddressInfoEXT:", addressInfos.size());
        crashMsg << ", " << addressInfos.size() << " address info (";
        for (VkDeviceFaultAddressInfoEXT addressInfo : addressInfos) {
            ALOGE(" addressType:       %d", (int)addressInfo.addressType);
            ALOGE("  reportedAddress:  %" PRIu64, addressInfo.reportedAddress);
            ALOGE("  addressPrecision: %" PRIu64, addressInfo.addressPrecision);
            crashMsg << addressInfo.addressType << ":"
                     << addressInfo.reportedAddress << ":"
                     << addressInfo.addressPrecision << ", ";
        }
        crashMsg.seekp(-2, crashMsg.cur);  // Move back to overwrite trailing ", "
        crashMsg << ")";
    }

    if (!vendorInfos.empty()) {
        ALOGE("%zu VkDeviceFaultVendorInfoEXT:", vendorInfos.size());
        crashMsg << ", " << vendorInfos.size() << " vendor info (";
        for (VkDeviceFaultVendorInfoEXT vendorInfo : vendorInfos) {
            ALOGE(" description:      %s", vendorInfo.description);
            ALOGE("  vendorFaultCode: %" PRIu64, vendorInfo.vendorFaultCode);
            ALOGE("  vendorFaultData: %" PRIu64, vendorInfo.vendorFaultData);
            // Omit descriptions for individual vendor info structs in the crash string, as the
            // fault code and fault data fields should be enough for clustering, and the verbosity
            // isn't worth it. Additionally, vendors may just set the general description field of
            // the overall fault to the description of the first element in this list, and that
            // overall description will be placed at the end of the crash string.
            crashMsg << vendorInfo.vendorFaultCode << ":"
                     << vendorInfo.vendorFaultData << ", ";
        }
        crashMsg.seekp(-2, crashMsg.cur);  // Move back to overwrite trailing ", "
        crashMsg << ")";
    }

    if (!vendorBinaryData.empty()) {
        // TODO: b/322830575 - Log in base64, or dump directly to a file that gets put in bugreports
        ALOGE("%zu bytes of vendor-specific binary data (please notify Android's Core Graphics"
              " Stack team if you observe this message).",
              vendorBinaryData.size());
        crashMsg << ", " << vendorBinaryData.size() << " bytes binary";
    }

    crashMsg << "): " << description;
    LOG_ALWAYS_FATAL("%s", crashMsg.str().c_str());
}

void deviceLostProcRenderThread(void* callbackContext, const std::string& description,
                                const std::vector<VkDeviceFaultAddressInfoEXT>& addressInfos,
                                const std::vector<VkDeviceFaultVendorInfoEXT>& vendorInfos,
                                const std::vector<std::byte>& vendorBinaryData) {
    onVkDeviceFault("RenderThread", description, addressInfos, vendorInfos, vendorBinaryData);
}
void deviceLostProcUploadThread(void* callbackContext, const std::string& description,
                                const std::vector<VkDeviceFaultAddressInfoEXT>& addressInfos,
                                const std::vector<VkDeviceFaultVendorInfoEXT>& vendorInfos,
                                const std::vector<std::byte>& vendorBinaryData) {
    onVkDeviceFault("UploadThread", description, addressInfos, vendorInfos, vendorBinaryData);
}
}  // anonymous namespace

static void onGrContextReleased(void* context) {
    VulkanManager* manager = (VulkanManager*)context;
    manager->decStrong((void*)onGrContextReleased);
}

sk_sp<GrDirectContext> VulkanManager::createContext(GrContextOptions& options,
                                                    ContextType contextType) {
    auto getProc = [](const char* proc_name, VkInstance instance, VkDevice device) {
        if (device != VK_NULL_HANDLE) {
            return vkGetDeviceProcAddr(device, proc_name);
        }
        return vkGetInstanceProcAddr(instance, proc_name);
    };

    skgpu::VulkanBackendContext backendContext;
    backendContext.fInstance = mInstance;
    backendContext.fPhysicalDevice = mPhysicalDevice;
    backendContext.fDevice =
            (hwui_flags::vulkan_default_and_fallback() && contextType == ContextType::kUploadThread)
                    ? mUploadDevice
                    : mDevice;
    backendContext.fQueue =
            (contextType == ContextType::kRenderThread) ? mGraphicsQueue : mAHBUploadQueue;
    backendContext.fGraphicsQueueIndex = mGraphicsQueueIndex;
    backendContext.fMaxAPIVersion = mAPIVersion;
    backendContext.fVkExtensions = &mExtensions;
    backendContext.fDeviceFeatures2 = &mPhysicalDeviceFeatures2;
    backendContext.fGetProc = std::move(getProc);
    backendContext.fDeviceLostContext = nullptr;
    backendContext.fDeviceLostProc = (contextType == ContextType::kRenderThread)
                                             ? deviceLostProcRenderThread
                                             : deviceLostProcUploadThread;
    SkiaVMA::Options opts{.fThreadSafe = false};
    backendContext.fMemoryAllocator = SkiaVMA::Make(backendContext, opts);

    LOG_ALWAYS_FATAL_IF(options.fContextDeleteProc != nullptr, "Conflicting fContextDeleteProcs!");
    this->incStrong((void*)onGrContextReleased);
    options.fContextDeleteContext = this;
    options.fContextDeleteProc = onGrContextReleased;

    return GrDirectContexts::MakeVulkan(backendContext, options);
}

std::unique_ptr<skgpu::graphite::Context> VulkanManager::createGraphiteContext(
        const skgpu::graphite::ContextOptions& options, ContextType contextType) {
    auto getProc = [](const char* proc_name, VkInstance instance, VkDevice device) {
        if (device != VK_NULL_HANDLE) {
            return vkGetDeviceProcAddr(device, proc_name);
        }
        return vkGetInstanceProcAddr(instance, proc_name);
    };

    skgpu::VulkanBackendContext backendContext;
    backendContext.fInstance = mInstance;
    backendContext.fPhysicalDevice = mPhysicalDevice;
    backendContext.fDevice =
            (hwui_flags::vulkan_default_and_fallback() && contextType == ContextType::kUploadThread)
                    ? mUploadDevice
                    : mDevice;
    backendContext.fQueue =
            (contextType == ContextType::kRenderThread) ? mGraphicsQueue : mAHBUploadQueue;
    backendContext.fGraphicsQueueIndex = mGraphicsQueueIndex;
    backendContext.fMaxAPIVersion = mAPIVersion;
    backendContext.fVkExtensions = &mExtensions;
    backendContext.fDeviceFeatures2 = &mPhysicalDeviceFeatures2;
    backendContext.fGetProc = std::move(getProc);
    backendContext.fDeviceLostContext = nullptr;
    backendContext.fDeviceLostProc = (contextType == ContextType::kRenderThread)
                                             ? deviceLostProcRenderThread
                                             : deviceLostProcUploadThread;
    // Thread-safe VMA is mandatory for Graphite background PrecompileContext & worker Recorders.
    SkiaVMA::Options opts{.fThreadSafe = true};
    backendContext.fMemoryAllocator = SkiaVMA::Make(backendContext, opts);

    return skgpu::graphite::ContextFactory::MakeVulkan(backendContext, options);
}

void VulkanManager::destroyImportedSemaphore(VkSemaphore sem) {
    if (mDevice != VK_NULL_HANDLE && mDestroySemaphore && sem != VK_NULL_HANDLE) {
        mDestroySemaphore(mDevice, sem, nullptr);
    }
}

bool VulkanManager::postToRenderThread(std::function<void()> task) {
    if (!RenderThread::hasInstance()) {
        return false;
    }
    RenderThread::getInstance().queue().post(std::move(task));
    return true;
}

VkFunctorInitParams VulkanManager::getVkFunctorInitParams() const {
    return VkFunctorInitParams{
            .instance = mInstance,
            .physical_device = mPhysicalDevice,
            .device = mDevice,
            .queue = mGraphicsQueue,
            .graphics_queue_index = mGraphicsQueueIndex,
            .api_version = mAPIVersion,
            .enabled_instance_extension_names = mInstanceExtensions.data(),
            .enabled_instance_extension_names_length =
                    static_cast<uint32_t>(mInstanceExtensions.size()),
            .enabled_device_extension_names = mDeviceExtensions.data(),
            .enabled_device_extension_names_length =
                    static_cast<uint32_t>(mDeviceExtensions.size()),
            .device_features_2 = &mPhysicalDeviceFeatures2,
    };
}

Frame VulkanManager::dequeueNextBuffer(VulkanSurface* surface) {
    reapDeferredCleanups();

    VulkanSurface::NativeBufferInfo* bufferInfo = surface->dequeueNativeBuffer();

    if (bufferInfo == nullptr) {
        ALOGE("VulkanSurface::dequeueNativeBuffer called with an invalid surface!");
        return Frame(-1, -1, 0);
    }

    LOG_ALWAYS_FATAL_IF(!bufferInfo->dequeued);

    if (bufferInfo->dequeue_fence != -1) {
        bool isSignalPending = hwui_vk_rs_sync_fd_is_pending(bufferInfo->dequeue_fence.get());
        if (isSignalPending) {
            int fence_clone = dup(bufferInfo->dequeue_fence);
            if (fence_clone == -1) {
                ALOGE("dup(fence) failed, stalling until signalled: %s (%d)", strerror(errno),
                      errno);
                sync_wait(bufferInfo->dequeue_fence, -1 /* forever */);
            } else {
                VkSemaphoreCreateInfo semaphoreInfo;
                semaphoreInfo.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
                semaphoreInfo.pNext = nullptr;
                semaphoreInfo.flags = 0;
                VkSemaphore semaphore;
                VkResult err = mCreateSemaphore(mDevice, &semaphoreInfo, nullptr, &semaphore);
                if (err != VK_SUCCESS) {
                    ALOGE("Failed to create import semaphore, err: %d", err);
                    close(fence_clone);
                    sync_wait(bufferInfo->dequeue_fence, -1 /* forever */);
                } else {
                    VkImportSemaphoreFdInfoKHR importInfo;
                    importInfo.sType = VK_STRUCTURE_TYPE_IMPORT_SEMAPHORE_FD_INFO_KHR;
                    importInfo.pNext = nullptr;
                    importInfo.semaphore = semaphore;
                    importInfo.flags = VK_SEMAPHORE_IMPORT_TEMPORARY_BIT;
                    importInfo.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;
                    importInfo.fd = fence_clone;

                    err = mImportSemaphoreFdKHR(mDevice, &importInfo);
                    if (err != VK_SUCCESS) {
                        ALOGE("Failed to import semaphore, err: %d", err);
                        mDestroySemaphore(mDevice, semaphore, nullptr);
                        close(fence_clone);
                        sync_wait(bufferInfo->dequeue_fence, -1 /* forever */);
                    } else {
                        GrBackendSemaphore beSemaphore = GrBackendSemaphores::MakeVk(semaphore);
                        // Skia will take ownership of the VkSemaphore and delete it once the wait
                        // has finished. The VkSemaphore also owns the imported fd, so it will
                        // close the fd when it is deleted.
                        bufferInfo->skSurface->wait(1, &beSemaphore);
                        // The following flush blocks the GPU immediately instead of waiting for
                        // other drawing ops. It seems dequeue_fence is not respected otherwise.
                        // TODO: remove the flush after finding why beSemaphore is not working.
                        skgpu::ganesh::FlushAndSubmit(bufferInfo->skSurface.get());
                    }
                }
            }
        }
    }

    int bufferAge = (mSwapBehavior == SwapBehavior::Discard) ? 0 : surface->getCurrentBuffersAge();
    return Frame(surface->logicalWidth(), surface->logicalHeight(), bufferAge);
}

class SharedSemaphoreInfo : public LightRefBase<SharedSemaphoreInfo> {
    PFN_vkDestroySemaphore mDestroyFunction;
    VkDevice mDevice;
    VkSemaphore mSemaphore;
    GrBackendSemaphore mGrBackendSemaphore;
    HwuiVkSemPool* mPool = nullptr;
    bool mCanRecycle = false;

    SharedSemaphoreInfo(PFN_vkDestroySemaphore destroyFunction, VkDevice device,
                        VkSemaphore semaphore, HwuiVkSemPool* pool)
            : mDestroyFunction(destroyFunction),
              mDevice(device),
              mSemaphore(semaphore),
              mPool(pool) {
        mGrBackendSemaphore = GrBackendSemaphores::MakeVk(mSemaphore);
    }

    ~SharedSemaphoreInfo() {
        if (mCanRecycle && mPool != nullptr &&
            hwui_vk_rs_sem_pool_push(mPool, reinterpret_cast<uint64_t>(mSemaphore))) {
            return;
        }
        mDestroyFunction(mDevice, mSemaphore, nullptr);
    }

    friend class LightRefBase<SharedSemaphoreInfo>;
    friend class sp<SharedSemaphoreInfo>;

public:
    VkSemaphore semaphore() const { return mSemaphore; }

    GrBackendSemaphore* grBackendSemaphore() { return &mGrBackendSemaphore; }

    void setCanRecycle(bool canRecycle) { mCanRecycle = canRecycle; }
};

static void destroy_semaphore(void* context) {
    SharedSemaphoreInfo* info = reinterpret_cast<SharedSemaphoreInfo*>(context);
    info->decStrong(0);
}

VkResult VulkanManager::acquireExportSemaphore(VkSemaphore* outSemaphore) {
    if (mSignalSemaphorePool != nullptr) {
        uint64_t pooled = hwui_vk_rs_sem_pool_pop(mSignalSemaphorePool);
        if (pooled != 0) {
            *outSemaphore = reinterpret_cast<VkSemaphore>(pooled);
            return VK_SUCCESS;
        }
    }

    VkExportSemaphoreCreateInfo exportInfo;
    exportInfo.sType = VK_STRUCTURE_TYPE_EXPORT_SEMAPHORE_CREATE_INFO;
    exportInfo.pNext = nullptr;
    exportInfo.handleTypes = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;

    VkSemaphoreCreateInfo semaphoreInfo;
    semaphoreInfo.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
    semaphoreInfo.pNext = &exportInfo;
    semaphoreInfo.flags = 0;
    return mCreateSemaphore(mDevice, &semaphoreInfo, nullptr, outSemaphore);
}

VulkanManager::VkDrawResult VulkanManager::finishFrame(SkSurface* surface) {
    ATRACE_NAME("Vulkan finish frame");

    reapDeferredCleanups();

    GrDirectContext* context = GrAsDirectContext(surface->recordingContext());
    if (!context) {
        ALOGE("Surface is not backed by gpu");
        return VkDrawResult{.submissionTime = -1, .presentFence = {}};
    }

    sp<SharedSemaphoreInfo> sharedSemaphore;
    GrFlushInfo flushInfo;

    {
        VkSemaphore semaphore = VK_NULL_HANDLE;
        VkResult err = acquireExportSemaphore(&semaphore);
        ALOGE_IF(VK_SUCCESS != err,
                 "VulkanManager::finishFrame(): Failed to create semaphore");

        if (err == VK_SUCCESS) {
            sharedSemaphore = sp<SharedSemaphoreInfo>::make(mDestroySemaphore, mDevice, semaphore,
                                                            mSignalSemaphorePool);
            flushInfo.fNumSemaphores = 1;
            flushInfo.fSignalSemaphores = sharedSemaphore->grBackendSemaphore();
            flushInfo.fFinishedProc = destroy_semaphore;
            sharedSemaphore->incStrong(0);
            flushInfo.fFinishedContext = sharedSemaphore.get();
        }
    }

    GrSemaphoresSubmitted submitted = context->flush(
            surface, SkSurfaces::BackendSurfaceAccess::kPresent, flushInfo);

    static uint64_t currentFrameID = 0;
    GrSubmitInfo submitInfo;
    if (!mFrameBoundaryANDROID) {
        submitInfo.fMarkBoundary = GrMarkFrameBoundary::kYes;
        submitInfo.fFrameID = currentFrameID++;
    }
    bool submitOk = context->submit(submitInfo);
    VkDrawResult drawResult{
            .submissionTime = systemTime(),
    };
    if (sharedSemaphore && submitOk && submitted == GrSemaphoresSubmitted::kYes) {
        if (mFrameBoundaryANDROID) {
            // retrieve VkImage used as render target
            VkImage image = VK_NULL_HANDLE;
            GrBackendRenderTarget backendRenderTarget = SkSurfaces::GetBackendRenderTarget(
                    surface, SkSurfaces::BackendHandleAccess::kFlushRead);
            if (backendRenderTarget.isValid()) {
                GrVkImageInfo info;
                if (GrBackendRenderTargets::GetVkImageInfo(backendRenderTarget, &info)) {
                    image = info.fImage;
                } else {
                    ALOGE("Frame boundary: backend is not vulkan");
                }
            } else {
                ALOGE("Frame boundary: invalid backend render target");
            }
            // frameBoundaryANDROID needs to know about mSwapSemaphore, but
            // it won't wait on it.
            mFrameBoundaryANDROID(mDevice, sharedSemaphore->semaphore(), image);
        }
        VkSemaphoreGetFdInfoKHR getFdInfo;
        getFdInfo.sType = VK_STRUCTURE_TYPE_SEMAPHORE_GET_FD_INFO_KHR;
        getFdInfo.pNext = nullptr;
        getFdInfo.semaphore = sharedSemaphore->semaphore();
        getFdInfo.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;

        int fenceFd = -1;
        VkResult err = mGetSemaphoreFdKHR(mDevice, &getFdInfo, &fenceFd);
        if (err == VK_SUCCESS) {
            drawResult.presentFence.reset(fenceFd);
            if (!mFrameBoundaryANDROID && fenceFd >= 0) {
                sharedSemaphore->setCanRecycle(true);
            }
        } else {
            ALOGE("VulkanManager::finishFrame(): Failed to get semaphore Fd");
            mQueueWaitIdle(mGraphicsQueue);
        }
    } else {
        ALOGE("VulkanManager::finishFrame(): Semaphore submission failed");
        mQueueWaitIdle(mGraphicsQueue);
    }

    return drawResult;
}

void VulkanManager::swapBuffers(VulkanSurface* surface, const SkRect& dirtyRect,
                                android::base::unique_fd&& presentFence) {
    if (CC_UNLIKELY(Properties::waitForGpuCompletion)) {
        ATRACE_NAME("Finishing GPU work");
        mDeviceWaitIdle(mDevice);
    }

    surface->presentCurrentBuffer(dirtyRect, presentFence.release());
}

void VulkanManager::drainDeferredCleanups() {
    std::vector<DeferredSurfaceCleanup> pending;
    {
        std::lock_guard<std::mutex> lock(mDeferredCleanupsLock);
        pending.swap(mDeferredCleanups);
    }
    if (pending.empty()) {
        return;
    }
    if (mGraphicsQueue != VK_NULL_HANDLE && mQueueWaitIdle) {
        mQueueWaitIdle(mGraphicsQueue);
    }
    for (auto& item : pending) {
        if (item.fence != VK_NULL_HANDLE && mDevice != VK_NULL_HANDLE && mDestroyFence) {
            mDestroyFence(mDevice, item.fence, nullptr);
        }
    }
    pending.clear();
}

void VulkanManager::reapDeferredCleanups() {
    std::vector<DeferredSurfaceCleanup> ready;
    {
        std::lock_guard<std::mutex> lock(mDeferredCleanupsLock);
        if (mDeferredCleanups.empty() || mDevice == VK_NULL_HANDLE || !mGetFenceStatus) {
            return;
        }
        auto it = mDeferredCleanups.begin();
        while (it != mDeferredCleanups.end()) {
            VkResult status = mGetFenceStatus(mDevice, it->fence);
            if (status == VK_SUCCESS || status == VK_ERROR_DEVICE_LOST) {
                ready.push_back(std::move(*it));
                it = mDeferredCleanups.erase(it);
            } else {
                ++it;
            }
        }
    }
    for (auto& item : ready) {
        if (item.fence != VK_NULL_HANDLE && mDestroyFence) {
            mDestroyFence(mDevice, item.fence, nullptr);
        }
    }
}

void VulkanManager::destroySurface(VulkanSurface* surface) {
    reapDeferredCleanups();

    if (!surface) {
        return;
    }

    std::vector<VulkanSurface::RetiredBuffer> retired;
    surface->detachForDeferredDestroy(retired);
    delete surface;

    if (retired.empty()) {
        return;
    }

    if (mDevice != VK_NULL_HANDLE && mGraphicsQueue != VK_NULL_HANDLE && mCreateFence &&
        mQueueSubmit && mGetFenceStatus && mDestroyFence) {
        VkFenceCreateInfo fenceInfo{};
        fenceInfo.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
        VkFence fence = VK_NULL_HANDLE;
        VkResult err = mCreateFence(mDevice, &fenceInfo, nullptr, &fence);
        if (err == VK_SUCCESS) {
            err = mQueueSubmit(mGraphicsQueue, 0, nullptr, fence);
            if (err == VK_SUCCESS) {
                {
                    std::lock_guard<std::mutex> lock(mDeferredCleanupsLock);
                    mDeferredCleanups.push_back(DeferredSurfaceCleanup{
                            .buffers = std::move(retired),
                            .fence = fence,
                    });
                }
                if (RenderThread::hasInstance()) {
                    wp<VulkanManager> weakSelf(this);
                    RenderThread::getInstance().queue().postDelayed(100_ms, [weakSelf]() {
                        if (sp<VulkanManager> self = weakSelf.promote()) {
                            self->reapDeferredCleanups();
                        }
                    });
                }
                return;
            }
            ALOGW("VulkanManager::destroySurface: zero-batch vkQueueSubmit failed (%d); "
                  "falling back to vkQueueWaitIdle",
                  err);
            mDestroyFence(mDevice, fence, nullptr);
        } else {
            ALOGW("VulkanManager::destroySurface: vkCreateFence failed (%d); "
                  "falling back to vkQueueWaitIdle",
                  err);
        }
    }

    // Fallback: make sure all submitted commands have finished before releasing retired buffers.
    if (VK_NULL_HANDLE != mGraphicsQueue) {
        mQueueWaitIdle(mGraphicsQueue);
    }
}

VulkanSurface* VulkanManager::createSurface(ANativeWindow* window,
                                            ColorMode colorMode,
                                            sk_sp<SkColorSpace> surfaceColorSpace,
                                            SkColorType surfaceColorType,
                                            GrDirectContext* grContext,
                                            uint32_t extraBuffers) {
    LOG_ALWAYS_FATAL_IF(!hasVkContext(), "Not initialized");
    reapDeferredCleanups();
    if (!window) {
        return nullptr;
    }

    return VulkanSurface::Create(window, colorMode, surfaceColorType, surfaceColorSpace, grContext,
                                 *this, extraBuffers);
}

VulkanSurface* VulkanManager::createGraphiteSurface(
        ANativeWindow* window, ColorMode colorMode, sk_sp<SkColorSpace> surfaceColorSpace,
        SkColorType surfaceColorType, skgpu::graphite::Context* graphiteContext,
        skgpu::graphite::Recorder* graphiteRecorder,
        std::shared_ptr<std::atomic<bool>> graphiteContextAlive, uint32_t extraBuffers) {
    LOG_ALWAYS_FATAL_IF(!hasVkContext(), "Not initialized");
    reapDeferredCleanups();
    if (!window) {
        return nullptr;
    }

    return VulkanSurface::CreateGraphite(window, colorMode, surfaceColorType, surfaceColorSpace,
                                         graphiteContext, graphiteRecorder,
                                         std::move(graphiteContextAlive), *this, extraBuffers);
}

Frame VulkanManager::dequeueNextGraphiteBuffer(
        VulkanSurface* surface,
        std::vector<skgpu::graphite::BackendSemaphore>* outWaitSemaphores) {
    reapDeferredCleanups();

    VulkanSurface::NativeBufferInfo* bufferInfo = surface->dequeueNativeBuffer();
    if (bufferInfo == nullptr) {
        ALOGE("VulkanSurface::dequeueNativeBuffer called with an invalid surface!");
        return Frame(-1, -1, 0);
    }
    LOG_ALWAYS_FATAL_IF(!bufferInfo->dequeued);

    if (bufferInfo->dequeue_fence != -1 &&
        hwui_vk_rs_sync_fd_is_pending(bufferInfo->dequeue_fence.get())) {
        if (fenceWaitGraphite(bufferInfo->dequeue_fence.get(), outWaitSemaphores) != OK) {
            sync_wait(bufferInfo->dequeue_fence, -1 /* forever */);
        }
    }

    int bufferAge = (mSwapBehavior == SwapBehavior::Discard) ? 0 : surface->getCurrentBuffersAge();
    return Frame(surface->logicalWidth(), surface->logicalHeight(), bufferAge);
}

namespace {
struct GraphiteFrameSemCleanup {
    PFN_vkDestroySemaphore destroyFn = nullptr;
    VkDevice device = VK_NULL_HANDLE;
    HwuiVkSemPool* pool = nullptr;
    VkSemaphore signalSem = VK_NULL_HANDLE;
    bool canRecycleSignal = false;
    std::vector<VkSemaphore> waitSems;
    std::atomic<int> refCount{1};

    void ref() { refCount.fetch_add(1, std::memory_order_relaxed); }
    void unref() {
        if (refCount.fetch_sub(1, std::memory_order_acq_rel) == 1) {
            if (signalSem != VK_NULL_HANDLE) {
                if (!(canRecycleSignal && pool &&
                      hwui_vk_rs_sem_pool_push(pool, reinterpret_cast<uint64_t>(signalSem)))) {
                    if (destroyFn && device != VK_NULL_HANDLE) {
                        destroyFn(device, signalSem, nullptr);
                    }
                }
            }
            if (destroyFn && device != VK_NULL_HANDLE) {
                for (VkSemaphore ws : waitSems) {
                    if (ws != VK_NULL_HANDLE) {
                        destroyFn(device, ws, nullptr);
                    }
                }
            }
            delete this;
        }
    }
};

void graphite_sem_finished(void* ctx, skgpu::CallbackResult /*result*/) {
    if (auto* cleanup = static_cast<GraphiteFrameSemCleanup*>(ctx)) {
        cleanup->unref();
    }
}
}  // namespace

VulkanManager::VkDrawResult VulkanManager::finishGraphiteFrame(
        SkSurface* surface,
        skgpu::graphite::Context* graphiteContext,
        skgpu::graphite::Recorder* mainRecorder,
        std::vector<std::unique_ptr<skgpu::graphite::Recording>>& workerRecordings,
        std::vector<skgpu::graphite::BackendSemaphore>& waitSemaphores) {
    ATRACE_NAME("Vulkan Graphite finish frame");
    reapDeferredCleanups();

    if (!graphiteContext || !mainRecorder) {
        ALOGE("VulkanManager::finishGraphiteFrame: missing Graphite context or recorder");
        return VkDrawResult{.submissionTime = -1, .presentFence = {}};
    }

    std::unique_ptr<skgpu::graphite::Recording> mainRecording = mainRecorder->snap();

    VkSemaphore signalSem = VK_NULL_HANDLE;
    VkResult err = acquireExportSemaphore(&signalSem);
    ALOGE_IF(err != VK_SUCCESS,
             "VulkanManager::finishGraphiteFrame: Failed to acquire export semaphore");

    auto* cleanup = new GraphiteFrameSemCleanup();
    cleanup->destroyFn = mDestroySemaphore;
    cleanup->device = mDevice;
    cleanup->pool = mSignalSemaphorePool;
    cleanup->signalSem = signalSem;
    cleanup->waitSems.reserve(waitSemaphores.size());
    for (const auto& ws : waitSemaphores) {
        cleanup->waitSems.push_back(skgpu::graphite::BackendSemaphores::GetVkSemaphore(ws));
    }

    // Attach wait semaphores to the first Recording inserted into the command buffer.
    bool waitsAttached = false;
    bool allInserted = true;
    bool signalSemSubmitted = false;

    for (auto& workerRec : workerRecordings) {
        if (!workerRec) {
            continue;
        }
        skgpu::graphite::InsertRecordingInfo workerInfo;
        workerInfo.fRecording = workerRec.get();
        if (!waitsAttached && !waitSemaphores.empty()) {
            workerInfo.fNumWaitSemaphores = waitSemaphores.size();
            workerInfo.fWaitSemaphores = waitSemaphores.data();
            waitsAttached = true;
        }
        if (!graphiteContext->insertRecording(workerInfo)) {
            ALOGE("VulkanManager::finishGraphiteFrame: worker insertRecording failed");
            allInserted = false;
            break;
        }
    }
    workerRecordings.clear();

    skgpu::graphite::BackendSemaphore beSignalSem;
    skgpu::MutableTextureState foreignState = skgpu::MutableTextureStates::MakeVulkan(
            VK_IMAGE_LAYOUT_UNDEFINED, VK_QUEUE_FAMILY_FOREIGN_EXT);

    if (allInserted && mainRecording) {
        skgpu::graphite::InsertRecordingInfo info;
        info.fRecording = mainRecording.get();
        if (surface) {
            info.fTargetSurface = surface;
            info.fTargetTextureState = &foreignState;
        }
        if (!waitsAttached && !waitSemaphores.empty()) {
            info.fNumWaitSemaphores = waitSemaphores.size();
            info.fWaitSemaphores = waitSemaphores.data();
            waitsAttached = true;
        }
        if (signalSem != VK_NULL_HANDLE) {
            beSignalSem = skgpu::graphite::BackendSemaphores::MakeVulkan(signalSem);
            info.fNumSignalSemaphores = 1;
            info.fSignalSemaphores = &beSignalSem;
        }

        if (graphiteContext->insertRecording(info)) {
            signalSemSubmitted = (signalSem != VK_NULL_HANDLE);
        } else {
            ALOGE("VulkanManager::finishGraphiteFrame: main insertRecording failed");
            allInserted = false;
        }
    }
    waitSemaphores.clear();

    // Attach cleanup to SubmitInfo and always call submit() so any previously inserted worker
    // recordings / wait semaphores are flushed cleanly and cleanup runs strictly after GPU work
    // completes (or immediately if no command buffer was queued).
    static uint64_t sGraphiteFrameID = 0;
    skgpu::graphite::SubmitInfo submitInfo(skgpu::graphite::SyncToCpu::kNo, sGraphiteFrameID++);
    cleanup->ref();
    submitInfo.fFinishedProc = graphite_sem_finished;
    submitInfo.fFinishedContext = cleanup;
    bool gpuSubmitted = graphiteContext->submit(submitInfo);
    bool submitOk = allInserted && gpuSubmitted;

    VkDrawResult drawResult{
            .submissionTime = systemTime(),
    };

    // Never export a sync_fd unless signalSem was actually attached to an inserted Recording
    // AND submitted to the Vulkan queue; otherwise the fd would never signal and would deadlock
    // SurfaceFlinger / BufferQueue / MediaCodec consumers.
    if (signalSemSubmitted && submitOk) {
        VkSemaphoreGetFdInfoKHR getFdInfo{};
        getFdInfo.sType = VK_STRUCTURE_TYPE_SEMAPHORE_GET_FD_INFO_KHR;
        getFdInfo.semaphore = signalSem;
        getFdInfo.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;

        int fenceFd = -1;
        VkResult fdErr = mGetSemaphoreFdKHR(mDevice, &getFdInfo, &fenceFd);
        if (fdErr == VK_SUCCESS) {
            drawResult.presentFence.reset(fenceFd);
            if (!mFrameBoundaryANDROID && fenceFd >= 0) {
                cleanup->canRecycleSignal = true;
            }
        } else {
            ALOGE("VulkanManager::finishGraphiteFrame: Failed to get semaphore fd (%d)", fdErr);
            mQueueWaitIdle(mGraphicsQueue);
        }
    } else if (!submitOk) {
        ALOGE("VulkanManager::finishGraphiteFrame: submit failed");
        mQueueWaitIdle(mGraphicsQueue);
    }

    cleanup->unref();
    return drawResult;
}

void VulkanManager::attachGraphiteWaitSemaphoreCleanup(
        skgpu::graphite::SubmitInfo* submitInfo,
        std::vector<skgpu::graphite::BackendSemaphore>& waitSemaphores) {
    if (!submitInfo || waitSemaphores.empty()) {
        return;
    }
    auto* cleanup = new GraphiteFrameSemCleanup();
    cleanup->destroyFn = mDestroySemaphore;
    cleanup->device = mDevice;
    cleanup->waitSems.reserve(waitSemaphores.size());
    for (const auto& ws : waitSemaphores) {
        cleanup->waitSems.push_back(skgpu::graphite::BackendSemaphores::GetVkSemaphore(ws));
    }
    waitSemaphores.clear();
    submitInfo->fFinishedProc = graphite_sem_finished;
    submitInfo->fFinishedContext = cleanup;
}

status_t VulkanManager::fenceWaitGraphite(
        int fence, std::vector<skgpu::graphite::BackendSemaphore>* outWaitSemaphores) {
    if (!hasVkContext() || !outWaitSemaphores) {
        return INVALID_OPERATION;
    }
    if (fence < 0) {
        return OK;
    }
    if (!hwui_vk_rs_sync_fd_is_pending(fence)) {
        return OK;
    }

    int fenceFd = ::dup(fence);
    if (fenceFd == -1) {
        ALOGE("VulkanManager::fenceWaitGraphite: dup failed: %d", errno);
        return -errno;
    }

    VkSemaphoreCreateInfo semaphoreInfo{};
    semaphoreInfo.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
    VkSemaphore semaphore = VK_NULL_HANDLE;
    VkResult err = mCreateSemaphore(mDevice, &semaphoreInfo, nullptr, &semaphore);
    if (err != VK_SUCCESS) {
        close(fenceFd);
        return UNKNOWN_ERROR;
    }

    VkImportSemaphoreFdInfoKHR importInfo{};
    importInfo.sType = VK_STRUCTURE_TYPE_IMPORT_SEMAPHORE_FD_INFO_KHR;
    importInfo.semaphore = semaphore;
    importInfo.flags = VK_SEMAPHORE_IMPORT_TEMPORARY_BIT;
    importInfo.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;
    importInfo.fd = fenceFd;

    err = mImportSemaphoreFdKHR(mDevice, &importInfo);
    if (err != VK_SUCCESS) {
        mDestroySemaphore(mDevice, semaphore, nullptr);
        close(fenceFd);
        return UNKNOWN_ERROR;
    }

    outWaitSemaphores->push_back(skgpu::graphite::BackendSemaphores::MakeVulkan(semaphore));
    return OK;
}

status_t VulkanManager::createReleaseFenceGraphite(
        int* nativeFence,
        skgpu::graphite::Context* graphiteContext,
        skgpu::graphite::Recorder* graphiteRecorder,
        std::vector<skgpu::graphite::BackendSemaphore>& waitSemaphores) {
    *nativeFence = -1;
    if (!hasVkContext() || !graphiteContext || !graphiteRecorder) {
        return INVALID_OPERATION;
    }
    std::vector<std::unique_ptr<skgpu::graphite::Recording>> noWorkers;
    VkDrawResult res = finishGraphiteFrame(nullptr, graphiteContext, graphiteRecorder, noWorkers,
                                           waitSemaphores);
    if (res.presentFence.get() < 0) {
        return INVALID_OPERATION;
    }
    *nativeFence = res.presentFence.release();
    return OK;
}

status_t VulkanManager::fenceWait(int fence, GrDirectContext* grContext) {
    if (!hasVkContext()) {
        ALOGE("VulkanManager::fenceWait: VkDevice not initialized");
        return INVALID_OPERATION;
    }

    // Block GPU on the fence.
    int fenceFd = ::dup(fence);
    if (fenceFd == -1) {
        ALOGE("VulkanManager::fenceWait: error dup'ing fence fd: %d", errno);
        return -errno;
    }

    VkSemaphoreCreateInfo semaphoreInfo;
    semaphoreInfo.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
    semaphoreInfo.pNext = nullptr;
    semaphoreInfo.flags = 0;
    VkSemaphore semaphore;
    VkResult err = mCreateSemaphore(mDevice, &semaphoreInfo, nullptr, &semaphore);
    if (VK_SUCCESS != err) {
        close(fenceFd);
        ALOGE("Failed to create import semaphore, err: %d", err);
        return UNKNOWN_ERROR;
    }
    VkImportSemaphoreFdInfoKHR importInfo;
    importInfo.sType = VK_STRUCTURE_TYPE_IMPORT_SEMAPHORE_FD_INFO_KHR;
    importInfo.pNext = nullptr;
    importInfo.semaphore = semaphore;
    importInfo.flags = VK_SEMAPHORE_IMPORT_TEMPORARY_BIT;
    importInfo.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;
    importInfo.fd = fenceFd;

    err = mImportSemaphoreFdKHR(mDevice, &importInfo);
    if (VK_SUCCESS != err) {
        mDestroySemaphore(mDevice, semaphore, nullptr);
        close(fenceFd);
        ALOGE("Failed to import semaphore, err: %d", err);
        return UNKNOWN_ERROR;
    }

    GrBackendSemaphore beSemaphore = GrBackendSemaphores::MakeVk(semaphore);

    // Skia will take ownership of the VkSemaphore and delete it once the wait has finished. The
    // VkSemaphore also owns the imported fd, so it will close the fd when it is deleted.
    grContext->wait(1, &beSemaphore);
    grContext->flushAndSubmit();

    return OK;
}

status_t VulkanManager::createReleaseFence(int* nativeFence, GrDirectContext* grContext) {
    *nativeFence = -1;
    if (!hasVkContext()) {
        ALOGE("VulkanManager::createReleaseFence: VkDevice not initialized");
        return INVALID_OPERATION;
    }

    VkSemaphore semaphore = VK_NULL_HANDLE;
    VkResult err = acquireExportSemaphore(&semaphore);
    if (VK_SUCCESS != err) {
        ALOGE("VulkanManager::createReleaseFence: Failed to create semaphore");
        return INVALID_OPERATION;
    }

    auto sharedSemaphore = sp<SharedSemaphoreInfo>::make(mDestroySemaphore, mDevice, semaphore,
                                                         mSignalSemaphorePool);

    // Even if Skia fails to submit the semaphore, it will still call the destroy_semaphore callback
    GrFlushInfo flushInfo;
    flushInfo.fNumSemaphores = 1;
    flushInfo.fSignalSemaphores = sharedSemaphore->grBackendSemaphore();
    flushInfo.fFinishedProc = destroy_semaphore;
    sharedSemaphore->incStrong(0);
    flushInfo.fFinishedContext = sharedSemaphore.get();
    GrSemaphoresSubmitted submitted = grContext->flush(flushInfo);
    grContext->submit();

    if (submitted == GrSemaphoresSubmitted::kNo) {
        ALOGE("VulkanManager::createReleaseFence: Failed to submit semaphore");
        return INVALID_OPERATION;
    }

    VkSemaphoreGetFdInfoKHR getFdInfo;
    getFdInfo.sType = VK_STRUCTURE_TYPE_SEMAPHORE_GET_FD_INFO_KHR;
    getFdInfo.pNext = nullptr;
    getFdInfo.semaphore = semaphore;
    getFdInfo.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;

    int fenceFd = -1;

    err = mGetSemaphoreFdKHR(mDevice, &getFdInfo, &fenceFd);
    if (VK_SUCCESS != err) {
        ALOGE("VulkanManager::createReleaseFence: Failed to get semaphore Fd");
        return INVALID_OPERATION;
    }
    if (!mFrameBoundaryANDROID) {
        sharedSemaphore->setCanRecycle(true);
    }
    *nativeFence = fenceFd;

    return OK;
}

} /* namespace renderthread */
} /* namespace uirenderer */
} /* namespace android */
