/*
 * Copyright (C) 2026 Yasvara OS / The Android Open Source Project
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

#include "pipeline/skia/HwuiGraphitePipelineCache.h"

#include <SkBlendMode.h>
#include <SkCanvas.h>
#include <SkColorSpace.h>
#include <SkImageAndroid.h>
#include <SkSurface.h>
#include <android/hardware_buffer.h>
#include <gui/TraceUtils.h>
#include <include/gpu/graphite/BackendTexture.h>
#include <include/gpu/graphite/Image.h>
#include <include/gpu/graphite/Recorder.h>
#include <include/gpu/graphite/Surface.h>
#include <include/gpu/graphite/precompile/PaintOptions.h>
#include <include/gpu/graphite/precompile/Precompile.h>
#include <include/gpu/graphite/precompile/PrecompileColorFilter.h>
#include <include/gpu/graphite/precompile/PrecompileImageFilter.h>
#include <include/gpu/graphite/precompile/PrecompileShader.h>
#include <cutils/properties.h>
#include <log/log.h>
#include <pthread.h>
#include <sys/resource.h>

#include <cstring>

#include "Properties.h"
#include "hwui_pipeline_cache.h"
#include "renderthread/RenderThread.h"
#include "utils/TimeUtils.h"

namespace android {
namespace uirenderer {
namespace skiapipeline {

namespace {

constexpr char kDriverKeyTag[] = "HWUI_GVK_V7_UBO";
constexpr uint32_t kSerializedKeysMagic = 0x4B475659u;  // "YVGK"
constexpr uint32_t kSerializedKeysVersion = 1;

std::vector<uint8_t> makeDriverKey(uint32_t driverVersion) {
    std::vector<uint8_t> key(sizeof(uint32_t) + sizeof(kDriverKeyTag) - 1);
    std::memcpy(key.data(), &driverVersion, sizeof(uint32_t));
    std::memcpy(key.data() + sizeof(uint32_t), kDriverKeyTag, sizeof(kDriverKeyTag) - 1);
    return key;
}

void releaseRustLoadedBuffer(const void* /*ptr*/, void* ctx) {
    hwui_vk_rs_pipeline_cache_release_buffer(ctx);
}

struct AhbTextureReleaseCtx {
    renderthread::RenderThread* renderThread = nullptr;
    skgpu::graphite::BackendTexture backendTex;
    AHardwareBuffer* ahb = nullptr;
    std::shared_ptr<std::atomic<bool>> contextAlive;
};

void releaseAhbBackendTexture(SkImages::ReleaseContext rawCtx) {
    auto* ctx = static_cast<AhbTextureReleaseCtx*>(rawCtx);
    if (!ctx) {
        return;
    }

    auto doDelete = [ctx]() {
        if (ctx->renderThread && ctx->contextAlive &&
            ctx->contextAlive->load(std::memory_order_acquire) && ctx->backendTex.isValid()) {
            if (auto* grContext = ctx->renderThread->getGraphiteContext()) {
                grContext->deleteBackendTexture(ctx->backendTex);
            }
        }
        if (ctx->ahb) {
            AHardwareBuffer_release(ctx->ahb);
        }
        delete ctx;
    };

    if (!ctx->renderThread || !ctx->contextAlive ||
        !ctx->contextAlive->load(std::memory_order_acquire)) {
        if (ctx->ahb) {
            AHardwareBuffer_release(ctx->ahb);
        }
        delete ctx;
        return;
    }

    if (renderthread::RenderThread::isCurrent()) {
        doDelete();
    } else {
        ctx->renderThread->queue().post(std::move(doDelete));
    }
}

