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

#pragma once

#include <SkData.h>
#include <SkImage.h>
#include <SkRefCnt.h>
#include <include/gpu/graphite/Context.h>
#include <include/gpu/graphite/ContextOptions.h>
#include <include/gpu/graphite/ImageProvider.h>
#include <include/gpu/graphite/PersistentPipelineStorage.h>
#include <include/gpu/graphite/PrecompileContext.h>
#include <utils/String8.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <list>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <unordered_set>
#include <vector>

struct HwuiPipelineCacheStore;

namespace android {
namespace uirenderer {
namespace renderthread {
class RenderThread;
}
namespace skiapipeline {

// Rust-backed (libhwui_vk_rs) atomic CRC32C PersistentPipelineStorage +
// serialized pipeline key cache + async background PrecompileContext runner
// for HWUI Skia Graphite Vulkan.
class HwuiGraphitePipelineCache final : public skgpu::graphite::PersistentPipelineStorage {
public:
    static HwuiGraphitePipelineCache& get();

    // Sets the base cache file path (derived from app's pipeline/shader cache path).
    void setBaseCachePath(const std::string& path, bool isPrimary);

    // Configures ContextOptions with persistent pipeline storage and pipeline caching callback.
    void configureContextOptions(skgpu::graphite::ContextOptions* options, uint32_t driverVersion);

    // Launches async background precompilation (serialized app keys + core Android UI PaintOptions).
    void startBackgroundPrecompile(std::unique_ptr<skgpu::graphite::PrecompileContext> precompileCtx);

    // Cancels and waits for any in-flight background precompilation before VkDevice/Context teardown.
    void cancelAndWaitPrecompile();

    // Records frame activity and schedules an off-critical-path idle sync of VkPipelineCache
    // to Rust atomic CRC32C disk storage (never calling vkGetPipelineCacheData mid-animation).
    void onGraphiteFrameFlushed(renderthread::RenderThread& renderThread);

    // Synchronously flushes dirty VkPipelineCache data during non-interactive boundaries
    // (onStop / UI_HIDDEN / context teardown).
    void syncPipelineDataIfDirty(skgpu::graphite::Context* context);

    // Flushes pending Rust disk writes (e.g. on background trim / teardown).
    void flushDiskStores();

    // Appends diagnostic stats to dumpsys gfxinfo output.
    void dumpStats(String8& log) const;

    // skgpu::graphite::PersistentPipelineStorage overrides:
    sk_sp<SkData> load() override;
    void store(const SkData& data) override;

private:
    HwuiGraphitePipelineCache();
    ~HwuiGraphitePipelineCache() override;

    HwuiGraphitePipelineCache(const HwuiGraphitePipelineCache&) = delete;
    HwuiGraphitePipelineCache& operator=(const HwuiGraphitePipelineCache&) = delete;

    static void PipelineCachingCallback(
            skgpu::graphite::ContextOptions::PipelineCallbackContext context,
            skgpu::graphite::ContextOptions::PipelineCacheOp op,
            const std::string& label,
            uint32_t uniqueKeyHash,
            bool fromPrecompile,
            sk_sp<SkData> pipelineData);

    void onPipelineAdded(uint32_t uniqueKeyHash, bool fromPrecompile, sk_sp<SkData> pipelineData);
    void loadSerializedKeysLocked();
    void scheduleSerializedKeysSaveLocked();

    static constexpr uint64_t kWriteThrottleMs = 4000;
    static constexpr size_t kMaxPipelineCacheSyncBytes = 4 * 1024 * 1024;
    static constexpr size_t kMaxSerializedKeys = 512;

    mutable std::mutex mMutex;
    std::string mBaseCachePath;
    bool mHasPrimaryPath = false;
    std::string mPipelineCachePath;
    std::string mSerializedKeysPath;
    std::vector<uint8_t> mDriverKey;

    HwuiPipelineCacheStore* mPipelineStore = nullptr;
    HwuiPipelineCacheStore* mKeysStore = nullptr;

    std::vector<sk_sp<SkData>> mLoadedSerializedKeys;
    std::unordered_set<uint32_t> mKnownKeyHashes;
    std::vector<sk_sp<SkData>> mAllSerializedKeys;

    std::atomic<uint64_t> mTotalPipelinesAdded{0};
    std::atomic<uint64_t> mPrecompiledPipelines{0};
    std::atomic<uint64_t> mRuntimePipelines{0};
    uint64_t mLastSyncedPipelineCount = 0;
    std::chrono::steady_clock::time_point mLastSyncTime{};
    std::chrono::steady_clock::time_point mLastFrameTime{};
    bool mIdleSyncPending = false;

