/*
 * Copyright (C) 2023 The Android Open Source Project
 * Copyright (C) 2026 The Yasvara Project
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

#define LOG_TAG "CpuPowerStatsCollector"

#include <cputimeinstate.h>
#include <log/log.h>
#include <nativehelper/ScopedPrimitiveArray.h>
#include <yasvara_cpu_stats.h>

#include <cstdlib>
#include <cstring>
#include <mutex>
#include <vector>

#include "core_jni_helpers.h"

#define EXCEPTION (-1)

namespace android {

#define JAVA_CLASS_CPU_POWER_STATS_COLLECTOR \
    "com/android/server/power/stats/CpuTimeInStateCollector"
#define JAVA_CLASS_KERNEL_CPU_STATS_READER \
    JAVA_CLASS_CPU_POWER_STATS_COLLECTOR "$KernelCpuStatsReader"
#define JAVA_CLASS_KERNEL_CPU_STATS_CALLBACK \
    JAVA_CLASS_CPU_POWER_STATS_COLLECTOR "$KernelCpuStatsCallback"

static constexpr uint32_t kDefaultMaxUids = 2048;
static constexpr uint32_t kDefaultTableCap = 4096;
static constexpr uint32_t kStackBracketCap = 64;

struct YasvaraCpuStatsArena {
    uint8_t *buf = nullptr;
    size_t len = 0;
    uint32_t bracketCount = 0;

    ~YasvaraCpuStatsArena() {
        if (buf != nullptr) {
            std::free(buf);
            buf = nullptr;
            len = 0;
        }
    }

    bool ensureInitialized(uint32_t brackets) {
        if (brackets == 0) {
            return false;
        }
        if (buf != nullptr && bracketCount == brackets) {
            return true;
        }

        const uint32_t stride = (brackets + 7u) & ~7u;
        YasvaraCpuStatsConfig cfg{};
        cfg.max_uids = kDefaultMaxUids;
        cfg.state_count = brackets;
        cfg.state_stride = stride;
        cfg.table_cap = kDefaultTableCap;

        const size_t needed = yasvara_cpu_stats_arena_bytes(&cfg);
        if (needed == 0) {
            ALOGE("yasvara_cpu_stats_arena_bytes failed for brackets=%u", brackets);
            return false;
        }

        void *raw = nullptr;
        if (posix_memalign(&raw, 64, needed) != 0 || raw == nullptr) {
            ALOGE("posix_memalign(64, %zu) failed for CPU stats arena", needed);
            return false;
        }

        const int32_t st = yasvara_cpu_stats_init(static_cast<uint8_t *>(raw), needed, &cfg);
        if (st != YASVARA_CPU_STATUS_OK) {
            ALOGE("yasvara_cpu_stats_init failed: status=%d", st);
            std::free(raw);
            return false;
        }

        if (buf != nullptr) {
            std::free(buf);
        }
        buf = static_cast<uint8_t *>(raw);
        len = needed;
        bracketCount = brackets;
        return true;
    }
};

static std::mutex gArenaMutex;
static YasvaraCpuStatsArena gArena;

static int flatten(JNIEnv *env, const std::vector<std::vector<uint64_t>> &times,
                   jlongArray outArray);

static int combineByBracket(JNIEnv *env, const std::vector<std::vector<uint64_t>> &times,
                            ScopedIntArrayRO &scopedScalingStepToPowerBracketMap,
                            jlongArray outBrackets);

static bool initialized = false;
static jclass class_KernelCpuStatsCallback;
static jmethodID method_KernelCpuStatsCallback_processUidStats;

static int init(JNIEnv *env) {
    jclass temp = env->FindClass(JAVA_CLASS_KERNEL_CPU_STATS_CALLBACK);
    class_KernelCpuStatsCallback = (jclass)env->NewGlobalRef(temp);
    if (!class_KernelCpuStatsCallback) {
        jniThrowExceptionFmt(env, "java/lang/ClassNotFoundException",
                             "Class not found: " JAVA_CLASS_KERNEL_CPU_STATS_CALLBACK);
        return EXCEPTION;
    }
    method_KernelCpuStatsCallback_processUidStats =
            env->GetMethodID(class_KernelCpuStatsCallback, "processUidStats", "(I[J)V");
    if (!method_KernelCpuStatsCallback_processUidStats) {
        jniThrowExceptionFmt(env, "java/lang/NoSuchMethodException",
                             "Method not found: " JAVA_CLASS_KERNEL_CPU_STATS_CALLBACK
                             ".processUidStats");
        return EXCEPTION;
    }
    initialized = true;
    return OK;
}

static jboolean nativeIsSupportedFeature(JNIEnv *env) {
    if (!android::bpf::startTrackingUidTimes()) {
        return false;
    }
    auto totalByScalingStep = android::bpf::getTotalCpuFreqTimes();
    return totalByScalingStep.has_value();
}

static jlong nativeReadCpuStats(JNIEnv *env, [[maybe_unused]] jobject zis, jobject callback,
                                jintArray scalingStepToPowerBracketMap,
                                jlong lastUpdateTimestampNanos, jlongArray cpuTimeByScalingStep,
                                jlongArray tempForUidStats) {
    ScopedIntArrayRO scopedScalingStepToPowerBracketMap(env, scalingStepToPowerBracketMap);

    if (!initialized) {
        if (init(env) == EXCEPTION) {
            return 0L;
        }
    }

    auto totalByScalingStep = android::bpf::getTotalCpuFreqTimes();
    if (!totalByScalingStep) {
        jniThrowExceptionFmt(env, "java/lang/RuntimeException", "Unsupported kernel feature");
        return EXCEPTION;
    }

    if (flatten(env, *totalByScalingStep, cpuTimeByScalingStep) == EXCEPTION) {
        return 0L;
    }

    uint64_t newLastUpdate = lastUpdateTimestampNanos;
    auto data = android::bpf::getUidsUpdatedCpuFreqTimes(&newLastUpdate);
    if (!data.has_value()) return lastUpdateTimestampNanos;

    for (auto &[uid, times] : *data) {
        if (combineByBracket(env, times, scopedScalingStepToPowerBracketMap, tempForUidStats) ==
            EXCEPTION) {
            return 0L;
        }
        env->CallVoidMethod(callback, method_KernelCpuStatsCallback_processUidStats, (jint)uid,
                            tempForUidStats);
    }
    return newLastUpdate;
}

static jlong nativeReadCpuStatsBatch(JNIEnv *env, [[maybe_unused]] jobject zis,
                                     jobject overflowCallback,
                                     jintArray scalingStepToPowerBracketMap,
                                     jlong lastUpdateTimestampNanos,
                                     jlongArray cpuTimeByScalingStep,
                                     jlongArray outBatchBuf, jint bracketCount) {
    if (bracketCount <= 0 || outBatchBuf == nullptr) {
        jniThrowExceptionFmt(env, "java/lang/IllegalArgumentException",
                             "Invalid bracketCount=%d or null outBatchBuf", bracketCount);
        return EXCEPTION;
    }

    ScopedIntArrayRO scopedMap(env, scalingStepToPowerBracketMap);
    if (scopedMap.get() == nullptr) {
        return EXCEPTION;
    }

    auto totalByScalingStep = android::bpf::getTotalCpuFreqTimes();
    if (!totalByScalingStep) {
        jniThrowExceptionFmt(env, "java/lang/RuntimeException", "Unsupported kernel feature");
        return EXCEPTION;
    }

    if (flatten(env, *totalByScalingStep, cpuTimeByScalingStep) == EXCEPTION) {
        return 0L;
    }

    uint64_t newLastUpdate = static_cast<uint64_t>(lastUpdateTimestampNanos);
    auto data = android::bpf::getUidsUpdatedCpuFreqTimes(&newLastUpdate);
    if (!data.has_value()) {
        ScopedLongArrayRW scopedBatch(env, outBatchBuf);
        if (scopedBatch.size() > 0) {
            scopedBatch[0] = 0;
        }
        return lastUpdateTimestampNanos;
    }

    const uint32_t uBrackets = static_cast<uint32_t>(bracketCount);
    const size_t recordStride = 1u + static_cast<size_t>(uBrackets);
    const int32_t *mapPtr = reinterpret_cast<const int32_t *>(scopedMap.get());
    const size_t mapLen = scopedMap.size();

    uint64_t stackCur[kStackBracketCap];
    int64_t stackDelta[kStackBracketCap];
    std::vector<uint64_t> heapCur;
    std::vector<int64_t> heapDelta;
    uint64_t *curBrackets = stackCur;
    int64_t *deltas = stackDelta;
    if (uBrackets > kStackBracketCap) {
        heapCur.resize(uBrackets);
        heapDelta.resize(uBrackets);
        curBrackets = heapCur.data();
        deltas = heapDelta.data();
    }

    struct OverflowEntry {
        uint32_t uid;
        std::vector<int64_t> deltas;
    };
    std::vector<OverflowEntry> overflow;
    bool outOfBounds = false;

    {
        std::lock_guard<std::mutex> lock(gArenaMutex);
        if (!gArena.ensureInitialized(uBrackets)) {
            jniThrowExceptionFmt(env, "java/lang/OutOfMemoryError",
                                 "Failed to initialize Yasvara CPU stats arena");
            return EXCEPTION;
        }

        ScopedLongArrayRW scopedBatch(env, outBatchBuf);
        const size_t batchCap = scopedBatch.size();
        int64_t *batch = reinterpret_cast<int64_t *>(scopedBatch.get());
        size_t writePos = 1;
        size_t packedCount = 0;

        for (const auto &[uid, times] : *data) {
            std::memset(curBrackets, 0, uBrackets * sizeof(uint64_t));
            size_t stepOffset = 0;
            for (const auto &subVec : times) {
                const int32_t st = yasvara_cpu_stats_combine_ns_chunk(
                        subVec.data(), subVec.size(), mapPtr, mapLen, stepOffset,
                        curBrackets, uBrackets);
                if (st != YASVARA_CPU_STATUS_OK) {
                    outOfBounds = true;
                    break;
                }
                stepOffset += subVec.size();
            }
            if (outOfBounds) {
                break;
            }

            bool anyNonzero = false;
            const int32_t diffSt = yasvara_cpu_stats_diff_uid(
                    gArena.buf, gArena.len, uid, curBrackets, uBrackets, deltas, &anyNonzero);
            if (diffSt != YASVARA_CPU_STATUS_OK || !anyNonzero) {
                continue;
            }

            if (writePos + recordStride <= batchCap) {
                batch[writePos] = static_cast<int64_t>(uid);
                std::memcpy(&batch[writePos + 1], deltas, uBrackets * sizeof(int64_t));
                writePos += recordStride;
                packedCount++;
            } else if (overflowCallback != nullptr) {
                overflow.push_back(
                        OverflowEntry{uid, std::vector<int64_t>(deltas, deltas + uBrackets)});
            }
        }

        if (batchCap > 0) {
            batch[0] = static_cast<int64_t>(packedCount);
        }
    }

    if (outOfBounds) {
        jniThrowExceptionFmt(env, "java/lang/IndexOutOfBoundsException",
                             "scalingStepToPowerBracketMap or bracketCount out of bounds");
        return 0L;
    }

    if (!overflow.empty() && overflowCallback != nullptr) {
        if (!initialized && init(env) == EXCEPTION) {
            return 0L;
        }
        jlongArray tmp = env->NewLongArray(bracketCount);
        if (tmp != nullptr) {
            for (const auto &entry : overflow) {
                env->SetLongArrayRegion(tmp, 0, bracketCount,
                                        reinterpret_cast<const jlong *>(entry.deltas.data()));
                env->CallVoidMethod(overflowCallback,
                                    method_KernelCpuStatsCallback_processUidStats,
                                    static_cast<jint>(entry.uid), tmp);
                if (env->ExceptionCheck()) {
                    break;
                }
            }
            env->DeleteLocalRef(tmp);
        }
    }

    return static_cast<jlong>(newLastUpdate);
}

static void nativeRemoveUid([[maybe_unused]] JNIEnv *env, [[maybe_unused]] jobject zis, jint uid) {
    std::lock_guard<std::mutex> lock(gArenaMutex);
    if (gArena.buf != nullptr) {
        yasvara_cpu_stats_remove_uid(gArena.buf, gArena.len, static_cast<uint32_t>(uid));
    }
}

static int flatten(JNIEnv *env, const std::vector<std::vector<uint64_t>> &times,
                   jlongArray outArray) {
    ScopedLongArrayRW scopedOutArray(env, outArray);
    const uint32_t scalingStepCount = scopedOutArray.size();
    uint64_t *out = reinterpret_cast<uint64_t *>(scopedOutArray.get());
    uint32_t scalingStep = 0;
    for (const auto &subVec : times) {
        const size_t n = subVec.size();
        if (scalingStep + n > scalingStepCount) {
            jniThrowExceptionFmt(env, "java/lang/IndexOutOfBoundsException",
                                 "Array is too short, size=%u, scalingStep=%u",
                                 scalingStepCount, scalingStep);
            return EXCEPTION;
        }
        if (n > 0) {
            yasvara_cpu_stats_ns_to_ms(subVec.data(), out + scalingStep, n);
            scalingStep += static_cast<uint32_t>(n);
        }
    }
    return OK;
}

static int combineByBracket(JNIEnv *env, const std::vector<std::vector<uint64_t>> &times,
                            ScopedIntArrayRO &scopedScalingStepToPowerBracketMap,
                            jlongArray outBrackets) {
    ScopedLongArrayRW scopedOutBrackets(env, outBrackets);
    uint64_t *brackets = reinterpret_cast<uint64_t *>(scopedOutBrackets.get());
    const uint32_t statsSize = scopedOutBrackets.size();
    std::memset(brackets, 0, statsSize * sizeof(uint64_t));
    const int32_t *mapPtr = reinterpret_cast<const int32_t *>(
            scopedScalingStepToPowerBracketMap.get());
    const size_t scalingStepCount = scopedScalingStepToPowerBracketMap.size();

    size_t scalingStep = 0;
    for (const auto &subVec : times) {
        const int32_t st = yasvara_cpu_stats_combine_ns_chunk(
                subVec.data(), subVec.size(), mapPtr, scalingStepCount, scalingStep,
                brackets, statsSize);
        if (st != YASVARA_CPU_STATUS_OK) {
            jniThrowExceptionFmt(env, "java/lang/IndexOutOfBoundsException",
                                 "Bracket/map out of bounds at scalingStep=%zu (map=%zu, "
                                 "brackets=%u)",
                                 scalingStep, scalingStepCount, statsSize);
            return EXCEPTION;
        }
        scalingStep += subVec.size();
    }
    return OK;
}

static const JNINativeMethod method_table[] = {
        {"nativeIsSupportedFeature", "()Z", (void *)nativeIsSupportedFeature},
        {"nativeReadCpuStats", "(L" JAVA_CLASS_KERNEL_CPU_STATS_CALLBACK ";[IJ[J[J)J",
         (void *)nativeReadCpuStats},
        {"nativeReadCpuStatsBatch", "(L" JAVA_CLASS_KERNEL_CPU_STATS_CALLBACK ";[IJ[J[JI)J",
         (void *)nativeReadCpuStatsBatch},
        {"nativeRemoveUid", "(I)V", (void *)nativeRemoveUid},
};

int register_android_server_power_stats_CpuPowerStatsCollector(JNIEnv *env) {
    return jniRegisterNativeMethods(env, JAVA_CLASS_KERNEL_CPU_STATS_READER, method_table,
                                    NELEM(method_table));
}

} // namespace android
