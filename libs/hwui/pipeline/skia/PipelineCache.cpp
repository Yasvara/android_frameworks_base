/*
 * Copyright (C) 2025 The Android Open Source Project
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

#include "PipelineCache.h"

#include <SkData.h>
#include <SkRefCnt.h>
#include <SkString.h>
#include <android-base/unique_fd.h>
#include <errno.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>
#include <utils/Trace.h>

#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <mutex>
#include <string>
#include <utility>

#include "hwui_pipeline_cache.h"

namespace {

uint64_t throttleUsToMs(useconds_t writeThrottleInterval) {
    if (writeThrottleInterval == 0) {
        return 0;
    }
    return (static_cast<uint64_t>(writeThrottleInterval) + 999u) / 1000u;
}

void releasePipelineCacheBuffer(const void* /*ptr*/, void* context) {
    hwui_vk_rs_pipeline_cache_release_buffer(context);
}

}  // namespace

AcquireResult acquire(const std::string& path, Memory& memory) {
    android::base::unique_fd fd(open(path.c_str(), O_RDONLY));
    if (fd.get() == -1) {
        return AcquireResult{.outcome = AcquireResult::OpenFailed, .errnoValue = errno};
    }

    struct stat st;
    if (fstat(fd.get(), &st) == -1) {
        return AcquireResult{.outcome = AcquireResult::FstatFailed, .errnoValue = errno};
    }
    if (st.st_size <= 0) {
        return AcquireResult{.outcome = AcquireResult::CannotMmapZeroSizeFile, .errnoValue = 0};
    }

    const size_t size = static_cast<size_t>(st.st_size);
    void* buf = std::malloc(size);
    if (buf == nullptr) {
        return AcquireResult{.outcome = AcquireResult::MmapFailed, .errnoValue = ENOMEM};
    }

    size_t offset = 0;
    uint8_t* dst = static_cast<uint8_t*>(buf);
    while (offset < size) {
        const ssize_t n = read(fd.get(), dst + offset, size - offset);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            const int savedErrno = errno;
            std::free(buf);
            return AcquireResult{.outcome = AcquireResult::MmapFailed, .errnoValue = savedErrno};
        }
        if (n == 0) {
            break;
        }
        offset += static_cast<size_t>(n);
    }

    memory.data = buf;
    memory.size = offset;
    return AcquireResult{.outcome = AcquireResult::Success, .errnoValue = 0};
}

ReleaseResult release(Memory memory) {
    std::free(memory.data);
    return ReleaseResult{.outcome = ReleaseResult::Success, .errnoValue = 0};
}

PipelineCacheStore::PipelineCacheStore(useconds_t writeThrottleInterval)
        : mWriteThrottleMs(throttleUsToMs(writeThrottleInterval)) {}

PipelineCacheStore::~PipelineCacheStore() {
    std::lock_guard<std::mutex> lock(mStoreMutex);
    if (mStore != nullptr) {
        hwui_vk_rs_pipeline_cache_store_destroy(mStore);
        mStore = nullptr;
    }
}

void PipelineCacheStore::store(std::string path, sk_sp<SkData> key, sk_sp<SkData> data) {
    ATRACE_NAME("PipelineCacheStore::store");

    if (!key || !data || key->empty() || data->empty()) {
        return;
    }

    std::lock_guard<std::mutex> lock(mStoreMutex);
    if (mStore == nullptr || mStorePath != path) {
        if (mStore != nullptr) {
            hwui_vk_rs_pipeline_cache_store_destroy(mStore);
            mStore = nullptr;
        }
        mStorePath = std::move(path);
        mStore = hwui_vk_rs_pipeline_cache_store_create(mStorePath.c_str(), mWriteThrottleMs);
    }

    if (mStore != nullptr) {
        hwui_vk_rs_pipeline_cache_store_schedule(
                mStore, static_cast<const uint8_t*>(key->data()), key->size(),
                static_cast<const uint8_t*>(data->data()), data->size());
    }
}

void PipelineCacheStore::flush() {
    std::lock_guard<std::mutex> lock(mStoreMutex);
    if (mStore != nullptr) {
        hwui_vk_rs_pipeline_cache_store_flush(mStore);
    }
}

void PipelineCacheStore::fillStats(PipelineCacheStats& stats) const {
    std::lock_guard<std::mutex> lock(mStoreMutex);
    if (mStore == nullptr) {
        stats.sizeBytes = 0;
        stats.fileOpenAndTruncateFailedCount = 0;
        stats.fileWriteFailedCount = 0;
        stats.zeroByteWriteCount = 0;
        stats.partialWriteCount = 0;
        return;
    }

    HwuiPipelineCacheStats rsStats{};
    hwui_vk_rs_pipeline_cache_store_get_stats(mStore, &rsStats);
    stats.sizeBytes = rsStats.size_bytes;
    stats.fileOpenAndTruncateFailedCount = rsStats.file_open_failed_count;
    stats.fileWriteFailedCount = rsStats.file_write_failed_count;
    stats.zeroByteWriteCount = rsStats.zero_byte_write_count;
    stats.partialWriteCount = rsStats.partial_write_count;
}

PipelineCache::PipelineCache(std::string storePath, useconds_t writeThrottleInterval)
        : mStorePath(std::move(storePath))
        , mPipelineCacheStore(writeThrottleInterval)
        , mKey(SkData::MakeEmpty())
        , mData(nullptr) {
    HwuiPipelineCacheLoaded loaded{};
    if (!hwui_vk_rs_pipeline_cache_load(mStorePath.c_str(), &loaded)) {
        return;
    }

    mKey = SkData::MakeWithCopy(loaded.key_ptr, loaded.key_len);
    mData = SkData::MakeWithProc(loaded.data_ptr, loaded.data_len, releasePipelineCacheBuffer,
                                 loaded.release_ctx);
}

sk_sp<SkData> PipelineCache::tryLoad(const SkData& key) {
    ATRACE_NAME("PipelineCache::tryLoad");

    if (!key.equals(mKey.get())) {
        return nullptr;
    }

    return mData;
}

bool PipelineCache::canStore(const SkString& description) const {
    return description == SkString("VkPipelineCache");
}

void PipelineCache::store(const SkData& key, const SkData& data) {
    ATRACE_NAME("PipelineCache::store");

    mKey = SkData::MakeWithCopy(key.data(), key.size());
    mData = SkData::MakeWithCopy(data.data(), data.size());

    mPipelineCacheStore.store(mStorePath, mKey, mData);
}

void PipelineCache::flush() {
    mPipelineCacheStore.flush();
}

void PipelineCache::fillStats(PipelineCacheStats& stats) const {
    mPipelineCacheStore.fillStats(stats);
}