    // Dedicated background precompile thread (joined cleanly before VkDevice/Context teardown).
    std::mutex mPrecompileMutex;
    std::condition_variable mPrecompileCv;
    std::thread mPrecompileThread;
    std::atomic<bool> mCancelPrecompile{false};
    std::atomic<bool> mPrecompileActive{false};
};

// Thread-safe bounded flat-table ImageProvider for HWUI Skia Graphite.
// - Zero-copy wraps Android Hardware Bitmaps (AHardwareBuffer-backed SkImage_LazyTexture)
//   via Recorder::createBackendTexture + SkImages::WrapTexture.
// - Uploads and caches CPU/raster SkImages per Recorder to guarantee zero cross-Recorder
//   unsubmitted upload hazards when worker Recorders are active.
// - Uses a contiguous 2048-slot open-addressed table (1024 max entries, backward-shift delete)
//   with a lockless RenderThread fast path whenever no worker Recorders are concurrently active.
class HwuiGraphiteImageProvider final : public skgpu::graphite::ImageProvider {
public:
    class ScopedConcurrentWorkers {
    public:
        explicit ScopedConcurrentWorkers(HwuiGraphiteImageProvider* provider)
                : mProvider(provider) {
            if (mProvider) {
                mProvider->mConcurrentWorkers.fetch_add(1, std::memory_order_acq_rel);
            }
        }
        ~ScopedConcurrentWorkers() {
            if (mProvider) {
                mProvider->mConcurrentWorkers.fetch_sub(1, std::memory_order_acq_rel);
            }
        }
        ScopedConcurrentWorkers(const ScopedConcurrentWorkers&) = delete;
        ScopedConcurrentWorkers& operator=(const ScopedConcurrentWorkers&) = delete;

    private:
        HwuiGraphiteImageProvider* mProvider;
    };

    HwuiGraphiteImageProvider(renderthread::RenderThread& renderThread,
                              std::shared_ptr<std::atomic<bool>> contextAlive);
    ~HwuiGraphiteImageProvider() override;

    sk_sp<SkImage> findOrCreate(skgpu::graphite::Recorder* recorder,
                                const SkImage* image,
                                SkImage::RequiredProperties requiredProps) override;

    // Eagerly snapshots and pins a mutable Android Bitmap into 'recorder' during syncFrameState
    // while the UI thread is blocked, guaranteeing zero CPU/GPU data races after UI unblock.
    bool pinImage(skgpu::graphite::Recorder* recorder, SkImage* image);

    // Releases per-frame mutable image pins at the end of DrawFrameTask::run().
    void unpinAll();

    // Drops all cached SkImage references (invoked on trimMemory / context teardown).
    void purge();

private:
    struct CacheKey {
        uint32_t uniqueId = 0;
        uint64_t subsetAndFormatKey = 0;
        bool mipmapped = false;
        bool isAhb = false;
        // Null for AHB images (already GPU-resident, shareable across Recorders);
        // non-null for raster uploads (bound to the uploading Recorder).
        const skgpu::graphite::Recorder* recorder = nullptr;

        bool operator==(const CacheKey& other) const {
            return uniqueId == other.uniqueId &&
                   subsetAndFormatKey == other.subsetAndFormatKey &&
                   mipmapped == other.mipmapped && isAhb == other.isAhb &&
                   recorder == other.recorder;
        }
    };

    struct Slot {
        CacheKey key;
        sk_sp<SkImage> image;
        uint64_t lastUse = 0;
        bool occupied = false;
    };

    static size_t hashKey(const CacheKey& k) {
        size_t h = static_cast<size_t>(k.uniqueId) * 2654435761u;
        h ^= static_cast<size_t>(k.subsetAndFormatKey ^ (k.subsetAndFormatKey >> 32)) *
             0x9e3779b9u;
        h ^= (static_cast<size_t>(k.mipmapped) << 1) | static_cast<size_t>(k.isAhb);
        h ^= reinterpret_cast<uintptr_t>(k.recorder) >> 4;
        return h ^ (h >> 16);
    }

    sk_sp<SkImage> lookupUnlocked(const CacheKey& key);
    void insertUnlocked(const CacheKey& key, const sk_sp<SkImage>& img);
    void evictOneUnlocked();

    static constexpr size_t kTableCapacity = 2048;
    static constexpr size_t kTableMask = kTableCapacity - 1;
    static constexpr size_t kMaxCachedImages = 1024;
    static constexpr int64_t kMaxCachedRasterPixels = 2048LL * 2048LL;

    renderthread::RenderThread& mRenderThread;
    std::shared_ptr<std::atomic<bool>> mContextAlive;
    std::atomic<uint32_t> mConcurrentWorkers{0};
    std::mutex mMutex;
    std::vector<Slot> mTable;
    size_t mCount = 0;
    size_t mEvictClock = 0;
    uint64_t mUseTick = 0;

    // Per-frame pinned mutable Bitmaps (RenderThread-only: written during syncFrameState while UI
    // thread is blocked, read during draw(), cleared by unpinAll() at end of DrawFrameTask::run()).
    // Stored in parallel contiguous arrays scanned via Rust ARMv8.2 NEON 4-wide u64 compare.
    struct PinnedEntry {
        sk_sp<SkImage> srcImage;  // Holds ref to prevent source pointer ABA during the frame.
        sk_sp<SkImage> gpuImage;
        uint32_t genId = 0;
        uint64_t subsetAndFormatKey = 0;
    };
    const skgpu::graphite::Recorder* mPinnedRecorder = nullptr;
    std::vector<uintptr_t> mPinnedPtrs;
    std::vector<PinnedEntry> mPinnedEntries;
};

}  // namespace skiapipeline
}  // namespace uirenderer
}  // namespace android