void runCoreUiPrecompile(skgpu::graphite::PrecompileContext* precompileCtx,
                         const std::atomic<bool>& cancelFlag) {
    using namespace skgpu::graphite;

    if (!precompileCtx || cancelFlag.load(std::memory_order_relaxed)) {
        return;
    }

    const RenderPassProperties kRGBA_1_D = {
            DepthStencilFlags::kDepth,
            kRGBA_8888_SkColorType,
            /*fDstCS=*/nullptr,
            /*fRequiresMSAA=*/false,
    };
    const RenderPassProperties kRGBA_1_DS = {
            DepthStencilFlags::kDepthStencil,
            kRGBA_8888_SkColorType,
            /*fDstCS=*/nullptr,
            /*fRequiresMSAA=*/false,
    };
    const RenderPassProperties kRPDepthOnly[] = {kRGBA_1_D};
    const RenderPassProperties kRPDepthStencil[] = {kRGBA_1_D, kRGBA_1_DS};

    const SkBlendMode kUiBlends[] = {
            SkBlendMode::kSrcOver,
            SkBlendMode::kSrc,
            SkBlendMode::kClear,
    };
    const SkBlendMode kSrcOverOnly[] = {SkBlendMode::kSrcOver};
    const SkBlendMode kSrcOverSrc[] = {SkBlendMode::kSrcOver, SkBlendMode::kSrc};

    const SkColorInfo kRgbaPremul(kRGBA_8888_SkColorType, kPremul_SkAlphaType, nullptr);
    const SkColorInfo kRgbaOpaque(kRGBA_8888_SkColorType, kOpaque_SkAlphaType, nullptr);
    const SkColorInfo kCommonImageInfos[] = {kRgbaPremul, kRgbaOpaque};
    const SkTileMode kClampOnly[] = {SkTileMode::kClamp};

    // Keep cold-boot fallback precompile compact (~40 core 1x Android UI pipelines) so it completes
    // in < 150ms on a background thread; subsequent launches replay exact serialized app keys.
    // 1. Solid color + AnalyticRRect / SimpleShape
    {
        PaintOptions opts;
        opts.setBlendModes(kUiBlends);
        Precompile(precompileCtx, opts,
                   static_cast<DrawTypeFlags>(DrawTypeFlags::kSimpleShape |
                                              DrawTypeFlags::kAnalyticClip),
                   kRPDepthStencil);
    }
    if (cancelFlag.load(std::memory_order_relaxed)) return;

    // 2. AtlasText (BitmapText Mask + Color)
    {
        PaintOptions opts;
        opts.setBlendModes(kSrcOverOnly);
        Precompile(precompileCtx, opts,
                   static_cast<DrawTypeFlags>(DrawTypeFlags::kBitmapText_Mask |
                                              DrawTypeFlags::kBitmapText_Color),
                   kRPDepthOnly);
    }
    if (cancelFlag.load(std::memory_order_relaxed)) return;

    // 3. Hardware & raster Image shaders (Clamp, CoordClamp)
    {
        sk_sp<PrecompileShader> img = PrecompileShaders::Image(
                PrecompileShaders::ImageShaderFlags::kNoAlphaNoCubic, kCommonImageInfos,
                kClampOnly);
        const sk_sp<PrecompileShader> imgArr[] = {img};
        sk_sp<PrecompileShader> imgClamp = PrecompileShaders::CoordClamp(imgArr);
        sk_sp<PrecompileShader> imgShaders[] = {img, imgClamp};

        PaintOptions opts;
        opts.setShaders(imgShaders);
        opts.setBlendModes(kSrcOverSrc);
        Precompile(precompileCtx, opts, DrawTypeFlags::kSimpleShape, kRPDepthOnly);
    }
    if (cancelFlag.load(std::memory_order_relaxed)) return;

    // 4. LinearGradient (buttons, ripples, chat bubbles)
    {
        sk_sp<PrecompileShader> linGrad = PrecompileShaders::LinearGradient(
                PrecompileShaders::GradientShaderFlags::kNoLarge);
        PaintOptions opts;
        opts.setShaders({&linGrad, 1});
        opts.setBlendModes(kSrcOverOnly);
        Precompile(precompileCtx, opts, DrawTypeFlags::kSimpleShape, kRPDepthOnly);
    }
    if (cancelFlag.load(std::memory_order_relaxed)) return;

    // 5. Gaussian / Kawase Blur ImageFilter (AyuGram frosted glass + SystemUI blur)
    {
        sk_sp<PrecompileImageFilter> blur = PrecompileImageFilters::Blur(nullptr);
        PaintOptions opts;
        opts.setImageFilters({&blur, 1});
        opts.setBlendModes(kSrcOverSrc);
        Precompile(precompileCtx, opts, DrawTypeFlags::kSimpleShape, kRPDepthOnly);
    }
}

}  // namespace

// ============================================================================
// HwuiGraphitePipelineCache
// ============================================================================

HwuiGraphitePipelineCache& HwuiGraphitePipelineCache::get() {
    static HwuiGraphitePipelineCache instance;
    return instance;
}

HwuiGraphitePipelineCache::HwuiGraphitePipelineCache() = default;

HwuiGraphitePipelineCache::~HwuiGraphitePipelineCache() {
    cancelAndWaitPrecompile();
    HwuiPipelineCacheStore* pipeStore = nullptr;
    HwuiPipelineCacheStore* keysStore = nullptr;
    {
        std::lock_guard<std::mutex> lock(mMutex);
        pipeStore = mPipelineStore;
        mPipelineStore = nullptr;
        keysStore = mKeysStore;
        mKeysStore = nullptr;
    }
    if (pipeStore) {
        hwui_vk_rs_pipeline_cache_store_flush(pipeStore);
        hwui_vk_rs_pipeline_cache_store_destroy(pipeStore);
    }
    if (keysStore) {
        hwui_vk_rs_pipeline_cache_store_flush(keysStore);
        hwui_vk_rs_pipeline_cache_store_destroy(keysStore);
    }
}

void HwuiGraphitePipelineCache::setBaseCachePath(const std::string& path, bool isPrimary) {
    if (path.empty()) {
        return;
    }
    std::lock_guard<std::mutex> lock(mMutex);
    if (!isPrimary && mHasPrimaryPath) {
        return;
    }
    mBaseCachePath = path;
    if (isPrimary) {
        mHasPrimaryPath = true;
    }
}

