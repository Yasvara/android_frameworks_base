/*
 * Copyright (C) 2019 The Android Open Source Project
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

#define LOG_TAG "CachedAppOptimizer"
//#define LOG_NDEBUG 0
#define ATRACE_TAG ATRACE_TAG_ACTIVITY_MANAGER
#define ATRACE_COMPACTION_TRACK "Compaction"

#include <android-base/file.h>
#include <android-base/logging.h>
#include <android-base/stringprintf.h>
#include <android-base/unique_fd.h>
#include <android_runtime/AndroidRuntime.h>
#include <binder/BinderNetlink.h>
#include <cutils/compiler.h>
#include <dirent.h>
#include <jni.h>
#include <linux/android/binderfs.h>
#include <linux/errno.h>
#include <linux/time.h>
#include <log/log.h>
#include <meminfo/sysmeminfo.h>
#include <nativehelper/JNIHelp.h>
#include <processgroup/processgroup.h>
#include <stddef.h>
#include <stdio.h>
#include <sys/mman.h>
#include <sys/pidfd.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysinfo.h>
#include <sys/types.h>
#include <unistd.h>
#include <utils/Timers.h>
#include <utils/Trace.h>
#include <yasvara_compactor.h>

#include <algorithm>
#include <fstream>
#include <optional>
#include <string>
#include <vector>

using android::base::StringPrintf;

static const size_t kPageSize = getpagesize();
static const size_t kPageMask = ~(kPageSize - 1);

#define COMPACT_ACTION_FILE_FLAG 1
#define COMPACT_ACTION_ANON_FLAG 2

static_assert(YASVARA_COMPACT_ACTION_FILE_FLAG == COMPACT_ACTION_FILE_FLAG,
              "COMPACT_ACTION_FILE_FLAG mismatch");
static_assert(YASVARA_COMPACT_ACTION_ANON_FLAG == COMPACT_ACTION_ANON_FLAG,
              "COMPACT_ACTION_ANON_FLAG mismatch");
static_assert(YASVARA_VMA_ADVICE_COLD == MADV_COLD, "MADV_COLD mismatch");
static_assert(YASVARA_VMA_ADVICE_PAGEOUT == MADV_PAGEOUT, "MADV_PAGEOUT mismatch");
static_assert(YASVARA_PROT_READ == PROT_READ, "PROT_READ mismatch");
static_assert(YASVARA_PROT_WRITE == PROT_WRITE, "PROT_WRITE mismatch");
static_assert(YASVARA_PROT_EXEC == PROT_EXEC, "PROT_EXEC mismatch");
static_assert(sizeof(struct iovec) == sizeof(void*) + sizeof(size_t),
              "iovec ABI layout mismatch");

using android::base::unique_fd;

#define MAX_RW_COUNT (INT_MAX & kPageMask)

// Defines the maximum amount of VMAs we can send per process_madvise syscall.
// Currently this is set to UIO_MAXIOV which is the maximum segments allowed by
// iovec implementation used by process_madvise syscall
#define MAX_VMAS_PER_BATCH UIO_MAXIOV

// Maximum bytes that we can send per process_madvise syscall once this limit
// is reached we split the remaining VMAs into another syscall. The MAX_RW_COUNT
// limit is imposed by iovec implementation. However, if you want to use a smaller
// limit, it has to be a page aligned value.
#define MAX_BYTES_PER_BATCH MAX_RW_COUNT

// Selected a high enough number to avoid clashing with linux errno codes
#define ERROR_COMPACTION_CANCELLED -1000

// Value aligned with android_util_Binder.cpp
static const int kTransactionTooLarge = 200 * 1024;

// Enable noisy binder netlink logging.
constexpr bool ENABLE_NOISY_NETLINK = false;

namespace android {

static bindernetlink::BinderNetlink binderNetlink;

// Signal happening in separate thread that would bail out compaction
// before starting next VMA batch
static std::atomic<bool> cancelRunningCompaction;

// Madvise a set of VMAs given in a batch for a specific process.
// The total number of bytes successfully madvised will be set on
// outBytesProcessed.
// Returns 0 on success and standard linux -errno code returned by
// process_madvise on failure.
int madviseVmasFromBatch(unique_fd& pidfd, struct iovec* destVmas, size_t destCap,
                         YasvaraVmaBatch& batch, int madviseType, uint64_t* outBytesProcessed) {
    if (batch.count == 0 || batch.total_bytes == 0) {
        // No VMAs in Batch, skip.
        *outBytesProcessed = 0;
        return 0;
    }

    ATRACE_BEGIN(StringPrintf("Madvise %d: %zu VMAs.", madviseType, batch.count).c_str());
    int64_t bytesProcessedInSend =
            process_madvise(pidfd, &destVmas[batch.offset], batch.count, madviseType, 0);
    ATRACE_END();
    if (CC_UNLIKELY(bytesProcessedInSend == -1)) {
        bytesProcessedInSend = 0;
        if (errno != EINVAL) {
            // Forward irrecoverable errors and bail out compaction
            *outBytesProcessed = 0;
            return -errno;
        }
    }
    uint64_t bytesToConsume = static_cast<uint64_t>(bytesProcessedInSend);
    if (bytesToConsume == 0) {
        // When we find a VMA with error, fully consume it as it
        // is extremely expensive to iterate on its pages one by one
        bytesToConsume = destVmas[batch.offset].iov_len;
    } else if (bytesToConsume < batch.total_bytes) {
        // Partially processed the bytes requested
        // skip last page which is where it failed.
        bytesToConsume += kPageSize;
    }
    *outBytesProcessed = yasvara_vma_consume_batch(destVmas, destCap, &batch, bytesToConsume);
    return 0;
}

// Compacts a set of VMAs for pid using an madviseType accepted by process_madvise syscall
// Returns the total bytes that were madvised.
//
// If any VMA fails compaction due to -EINVAL it will be skipped and continue.
// However, if it fails for any other reason, it will bail out and forward the error
static int64_t compactMemory(const std::vector<YasvaraVmaRange>& vmas, int pid, int madviseType,
                             size_t totalVmas) {
    if (totalVmas == 0) {
        return 0;
    }

    unique_fd pidfd(pidfd_open(pid, 0));
    if (pidfd < 0) {
        // Skip compaction if failed to open pidfd with any error
        return -errno;
    }

    struct iovec destVmas[MAX_VMAS_PER_BATCH];

    YasvaraVmaBatchCursor cursor = {0, 0};
    YasvaraVmaBatch batch = {0, 0, 0};

    int64_t totalBytesProcessed = 0;
    while (yasvara_vma_next_batch(vmas.data(), totalVmas, &cursor, destVmas, MAX_VMAS_PER_BATCH,
                                  MAX_VMAS_PER_BATCH, MAX_BYTES_PER_BATCH, &batch)) {
        uint64_t bytesProcessedInSend = 0;
        ScopedTrace batchTrace(ATRACE_TAG, "VMA Batch");
        do {
            if (CC_UNLIKELY(cancelRunningCompaction.load())) {
                // There could be a significant delay between when a compaction
                // is requested and when it is handled during this time our
                // OOM adjust could have improved.
                LOG(DEBUG) << "Cancelled running compaction for " << pid;
                ATRACE_INSTANT_FOR_TRACK(ATRACE_COMPACTION_TRACK,
                                         StringPrintf("Cancelled compaction for %d", pid).c_str());
                return ERROR_COMPACTION_CANCELLED;
            }
            int error = madviseVmasFromBatch(pidfd, destVmas, MAX_VMAS_PER_BATCH, batch,
                                             madviseType, &bytesProcessedInSend);
            if (error < 0) {
                // Returns standard linux errno code
                return error;
            }
            if (CC_UNLIKELY(bytesProcessedInSend == 0)) {
                // This means there was a problem consuming bytes,
                // bail out since no forward progress can be made with this batch
                break;
            }
            totalBytesProcessed += bytesProcessedInSend;
        } while (batch.total_bytes > 0 && batch.count > 0);
    }

    return totalBytesProcessed;
}

// Perform a full process compaction using process_madvise syscall
// using the madvise behavior defined by compactionFlags per VMA.
//
// Currently supported behaviors are MADV_COLD and MADV_PAGEOUT.
//
// Returns the total number of bytes compacted on success. On error
// returns process_madvise errno code or if compaction was cancelled
// it returns ERROR_COMPACTION_CANCELLED.
//
// Not thread safe. We reuse vectors so we assume this is called only
// on one thread at most.
static int64_t compactProcessRanges(int pid, int compactionFlags) {
    cancelRunningCompaction.store(false);
    static std::string mapsBuffer;
    static std::vector<YasvaraVmaRange> pageoutVmas(2000), coldVmas(2000);

    ATRACE_BEGIN("CollectVmas");
    char mapsPath[32];
    snprintf(mapsPath, sizeof(mapsPath), "/proc/%d/maps", pid);
    YasvaraMapsClassifyResult classified = {0, 0, false};
    if (android::base::ReadFileToString(mapsPath, &mapsBuffer)) {
        classified = yasvara_parse_maps_and_classify(
                reinterpret_cast<const uint8_t*>(mapsBuffer.data()), mapsBuffer.size(),
                compactionFlags, pageoutVmas.data(), pageoutVmas.size(), coldVmas.data(),
                coldVmas.size());
        if (classified.ok &&
            (classified.pageout_count > pageoutVmas.size() ||
             classified.cold_count > coldVmas.size())) {
            if (classified.pageout_count > pageoutVmas.size()) {
                pageoutVmas.resize(classified.pageout_count);
            }
            if (classified.cold_count > coldVmas.size()) {
                coldVmas.resize(classified.cold_count);
            }
            classified = yasvara_parse_maps_and_classify(
                    reinterpret_cast<const uint8_t*>(mapsBuffer.data()), mapsBuffer.size(),
                    compactionFlags, pageoutVmas.data(), pageoutVmas.size(), coldVmas.data(),
                    coldVmas.size());
        }
    }
    ATRACE_END();

    size_t pageoutCount = classified.ok ? classified.pageout_count : 0;
    size_t coldCount = classified.ok ? classified.cold_count : 0;
#ifdef DEBUG_COMPACTION
    ALOGE("Total VMAs sent for compaction anon=%zu file=%zu", pageoutCount, coldCount);
#endif

    int64_t pageoutBytes = compactMemory(pageoutVmas, pid, MADV_PAGEOUT, pageoutCount);
    if (pageoutBytes < 0) {
        // Error, just forward it.
        cancelRunningCompaction.store(false);
        return pageoutBytes;
    }

    int64_t coldBytes = compactMemory(coldVmas, pid, MADV_COLD, coldCount);
    if (coldBytes < 0) {
        // Error, just forward it.
        cancelRunningCompaction.store(false);
        return coldBytes;
    }

    return pageoutBytes + coldBytes;
}

// Compact process using process_madvise syscall
static void compactProcess(int pid, int compactionFlags) {
    if ((compactionFlags & (COMPACT_ACTION_ANON_FLAG | COMPACT_ACTION_FILE_FLAG)) == 0) return;

    compactProcessRanges(pid, compactionFlags);
}

static std::string profileFromCompactionFlags(int compactionFlags) {
    const bool compactAnon = compactionFlags & COMPACT_ACTION_ANON_FLAG;
    const bool compactFile = compactionFlags & COMPACT_ACTION_FILE_FLAG;

    if (!compactAnon && !compactFile) return {};
    std::string profile;
    if (compactAnon && compactFile)
        profile = "CompactFull";
    else if (compactAnon)
        profile = "CompactAnon";
    else if (compactFile)
        profile = "CompactFile";

    return profile;
}

static void compactMemcg(int uid, int pid, int compactionFlags) {
    if (std::string profile = profileFromCompactionFlags(compactionFlags); !profile.empty()) {
        SetProcessProfiles(uid, pid, {profile});
    }
}

// This performs per-process reclaim on all processes belonging to non-app UIDs.
// For the most part, these are non-zygote processes like Treble HALs, but it
// also includes zygote-derived processes that run in system UIDs, like bluetooth
// or potentially some mainline modules. The only process that should definitely
// not be compacted is system_server, since compacting system_server around the
// time of BOOT_COMPLETE could result in perceptible issues.
static void com_android_server_am_CachedAppOptimizer_compactSystem(JNIEnv *, jobject) {
    std::unique_ptr<DIR, decltype(&closedir)> proc(opendir("/proc"), closedir);
    struct dirent* current;
    while ((current = readdir(proc.get()))) {
        if (current->d_type != DT_DIR) {
            continue;
        }

        // don't compact system_server, rely on persistent compaction during screen off
        // in order to avoid mmap_sem-related stalls
        if (atoi(current->d_name) == getpid()) {
            continue;
        }

        std::string status_name = StringPrintf("/proc/%s/", current->d_name);
        struct stat status_info;

        if (stat(status_name.c_str(), &status_info) != 0) {
            // must be some other directory that isn't a pid
            continue;
        }

        // android.os.Process.FIRST_APPLICATION_UID
        if (status_info.st_uid >= 10000) {
            continue;
        }

        int pid = atoi(current->d_name);

        compactProcess(pid, COMPACT_ACTION_ANON_FLAG | COMPACT_ACTION_FILE_FLAG);
    }
}

static void com_android_server_am_CachedAppOptimizer_compactSystemWithMemcg(JNIEnv*, jobject) {
    std::ifstream current_file("/sys/fs/cgroup/system/memory.current");
    if (!current_file) {
        LOG(ERROR) << "Could not open system memory.current";
        return;
    }

    std::string current;
    if (!std::getline(current_file, current)) {
        LOG(ERROR) << "Could not read system memory.current";
        return;
    }

    std::ofstream reclaim_file("/sys/fs/cgroup/system/memory.reclaim");
    if (!reclaim_file) {
        LOG(ERROR) << "Could not open system memory.reclaim";
        return;
    }

    reclaim_file << current;
    reclaim_file.flush();
    if (!reclaim_file) {
        LOG(ERROR) << "Could not write to system memory.reclaim";
    }
}

static void com_android_server_am_CachedAppOptimizer_cancelCompaction(JNIEnv*, jobject) {
    cancelRunningCompaction.store(true);
    ATRACE_INSTANT_FOR_TRACK(ATRACE_COMPACTION_TRACK, "Cancel compaction");
}

static jlong com_android_server_am_CachedAppOptimizer_threadCpuTimeNs(JNIEnv*, jobject) {
    int64_t currentCpuTime = systemTime(CLOCK_THREAD_CPUTIME_ID);

    return currentCpuTime;
}

static jdouble com_android_server_am_CachedAppOptimizer_getFreeSwapPercent(JNIEnv*, jobject) {
    struct sysinfo memoryInfo;
    int error = sysinfo(&memoryInfo);
    if(error == -1) {
        LOG(ERROR) << "Could not check free swap space";
        return 0;
    }
    return (double)memoryInfo.freeswap / (double)memoryInfo.totalswap;
}

static jlong com_android_server_am_CachedAppOptimizer_getUsedZramMemory() {
    android::meminfo::SysMemInfo sysmeminfo;
    return sysmeminfo.mem_zram_kb();
}

static jlong com_android_server_am_CachedAppOptimizer_getMemoryFreedCompaction() {
    android::meminfo::SysMemInfo sysmeminfo;
    return sysmeminfo.mem_compacted_kb("/sys/block/zram0/");
}

static void com_android_server_am_CachedAppOptimizer_compactProcessWithMemcg(JNIEnv*, jobject,
                                                                             jint uid, jint pid,
                                                                             jint compactionFlags) {
    compactMemcg(uid, pid, compactionFlags);
}

static void com_android_server_am_CachedAppOptimizer_compactNativeProcess(JNIEnv*, jobject,
                                                                          jint pid,
                                                                          jint compactionFlags) {
    compactProcess(pid, compactionFlags);
}

// LINT.IfChange(compact_profile)
static jboolean com_android_server_am_CachedAppOptimizer_compactionFlagsValidForMemcg(
        JNIEnv* env, jobject, jint compactionFlags) {
    // The array size must be large enough to accommodate the maximum compaction flags value.
    // Currently, flags value ranges from 0 to 3 (associated with CompactProfile
    // values NONE=0, SOME=1, ANON=2, FULL=3).
    static std::array<std::optional<bool>, 4> valid;
// LINT.ThenChange(services/core/java/com/android/server/am/CachedAppOptimizer.java:compact_profile)

    if (compactionFlags >= valid.size() || compactionFlags < 0) {
        jniThrowException(env, "java/lang/IllegalArgumentException", "Invalid compaction flags");
        return false;
    }

    if (!valid[compactionFlags]) {
        std::string profile = profileFromCompactionFlags(compactionFlags);
        if (profile.empty()) {
            valid[compactionFlags] = true; // NONE is a no-op
        } else {
            // Only call this once per flag combo, per boot, since it's not exactly cheap
            valid[compactionFlags] = isProfileValidForProcess(profile, getuid(), getpid());
        }
    }

    return *valid[compactionFlags];
}

static jboolean com_android_server_am_CachedAppOptimizer_enableBinderReport(JNIEnv*, jobject) {
    if (binderNetlink.open() < 0) {
        ALOGE("Failed to open Binder Netlink socket: %s", strerror(errno));
        return false;
    }
    return true;
}

// LINT.IfChange(binderCodes)
static constexpr int CAO_BR_REPORT_FAILED = -1;
static constexpr int CAO_BR_FROZEN_REPLY = 1;
static constexpr int CAO_BR_FAILED_REPLY = 2;
static constexpr int CAO_BR_ONEWAY_SPAM_SUSPECT = 3;
static constexpr int CAO_BR_TRANSACTION_PENDING_FROZEN = 4;
// LINT.ThenChange(/services/core/java/com/android/server/am/CachedAppOptimizer.java:binderCodes)

static int binderErrorToJava(int error_code) {
    switch (error_code) {
        case BR_FROZEN_REPLY:
            return CAO_BR_FROZEN_REPLY;
        case BR_FAILED_REPLY:
            return CAO_BR_FAILED_REPLY;
        case BR_ONEWAY_SPAM_SUSPECT:
            return CAO_BR_ONEWAY_SPAM_SUSPECT;
        case BR_TRANSACTION_PENDING_FROZEN:
            return CAO_BR_TRANSACTION_PENDING_FROZEN;
    }
    return error_code;
}

static char const* binderErrorToString(int error_code) {
    switch (error_code) {
        case BR_FROZEN_REPLY:
            return "binderErrorFrozen";
        case BR_FAILED_REPLY:
            return "binderErrorFailed";
        case BR_ONEWAY_SPAM_SUSPECT:
            return "binderSpamming";
        case BR_TRANSACTION_PENDING_FROZEN:
            return "binderPending";
    }
    return "binderErrorOther";
}

static void com_android_server_am_CachedAppOptimizer_handleBinderReport(JNIEnv* env, jobject thiz) {
    jclass clazz = env->GetObjectClass(thiz);
    jmethodID method = env->GetMethodID(clazz, "handleBinderReport", "(IIIZZ)Z");
    if (!method) {
        jniThrowException(env, "java/lang/RuntimeException", "Failed to find handleBinderReport");
        return;
    }

    while (true) {
        bindernetlink::Report report;
        if (binderNetlink.getReport(&report) < 0) {
            // Pass the error to the Java layer.  The Java layer can ask that the thread
            // continue or exit.
            if (!env->CallBooleanMethod(thiz, method, CAO_BR_REPORT_FAILED, 0, 0, false, false)) {
                binderNetlink.close();
                return;
            }
            sleep(1);
        } else {
            if (ENABLE_NOISY_NETLINK) ALOGV("Binder report: %s", report.toString().c_str());

            int error = report.error;
            int ecode = binderErrorToJava(error);
            int toPid = report.toPid;
            int fromPid = report.fromPid;
            int size = report.dataSize;
            bool large = size >= kTransactionTooLarge;
            bool oneway = report.flags & TF_ONE_WAY;

            switch (error) {
                // The errors we know how to handle
                case BR_FROZEN_REPLY:
                case BR_FAILED_REPLY:
                case BR_ONEWAY_SPAM_SUSPECT:
                case BR_TRANSACTION_PENDING_FROZEN: {
                    android::ScopedTrace trace(ATRACE_TAG, binderErrorToString(error));
                    if (!env->CallBooleanMethod(thiz, method, ecode, fromPid, toPid, large,
                                                oneway)) {
                        // The Java layer has requested that the thread exit.
                        binderNetlink.close();
                        return;
                    }
                    break;
                }
                // Errors we know to ignore.
                case BR_DEAD_REPLY:
                    break;
                // The errors we don't know how to handle
                default:
                    ALOGE("Unknown binder error 0x%08x", report.error);
                    break;
            }
        }
    }
    binderNetlink.close();
}

static const JNINativeMethod sMethods[] = {
        /* name, signature, funcPtr */
        {"cancelCompaction", "()V",
         (void*)com_android_server_am_CachedAppOptimizer_cancelCompaction},
        {"threadCpuTimeNs", "()J", (void*)com_android_server_am_CachedAppOptimizer_threadCpuTimeNs},
        {"getFreeSwapPercent", "()D",
         (void*)com_android_server_am_CachedAppOptimizer_getFreeSwapPercent},
        {"getUsedZramMemory", "()J",
         (void*)com_android_server_am_CachedAppOptimizer_getUsedZramMemory},
        {"getMemoryFreedCompaction", "()J",
         (void*)com_android_server_am_CachedAppOptimizer_getMemoryFreedCompaction},
        {"compactSystem", "()V", (void*)com_android_server_am_CachedAppOptimizer_compactSystem},
        {"compactSystemWithMemcg", "()V",
         (void*)com_android_server_am_CachedAppOptimizer_compactSystemWithMemcg},
        {"compactProcess", "(II)V",
         (void*)com_android_server_am_CachedAppOptimizer_compactNativeProcess},
        {"performNativeMemcgCompaction", "(III)V",
         (void*)com_android_server_am_CachedAppOptimizer_compactProcessWithMemcg},
        {"compactNativeProcess", "(II)V",
         (void*)com_android_server_am_CachedAppOptimizer_compactNativeProcess},
        {"compactionFlagsValidForMemcg", "(I)Z",
         (void*)com_android_server_am_CachedAppOptimizer_compactionFlagsValidForMemcg},
        {"enableBinderReport", "()Z",
         (void*)com_android_server_am_CachedAppOptimizer_enableBinderReport},
        {"handleBinderReport", "()V",
         (void*)com_android_server_am_CachedAppOptimizer_handleBinderReport},
};

int register_android_server_am_CachedAppOptimizer(JNIEnv* env)
{
    return jniRegisterNativeMethods(env, "com/android/server/am/CachedAppOptimizer",
                                    sMethods, NELEM(sMethods));
}

}