void HwuiGraphitePipelineCache::configureContextOptions(
        skgpu::graphite::ContextOptions* options, uint32_t driverVersion) {
    if (!options) {
        return;
    }
    HwuiPipelineCacheStore* oldPipeStore = nullptr;
    HwuiPipelineCacheStore* oldKeysStore = nullptr;
    {
        std::lock_guard<std::mutex> lock(mMutex);
        mDriverKey = makeDriverKey(driverVersion);

        if (!Properties::runningInEmulator && !mBaseCachePath.empty()) {
            std::string newPipePath = mBaseCachePath + ".graphite_vk";
            std::string newKeysPath = mBaseCachePath + ".graphite_keys";

            if (mPipelineCachePath != newPipePath) {
                oldPipeStore = mPipelineStore;
                mPipelineStore = nullptr;
                mPipelineCachePath = std::move(newPipePath);
                mPipelineStore = hwui_vk_rs_pipeline_cache_store_create(
                        mPipelineCachePath.c_str(), kWriteThrottleMs);
            }
            if (mSerializedKeysPath != newKeysPath) {
                oldKeysStore = mKeysStore;
                mKeysStore = nullptr;
                mSerializedKeysPath = std::move(newKeysPath);
                mKeysStore = hwui_vk_rs_pipeline_cache_store_create(
                        mSerializedKeysPath.c_str(), kWriteThrottleMs);
                loadSerializedKeysLocked();
            }
            options->fPersistentPipelineStorage = this;
        }
    }
    // Destroy replaced Rust stores outside mMutex (joins background writer thread).
    if (oldPipeStore) {
        hwui_vk_rs_pipeline_cache_store_destroy(oldPipeStore);
    }
    if (oldKeysStore) {
        hwui_vk_rs_pipeline_cache_store_destroy(oldKeysStore);
    }

    options->fPipelineCallbackContext = this;
    options->fPipelineCachingCallback = &HwuiGraphitePipelineCache::PipelineCachingCallback;
}

sk_sp<SkData> HwuiGraphitePipelineCache::load() {
    ATRACE_NAME("HwuiGraphitePipelineCache::load");
    std::string path;
    std::vector<uint8_t> expectedKey;
    {
        std::lock_guard<std::mutex> lock(mMutex);
        path = mPipelineCachePath;
        expectedKey = mDriverKey;
    }
    if (path.empty() || expectedKey.empty()) {
        return nullptr;
    }

    HwuiPipelineCacheLoaded loaded{};
    if (!hwui_vk_rs_pipeline_cache_load(path.c_str(), &loaded)) {
        return nullptr;
    }
    if (loaded.key_len != expectedKey.size() ||
        std::memcmp(loaded.key_ptr, expectedKey.data(), expectedKey.size()) != 0) {
        hwui_vk_rs_pipeline_cache_release_buffer(loaded.release_ctx);
        return nullptr;
    }

    return SkData::MakeWithProc(loaded.data_ptr, loaded.data_len, &releaseRustLoadedBuffer,
                                loaded.release_ctx);
}

void HwuiGraphitePipelineCache::store(const SkData& data) {
    ATRACE_NAME("HwuiGraphitePipelineCache::store");
    if (data.size() == 0) {
        return;
    }
    std::lock_guard<std::mutex> lock(mMutex);
    if (!mPipelineStore || mDriverKey.empty()) {
        return;
    }
    hwui_vk_rs_pipeline_cache_store_schedule(
            mPipelineStore, mDriverKey.data(), mDriverKey.size(),
            static_cast<const uint8_t*>(data.data()), data.size());
}

void HwuiGraphitePipelineCache::loadSerializedKeysLocked() {
    mLoadedSerializedKeys.clear();
    if (mSerializedKeysPath.empty() || mDriverKey.empty()) {
        return;
    }
    HwuiPipelineCacheLoaded loaded{};
    if (!hwui_vk_rs_pipeline_cache_load(mSerializedKeysPath.c_str(), &loaded)) {
        return;
    }
    if (loaded.key_len != mDriverKey.size() ||
        std::memcmp(loaded.key_ptr, mDriverKey.data(), mDriverKey.size()) != 0 ||
        loaded.data_len < 12) {
        hwui_vk_rs_pipeline_cache_release_buffer(loaded.release_ctx);
        return;
    }

    const uint8_t* ptr = loaded.data_ptr;
    const uint8_t* end = ptr + loaded.data_len;
    uint32_t magic = 0;
    uint32_t version = 0;
    uint32_t count = 0;
    std::memcpy(&magic, ptr, 4);
    std::memcpy(&version, ptr + 4, 4);
    std::memcpy(&count, ptr + 8, 4);
    ptr += 12;

    if (magic == kSerializedKeysMagic && version == kSerializedKeysVersion &&
        count <= kMaxSerializedKeys) {
        mLoadedSerializedKeys.reserve(count);
        for (uint32_t i = 0; i < count; ++i) {
            if (static_cast<size_t>(end - ptr) < 4) {
                break;
            }
            uint32_t keyLen = 0;
            std::memcpy(&keyLen, ptr, 4);
            ptr += 4;
            if (keyLen == 0 || static_cast<size_t>(end - ptr) < keyLen) {
                break;
            }
            mLoadedSerializedKeys.push_back(SkData::MakeWithCopy(ptr, keyLen));
            ptr += keyLen;
        }
    }

    hwui_vk_rs_pipeline_cache_release_buffer(loaded.release_ctx);
}

void HwuiGraphitePipelineCache::scheduleSerializedKeysSaveLocked() {
    if (!mKeysStore || mDriverKey.empty() || mAllSerializedKeys.empty()) {
        return;
    }
    size_t totalBytes = 12;
    for (const auto& k : mAllSerializedKeys) {
        totalBytes += 4 + k->size();
    }
    std::vector<uint8_t> payload(totalBytes);
    uint8_t* dst = payload.data();
    uint32_t magic = kSerializedKeysMagic;
    uint32_t version = kSerializedKeysVersion;
    uint32_t count = static_cast<uint32_t>(mAllSerializedKeys.size());
    std::memcpy(dst, &magic, 4);
    std::memcpy(dst + 4, &version, 4);
    std::memcpy(dst + 8, &count, 4);
    dst += 12;

    for (const auto& k : mAllSerializedKeys) {
        uint32_t keyLen = static_cast<uint32_t>(k->size());
        std::memcpy(dst, &keyLen, 4);
        std::memcpy(dst + 4, k->data(), keyLen);
        dst += 4 + keyLen;
    }

    hwui_vk_rs_pipeline_cache_store_schedule(mKeysStore, mDriverKey.data(), mDriverKey.size(),
                                             payload.data(), payload.size());
}

void HwuiGraphitePipelineCache::PipelineCachingCallback(
        skgpu::graphite::ContextOptions::PipelineCallbackContext context,
        skgpu::graphite::ContextOptions::PipelineCacheOp op,
        const std::string& /*label*/,
        uint32_t uniqueKeyHash,
        bool fromPrecompile,
        sk_sp<SkData> pipelineData) {
    if (!context || op != skgpu::graphite::ContextOptions::PipelineCacheOp::kAddingPipeline) {
        return;
    }
    static_cast<HwuiGraphitePipelineCache*>(context)->onPipelineAdded(uniqueKeyHash, fromPrecompile,
                                                                      std::move(pipelineData));
}

void HwuiGraphitePipelineCache::onPipelineAdded(uint32_t uniqueKeyHash,
                                                bool fromPrecompile,
                                                sk_sp<SkData> pipelineData) {
    mTotalPipelinesAdded.fetch_add(1, std::memory_order_relaxed);
    if (fromPrecompile) {
        mPrecompiledPipelines.fetch_add(1, std::memory_order_relaxed);
    } else {
        mRuntimePipelines.fetch_add(1, std::memory_order_relaxed);
    }

    if (!pipelineData || pipelineData->size() == 0) {
        return;
    }
    std::lock_guard<std::mutex> lock(mMutex);
    if (mAllSerializedKeys.size() >= kMaxSerializedKeys) {
        return;
    }
    if (mKnownKeyHashes.insert(uniqueKeyHash).second) {
        mAllSerializedKeys.push_back(std::move(pipelineData));
        scheduleSerializedKeysSaveLocked();
    }
}

void HwuiGraphitePipelineCache::startBackgroundPrecompile(
        std::unique_ptr<skgpu::graphite::PrecompileContext> precompileCtx) {
    if (!precompileCtx) {
        return;
    }
    cancelAndWaitPrecompile();

    std::vector<sk_sp<SkData>> diskKeys;
    {
        std::lock_guard<std::mutex> lock(mMutex);
        diskKeys = mLoadedSerializedKeys;
    }

    std::lock_guard<std::mutex> lock(mPrecompileMutex);
    mCancelPrecompile.store(false, std::memory_order_release);
    mPrecompileThread = std::thread([this, ctx = std::move(precompileCtx),
                                     keys = std::move(diskKeys)]() mutable {
        pthread_setname_np(pthread_self(), "hwui-gvk-pre");
        setpriority(PRIO_PROCESS, 0, 10);

        // Defer Vulkan shader precompilation during cold boot so SystemUI, Launcher3,
        // and Settings do not contend for CPU/GPU during enable_screen -> sf_stop_bootanim.
        // Post-boot app launches observe sys.boot_completed=1 immediately with zero delay.
        if (!property_get_bool("sys.boot_completed", false)) {
            std::unique_lock<std::mutex> cvLock(mPrecompileMutex);
            constexpr int kMaxWaitSteps = 75;  // 15s safety cap
            for (int step = 0; step < kMaxWaitSteps; ++step) {
                if (mPrecompileCv.wait_for(cvLock, std::chrono::milliseconds(200), [this]() {
                        return mCancelPrecompile.load(std::memory_order_acquire);
                    })) {
                    ctx.reset();
                    return;
                }
                if (property_get_bool("sys.boot_completed", false)) {
                    break;
                }
            }
            // Brief settle window after boot_completed so initial lockscreen/home frames stay smooth.
            if (mPrecompileCv.wait_for(cvLock, std::chrono::milliseconds(1000), [this]() {
                    return mCancelPrecompile.load(std::memory_order_acquire);
                })) {
                ctx.reset();
                return;
            }
        }

        if (mCancelPrecompile.load(std::memory_order_acquire)) {
            ctx.reset();
            return;
        }

        mPrecompileActive.store(true, std::memory_order_release);
        struct ActiveGuard {
            std::atomic<bool>& flag;
            ~ActiveGuard() { flag.store(false, std::memory_order_release); }
        } activeGuard{mPrecompileActive};

        ATRACE_NAME("HwuiGraphitePrecompile");

        if (!keys.empty()) {
            // Replay exact app-specific serialized pipeline keys loaded from Rust CRC32C store.
            for (const auto& serializedKey : keys) {
                if (mCancelPrecompile.load(std::memory_order_acquire)) {
                    break;
                }
                if (serializedKey) {
                    (void)ctx->precompile(serializedKey);
                }
            }
        } else if (!mCancelPrecompile.load(std::memory_order_acquire)) {
            runCoreUiPrecompile(ctx.get(), mCancelPrecompile);
        }

        // Explicitly drop PrecompileContext before thread exits.
        ctx.reset();
    });
}

void HwuiGraphitePipelineCache::cancelAndWaitPrecompile() {
    std::thread threadToJoin;
    {
        std::lock_guard<std::mutex> lock(mPrecompileMutex);
        mCancelPrecompile.store(true, std::memory_order_release);
        mPrecompileCv.notify_all();
        threadToJoin = std::move(mPrecompileThread);
    }
    if (threadToJoin.joinable()) {
        threadToJoin.join();
    }
}

void HwuiGraphitePipelineCache::onGraphiteFrameFlushed(renderthread::RenderThread& renderThread) {
    // Hot-path swapBuffers() hook: NEVER invoke vkGetPipelineCacheData (~4MB copy + driver mutex)
    // while actively scrolling/animating. Only record activity and arm a debounced idle sync.
    mLastFrameTime = std::chrono::steady_clock::now();
    if (mIdleSyncPending || mPrecompileActive.load(std::memory_order_acquire)) {
        return;
    }
    const uint64_t totalAdded = mTotalPipelinesAdded.load(std::memory_order_relaxed);
    if (totalAdded == mLastSyncedPipelineCount) {
        return;
    }
    mIdleSyncPending = true;
    renderThread.queue().postDelayed(1500_ms, [this, &renderThread]() {
        mIdleSyncPending = false;
        auto* context = renderThread.getGraphiteContext();
        if (!context || mPrecompileActive.load(std::memory_order_acquire)) {
            return;
        }
        const uint64_t addedNow = mTotalPipelinesAdded.load(std::memory_order_relaxed);
        if (addedNow == mLastSyncedPipelineCount) {
            return;
        }
        const auto now = std::chrono::steady_clock::now();
        // If frames are still arriving (< 500ms since last swap), defer until RenderThread settles.
        if (mLastFrameTime.time_since_epoch().count() != 0 &&
            (now - mLastFrameTime) < std::chrono::milliseconds(500)) {
            mIdleSyncPending = true;
            renderThread.queue().postDelayed(1500_ms, [this, &renderThread]() {
                mIdleSyncPending = false;
                const auto checkNow = std::chrono::steady_clock::now();
                if (mLastFrameTime.time_since_epoch().count() != 0 &&
                    (checkNow - mLastFrameTime) < std::chrono::milliseconds(500)) {
                    return;
                }
                syncPipelineDataIfDirty(renderThread.getGraphiteContext());
            });
            return;
        }
        if (mLastSyncTime.time_since_epoch().count() != 0 &&
            (now - mLastSyncTime) < std::chrono::seconds(4)) {
            return;
        }
        syncPipelineDataIfDirty(context);
    });
}

void HwuiGraphitePipelineCache::syncPipelineDataIfDirty(skgpu::graphite::Context* context) {
    // Skip vkGetPipelineCacheData while nice+10 background precompile is active to avoid
    // priority-inversion stalls on Adreno's internal VkPipelineCache mutex.
    if (!context || mPrecompileActive.load(std::memory_order_acquire)) {
        return;
    }
    const uint64_t totalAdded = mTotalPipelinesAdded.load(std::memory_order_relaxed);
    if (totalAdded == mLastSyncedPipelineCount) {
        return;
    }
    mLastSyncTime = std::chrono::steady_clock::now();
    mLastSyncedPipelineCount = totalAdded;
    context->syncPipelineData(kMaxPipelineCacheSyncBytes);
}

void HwuiGraphitePipelineCache::flushDiskStores() {
    std::lock_guard<std::mutex> lock(mMutex);
    if (mPipelineStore) {
        hwui_vk_rs_pipeline_cache_store_flush(mPipelineStore);
    }
    if (mKeysStore) {
        hwui_vk_rs_pipeline_cache_store_flush(mKeysStore);
    }
}

void HwuiGraphitePipelineCache::dumpStats(String8& log) const {
    HwuiPipelineCacheStats pipeStats{};
    HwuiPipelineCacheStats keyStats{};
    size_t diskKeysLoaded = 0;
    {
        std::lock_guard<std::mutex> lock(mMutex);
        if (mPipelineStore) {
            hwui_vk_rs_pipeline_cache_store_get_stats(mPipelineStore, &pipeStats);
        }
        if (mKeysStore) {
            hwui_vk_rs_pipeline_cache_store_get_stats(mKeysStore, &keyStats);
        }
        diskKeysLoaded = mLoadedSerializedKeys.size();
    }
    log.appendFormat(
            "Graphite Vulkan Pipeline Cache (Rust CRC32C):\n"
            "  Pipelines Added: %" PRIu64 " (precompiled=%" PRIu64 ", runtime=%" PRIu64 ")\n"
            "  Serialized Keys Loaded: %zu, Disk Blob: %zu bytes (keys blob: %zu bytes)\n",
            mTotalPipelinesAdded.load(std::memory_order_relaxed),
            mPrecompiledPipelines.load(std::memory_order_relaxed),
            mRuntimePipelines.load(std::memory_order_relaxed),
            diskKeysLoaded, pipeStats.size_bytes, keyStats.size_bytes);
}

// ============================================================================
// HwuiGraphiteImageProvider
// ============================================================================

HwuiGraphiteImageProvider::HwuiGraphiteImageProvider(
        renderthread::RenderThread& renderThread,
        std::shared_ptr<std::atomic<bool>> contextAlive)
        : mRenderThread(renderThread)
        , mContextAlive(std::move(contextAlive))
        , mTable(kTableCapacity) {
    mPinnedPtrs.reserve(64);
    mPinnedEntries.reserve(64);
}

HwuiGraphiteImageProvider::~HwuiGraphiteImageProvider() {
    purge();
}

void HwuiGraphiteImageProvider::purge() {
    std::lock_guard<std::mutex> lock(mMutex);
    for (auto& slot : mTable) {
        if (slot.occupied) {
            slot.image.reset();
            slot.occupied = false;
        }
    }
    mCount = 0;
    mEvictClock = 0;
    mPinnedPtrs.clear();
    mPinnedEntries.clear();
    mPinnedRecorder = nullptr;
}

bool HwuiGraphiteImageProvider::pinImage(skgpu::graphite::Recorder* recorder, SkImage* image) {
    if (!recorder || !image) {
        return false;
    }
    if (mPinnedRecorder && mPinnedRecorder != recorder) {
        mPinnedPtrs.clear();
        mPinnedEntries.clear();
    }
    mPinnedRecorder = recorder;

    const uintptr_t imgPtr = reinterpret_cast<uintptr_t>(image);
    if (!mPinnedPtrs.empty() &&
        hwui_vk_rs_neon_find_ptr_u64(mPinnedPtrs.data(), mPinnedPtrs.size(), imgPtr) >= 0) {
        return true;
    }

    // Hardware (AHardwareBuffer) images are immutable and zero-copy wrapped on demand.
    bool isProtected = false;
    bool isBottomLeft = false;
    if (SkImages::GetAHardwareBufferFromDeferred(image, &isProtected, &isBottomLeft) != nullptr) {
        return true;
    }

    uint32_t liveGenId = 0;
    uint64_t subsetAndFormatKey = 0;
    if (!SkImages::GetRasterImageCacheInfo(image, &liveGenId, nullptr, &subsetAndFormatKey)) {
        // Non-raster (already GPU-backed or lazy picture): no CPU mutable pixels to race on.
        return true;
    }

    const CacheKey key{
            .uniqueId = liveGenId,
            .subsetAndFormatKey = subsetAndFormatKey,
            .mipmapped = false,
            .isAhb = false,
            .recorder = recorder,
    };

    // Reuse/populate the persistent table keyed by live SkPixelRef::getGenerationID() for both
    // immutable and mutable Bitmaps (matching Ganesh's GrMakeCachedBitmapProxyView). Every Canvas
    // draw, Bitmap pixel write, and AndroidBitmap_unlockPixels() bumps getGenerationID(), and
    // pinImage() runs during syncFrameState() while the UI thread is blocked.
    sk_sp<SkImage> gpuImage = lookupUnlocked(key);
    if (!gpuImage) {
        ATRACE_NAME("HwuiGraphiteImageProvider::pinUpload");
        // TextureFromImage -> MakeBitmapProxyView synchronously copies CPU pixels into the
        // Recorder's staging upload buffer right now while the UI thread is still blocked.
        gpuImage = SkImages::TextureFromImage(recorder, image, /*requiredProps=*/{});
        if (!gpuImage) {
            return false;
        }
        const int64_t pixels =
                static_cast<int64_t>(image->width()) * static_cast<int64_t>(image->height());
        if (pixels <= kMaxCachedRasterPixels) {
            insertUnlocked(key, gpuImage);
        }
    }

    mPinnedPtrs.push_back(imgPtr);
    mPinnedEntries.push_back(
            PinnedEntry{sk_ref_sp(image), std::move(gpuImage), liveGenId, subsetAndFormatKey});
    return true;
}

void HwuiGraphiteImageProvider::unpinAll() {
    mPinnedPtrs.clear();
    mPinnedEntries.clear();
    mPinnedRecorder = nullptr;
}

sk_sp<SkImage> HwuiGraphiteImageProvider::lookupUnlocked(const CacheKey& key) {
    size_t idx = hashKey(key) & kTableMask;
    while (mTable[idx].occupied) {
        if (mTable[idx].key == key) {
            mTable[idx].lastUse = ++mUseTick;
            return mTable[idx].image;
        }
        idx = (idx + 1) & kTableMask;
    }
    return nullptr;
}

void HwuiGraphiteImageProvider::evictOneUnlocked() {
    if (mCount == 0) {
        return;
    }
    // Sample a 64-slot clock window to find a cold victim in O(1).
    size_t victimIdx = kTableCapacity;
    uint64_t oldestTick = UINT64_MAX;
    for (size_t i = 0; i < 64; ++i) {
        size_t idx = (mEvictClock + i) & kTableMask;
        if (mTable[idx].occupied && mTable[idx].lastUse < oldestTick) {
            oldestTick = mTable[idx].lastUse;
            victimIdx = idx;
        }
    }
    mEvictClock = (mEvictClock + 64) & kTableMask;
    if (victimIdx == kTableCapacity) {
        for (size_t i = 0; i < kTableCapacity; ++i) {
            size_t idx = (mEvictClock + i) & kTableMask;
            if (mTable[idx].occupied) {
                victimIdx = idx;
                mEvictClock = (idx + 1) & kTableMask;
                break;
            }
        }
    }
    if (victimIdx == kTableCapacity) {
        return;
    }

    // Backward-shift deletion preserves open-addressing probe chains with zero tombstones.
    mTable[victimIdx].image.reset();
    mTable[victimIdx].occupied = false;
    --mCount;

    size_t hole = victimIdx;
    size_t curr = (hole + 1) & kTableMask;
    while (mTable[curr].occupied) {
        const size_t home = hashKey(mTable[curr].key) & kTableMask;
        const bool needsShift =
                (hole < curr) ? (home <= hole || home > curr) : (home <= hole && home > curr);
        if (needsShift) {
            mTable[hole] = std::move(mTable[curr]);
            mTable[curr].occupied = false;
            hole = curr;
        }
        curr = (curr + 1) & kTableMask;
    }
}

void HwuiGraphiteImageProvider::insertUnlocked(const CacheKey& key, const sk_sp<SkImage>& img) {
    // Check for duplicate insertion first.
    size_t idx = hashKey(key) & kTableMask;
    while (mTable[idx].occupied) {
        if (mTable[idx].key == key) {
            mTable[idx].lastUse = ++mUseTick;
            return;
        }
        idx = (idx + 1) & kTableMask;
    }

    if (mCount >= kMaxCachedImages) {
        evictOneUnlocked();
        // Recompute empty slot after backward-shift deletion.
        idx = hashKey(key) & kTableMask;
        while (mTable[idx].occupied) {
            idx = (idx + 1) & kTableMask;
        }
    }

    mTable[idx].key = key;
    mTable[idx].image = img;
    mTable[idx].lastUse = ++mUseTick;
    mTable[idx].occupied = true;
    ++mCount;
}

sk_sp<SkImage> HwuiGraphiteImageProvider::findOrCreate(
        skgpu::graphite::Recorder* recorder,
        const SkImage* image,
        SkImage::RequiredProperties requiredProps) {
    if (!recorder || !image) {
        return nullptr;
    }

    const bool locklessFastPath =
            (mConcurrentWorkers.load(std::memory_order_acquire) == 0) &&
            renderthread::RenderThread::isCurrent();

    // Fast path 0: if this mutable image was eagerly snapshotted during syncFrameState() while the
    // UI thread was blocked, serve the pinned GPU snapshot (never touch live CPU pixels after UI
    // thread unblocks). If mipmaps were requested, reuse/cache GPU-generated mipmaps per genId.
    if (recorder == mPinnedRecorder && !mPinnedPtrs.empty()) {
        const int32_t pinIdx = hwui_vk_rs_neon_find_ptr_u64(
                mPinnedPtrs.data(), mPinnedPtrs.size(), reinterpret_cast<uintptr_t>(image));
        if (pinIdx >= 0) {
            const PinnedEntry& entry = mPinnedEntries[static_cast<size_t>(pinIdx)];
            if (entry.gpuImage) {
                if (!requiredProps.fMipmapped) {
                    return entry.gpuImage;
                }
                const CacheKey mipKey{
                        .uniqueId = entry.genId,
                        .subsetAndFormatKey = entry.subsetAndFormatKey,
                        .mipmapped = true,
                        .isAhb = false,
                        .recorder = recorder,
                };
                if (locklessFastPath) {
                    if (sk_sp<SkImage> mipHit = lookupUnlocked(mipKey)) {
                        return mipHit;
                    }
                } else {
                    std::lock_guard<std::mutex> lock(mMutex);
                    if (sk_sp<SkImage> mipHit = lookupUnlocked(mipKey)) {
                        return mipHit;
                    }
                }
                sk_sp<SkImage> mipped =
                        SkImages::TextureFromImage(recorder, entry.gpuImage.get(), requiredProps);
                if (mipped) {
                    const int64_t pixels = static_cast<int64_t>(image->width()) *
                                           static_cast<int64_t>(image->height());
                    if (pixels <= kMaxCachedRasterPixels) {
                        if (locklessFastPath) {
                            insertUnlocked(mipKey, mipped);
                        } else {
                            std::lock_guard<std::mutex> lock(mMutex);
                            insertUnlocked(mipKey, mipped);
                        }
                    }
                }
                return mipped;
            }
        }
    }

    bool isProtected = false;
    bool isBottomLeft = false;
    AHardwareBuffer* ahb =
            SkImages::GetAHardwareBufferFromDeferred(image, &isProtected, &isBottomLeft);

    const bool isAhb = (ahb != nullptr);

    uint32_t keyId = image->uniqueID();
    uint64_t subsetAndFormatKey = 0;

    if (isAhb) {
        const uint64_t dims = (static_cast<uint64_t>(static_cast<uint32_t>(image->width())) << 32) |
                              static_cast<uint32_t>(image->height());
        const uint64_t fmt = (static_cast<uint64_t>(image->colorType()) << 8) |
                             static_cast<uint64_t>(image->alphaType());
        const uint64_t csHash = image->colorSpace() ? image->colorSpace()->hash() : 0ULL;
        subsetAndFormatKey = dims ^ (fmt << 48) ^ csHash;
    } else {
        SkImages::GetRasterImageCacheInfo(image, &keyId, nullptr, &subsetAndFormatKey);
    }

    // Cache AHB images across Recorders, and cache raster uploads on the main Recorder keyed by
    // live SkPixelRef::getGenerationID() (matching Ganesh's GrMakeCachedBitmapProxyView).
    // Keep raster uploads on transient worker Recorders uncached to avoid stale Recorder* reuse.
    const bool isMainRecorder = (recorder == mRenderThread.getGraphiteRecorder());
    const bool allowCacheLookup = isAhb || isMainRecorder;

    const CacheKey key{
            .uniqueId = keyId,
            .subsetAndFormatKey = subsetAndFormatKey,
            .mipmapped = isAhb ? false : requiredProps.fMipmapped,
            .isAhb = isAhb,
            .recorder = isAhb ? nullptr : recorder,
    };

    if (allowCacheLookup) {
        if (locklessFastPath) {
            if (sk_sp<SkImage> hit = lookupUnlocked(key)) {
                return hit;
            }
        } else {
            std::lock_guard<std::mutex> lock(mMutex);
            if (sk_sp<SkImage> hit = lookupUnlocked(key)) {
                return hit;
            }
        }
    }

    sk_sp<SkImage> created;
    bool shouldCache = allowCacheLookup;

    if (isAhb) {
        ATRACE_NAME("HwuiGraphiteImageProvider::wrapAHB");
        AHardwareBuffer_acquire(ahb);
        skgpu::graphite::BackendTexture backendTex = recorder->createBackendTexture(
                ahb, /*isRenderable=*/false, isProtected, image->dimensions(),
                /*fromAndroidWindow=*/false);
        if (!backendTex.isValid()) {
            AHardwareBuffer_release(ahb);
            return nullptr;
        }

        auto* releaseCtx = new AhbTextureReleaseCtx{
                .renderThread = &mRenderThread,
                .backendTex = backendTex,
                .ahb = ahb,
                .contextAlive = mContextAlive,
        };

        if (!isBottomLeft) {
            created = SkImages::WrapTexture(recorder, backendTex, image->alphaType(),
                                            image->refColorSpace(), skgpu::Origin::kTopLeft,
                                            &releaseAhbBackendTexture, releaseCtx,
                                            "HWUI_AHB_Image");
        } else {
            // Graphite ImageProvider contract requires TopLeft origin; flip BottomLeft AHBs
            // (e.g. legacy GL interop) into a scratch TopLeft surface.
            sk_sp<SkImage> wrappedBottomLeft =
                    SkImages::WrapTexture(recorder, backendTex, image->alphaType(),
                                          image->refColorSpace(), skgpu::Origin::kBottomLeft,
                                          &releaseAhbBackendTexture, releaseCtx,
                                          "HWUI_AHB_BottomLeft");
            if (wrappedBottomLeft) {
                SkColorType flipCT = image->colorType();
                if (flipCT == kUnknown_SkColorType || flipCT == kRGB_565_SkColorType) {
                    flipCT = kRGBA_8888_SkColorType;
                }
                SkImageInfo rtInfo = SkImageInfo::Make(image->dimensions(), flipCT,
                                                       image->alphaType(), image->refColorSpace());
                sk_sp<SkSurface> flipped = SkSurfaces::RenderTarget(
                        recorder, rtInfo, skgpu::Mipmapped::kNo, nullptr, "HWUI_AHB_Flip");
                if (!flipped && flipCT != kRGBA_8888_SkColorType) {
                    rtInfo = rtInfo.makeColorType(kRGBA_8888_SkColorType);
                    flipped = SkSurfaces::RenderTarget(
                            recorder, rtInfo, skgpu::Mipmapped::kNo, nullptr, "HWUI_AHB_Flip");
                }
                if (flipped) {
                    SkPaint copyPaint;
                    copyPaint.setBlendMode(SkBlendMode::kSrc);
                    flipped->getCanvas()->drawImage(wrappedBottomLeft, 0, 0,
                                                    SkSamplingOptions(), &copyPaint);
                    created = SkSurfaces::AsImage(flipped);
                }
            }
            shouldCache = false;
        }
    } else {
        ATRACE_NAME("HwuiGraphiteImageProvider::uploadRaster");
        created = SkImages::TextureFromImage(recorder, image, requiredProps);
        const int64_t pixels =
                static_cast<int64_t>(image->width()) * static_cast<int64_t>(image->height());
        shouldCache = allowCacheLookup && (pixels <= kMaxCachedRasterPixels);
    }

    if (!created || !shouldCache) {
        return created;
    }

    if (locklessFastPath) {
        insertUnlocked(key, created);
    } else {
        std::lock_guard<std::mutex> lock(mMutex);
        insertUnlocked(key, created);
    }

    return created;
}

}  // namespace skiapipeline
}  // namespace uirenderer
}  // namespace android
